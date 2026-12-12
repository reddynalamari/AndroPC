"""Asyncio TLS client for pairing, sending files/folders, and sending clipboard text."""

from __future__ import annotations

import asyncio
import hashlib
import mimetypes
import secrets
import threading
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .config import ConfigStore, HistoryEntry, TrustedDevice
from .crypto_identity import (
    DeviceIdentity,
    compute_auth_hmac,
    compute_pin_proof,
    compute_safety_code,
    create_client_ssl_context,
    derive_shared_key,
    verify_auth_hmac,
)
from .protocol import ProtocolError, get_peer_cert_sha256, read_frame, write_frame
from .security import format_bytes
from .server import TransferProgress
from .version import CHUNK_SIZE, MAX_CLIPBOARD_BYTES


@dataclass(frozen=True)
class StagedFile:
    local_path: Path
    name: str
    rel_path: str
    size: int
    mime: str


def expand_paths_to_staged_files(paths: list[Path]) -> list[StagedFile]:
    """Expand a mix of files and folders into StagedFile entries preserving relative folder structure."""
    staged: list[StagedFile] = []
    seen: set[Path] = set()
    for p in paths:
        resolved = p.resolve()
        if not resolved.exists():
            continue
        if resolved.is_file():
            if resolved in seen:
                continue
            seen.add(resolved)
            mime, _ = mimetypes.guess_type(str(resolved))
            staged.append(
                StagedFile(
                    local_path=resolved,
                    name=resolved.name,
                    rel_path=resolved.name,
                    size=resolved.stat().st_size,
                    mime=mime or "application/octet-stream",
                )
            )
        elif resolved.is_dir():
            root_name = resolved.name
            for child in sorted(resolved.rglob("*")):
                if child.is_file():
                    cr = child.resolve()
                    if cr in seen:
                        continue
                    seen.add(cr)
                    rel = f"{root_name}/{child.relative_to(resolved).as_posix()}"
                    mime, _ = mimetypes.guess_type(str(cr))
                    staged.append(
                        StagedFile(
                            local_path=cr,
                            name=cr.name,
                            rel_path=rel,
                            size=cr.stat().st_size,
                            mime=mime or "application/octet-stream",
                        )
                    )
    return staged


class TransferClient:
    """Performs authenticated TLS client operations against paired or pairing Android peers."""

    def __init__(self, store: ConfigStore, identity: DeviceIdentity, get_listen_port: Callable[[], int]) -> None:
        self.store = store
        self.identity = identity
        self.get_listen_port = get_listen_port
        self._ssl_ctx = create_client_ssl_context()

    async def _connect_and_challenge(self, ip: str, port: int, timeout: float = 10.0):
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(ip, port, ssl=self._ssl_ctx, server_hostname=None),
            timeout=timeout,
        )
        peer_cert_sha = get_peer_cert_sha256(writer).lower()
        challenge, _ = await asyncio.wait_for(read_frame(reader), timeout=timeout)
        if challenge.get("type") != "CHALLENGE":
            raise ProtocolError("Server did not send CHALLENGE")
        if str(challenge.get("certSha256", "")).lower() != peer_cert_sha:
            raise ProtocolError("Server certificate fingerprint mismatch in CHALLENGE")
        return reader, writer, peer_cert_sha, challenge

    async def _authenticate(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        device: TrustedDevice,
        peer_cert_sha: str,
        challenge: dict,
    ) -> None:
        if peer_cert_sha != device.cert_sha256.lower():
            raise ProtocolError("SECURITY ALERT: Peer TLS certificate does not match pinned device key!")
        if challenge.get("deviceId") != device.device_id:
            raise ProtocolError("Peer device ID does not match paired device")

        nonce_hex = str(challenge.get("nonce", ""))
        auth_hmac = compute_auth_hmac(
            device.shared_key_hex,
            "andropc-auth-c",
            nonce_hex,
            self.identity.device_id,
            device.device_id,
            self.identity.cert_sha256,
            peer_cert_sha,
        )
        await write_frame(
            writer,
            {
                "type": "AUTH",
                "deviceId": self.identity.device_id,
                "deviceName": self.store.config.device_name,
                "platform": "windows",
                "certSha256": self.identity.cert_sha256,
                "listenPort": self.get_listen_port(),
                "hmac": auth_hmac,
            },
        )
        resp, _ = await asyncio.wait_for(read_frame(reader), timeout=10.0)
        if resp.get("type") != "AUTH_OK":
            raise ProtocolError(resp.get("message", "Authentication rejected"))
        if not verify_auth_hmac(
            device.shared_key_hex,
            "andropc-auth-s",
            nonce_hex,
            device.device_id,
            self.identity.device_id,
            peer_cert_sha,
            self.identity.cert_sha256,
            str(resp.get("hmac", "")),
        ):
            raise ProtocolError("SECURITY ALERT: Server failed mutual HMAC verification!")

    async def pair_async(
        self,
        ip: str,
        port: int,
        expected_cert_sha256: str | None,
        ask_pin_async: Callable[[str, str], asyncio.Future[str | None]],
    ) -> TrustedDevice:
        reader, writer, peer_cert_sha, challenge = await self._connect_and_challenge(ip, port)
        try:
            if expected_cert_sha256 and peer_cert_sha != expected_cert_sha256.lower():
                raise ProtocolError("Peer certificate does not match discovery fingerprint!")

            peer_name = str(challenge.get("deviceName", "Android Device"))
            nonce_hex = str(challenge.get("nonce", ""))
            await write_frame(
                writer,
                {
                    "type": "PAIR_REQ",
                    "deviceId": self.identity.device_id,
                    "deviceName": self.store.config.device_name,
                    "platform": "windows",
                    "certSha256": self.identity.cert_sha256,
                    "listenPort": self.get_listen_port(),
                },
            )
            resp, _ = await asyncio.wait_for(read_frame(reader), timeout=15.0)
            if resp.get("type") == "PAIR_FAIL":
                raise ProtocolError(resp.get("message", "Pairing refused"))
            if resp.get("type") != "PAIR_CHALLENGE":
                raise ProtocolError("Unexpected pairing response")

            local_safety = compute_safety_code(self.identity.cert_sha256, peer_cert_sha)
            pin = await ask_pin_async(peer_name, local_safety)
            if not pin:
                raise RuntimeError("Pairing cancelled")

            client_rand = secrets.token_bytes(32).hex()
            proof = compute_pin_proof(pin.strip(), nonce_hex, self.identity.cert_sha256, peer_cert_sha)
            await write_frame(
                writer,
                {
                    "type": "PAIR_PROOF",
                    "pinProof": proof,
                    "clientRandom": client_rand,
                },
            )
            ok_hdr, _ = await asyncio.wait_for(read_frame(reader), timeout=20.0)
            if ok_hdr.get("type") != "PAIR_OK":
                raise ProtocolError(ok_hdr.get("message", "Pairing failed"))

            server_rand = str(ok_hdr.get("serverRandom", ""))
            if len(server_rand) != 64:
                raise ProtocolError("Invalid server key contribution")
            shared_key = derive_shared_key(client_rand, server_rand, self.identity.cert_sha256, peer_cert_sha)

            dev = TrustedDevice(
                device_id=str(ok_hdr["deviceId"]),
                device_name=str(ok_hdr.get("deviceName", peer_name))[:64],
                platform=str(ok_hdr.get("platform", "android"))[:24],
                cert_sha256=peer_cert_sha,
                shared_key_hex=shared_key,
                last_ip=ip,
                last_port=port,
                auto_accept=True,
            )
            self.store.upsert_device(dev)
            return dev
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    async def send_files_async(
        self,
        device: TrustedDevice,
        staged: list[StagedFile],
        on_progress: Callable[[TransferProgress], None],
        cancel_event: threading.Event,
    ) -> None:
        if not staged:
            return
        transfer_id = str(uuid.uuid4())
        total_bytes = sum(f.size for f in staged)
        on_progress(
            TransferProgress(
                transfer_id=transfer_id,
                direction="sending",
                peer_name=device.device_name,
                current_file="Connecting securely…",
                file_index=0,
                file_count=len(staged),
                bytes_done=0,
                total_bytes=total_bytes,
                speed_bps=0.0,
                status="active",
            )
        )

        reader, writer, peer_cert_sha, challenge = await self._connect_and_challenge(device.last_ip, device.last_port)
        bytes_sent_total = 0
        start_time = time.monotonic()
        try:
            await self._authenticate(reader, writer, device, peer_cert_sha, challenge)

            await write_frame(
                writer,
                {
                    "type": "TRANSFER_OFFER",
                    "transferId": transfer_id,
                    "files": [
                        {
                            "index": idx,
                            "name": sf.name,
                            "relPath": sf.rel_path,
                            "size": sf.size,
                            "mime": sf.mime,
                        }
                        for idx, sf in enumerate(staged)
                    ],
                },
            )
            on_progress(
                TransferProgress(
                    transfer_id=transfer_id,
                    direction="sending",
                    peer_name=device.device_name,
                    current_file="Waiting for phone to accept…",
                    file_index=0,
                    file_count=len(staged),
                    bytes_done=0,
                    total_bytes=total_bytes,
                    speed_bps=0.0,
                    status="pending_approval",
                )
            )

            decision, _ = await asyncio.wait_for(read_frame(reader), timeout=125.0)
            if decision.get("type") == "TRANSFER_DECLINE":
                raise RuntimeError(decision.get("reason", "Transfer declined by recipient"))
            if decision.get("type") != "TRANSFER_ACCEPT":
                raise ProtocolError("Unexpected response to TRANSFER_OFFER")

            for idx, sf in enumerate(staged):
                if cancel_event.is_set():
                    await write_frame(writer, {"type": "TRANSFER_CANCEL", "transferId": transfer_id, "reason": "Cancelled"})
                    raise RuntimeError("Cancelled")

                await write_frame(
                    writer,
                    {
                        "type": "FILE_META",
                        "transferId": transfer_id,
                        "index": idx,
                        "name": sf.name,
                        "relPath": sf.rel_path,
                        "size": sf.size,
                    },
                )

                hasher = hashlib.sha256()
                offset = 0
                with sf.local_path.open("rb") as fh:
                    while True:
                        if cancel_event.is_set():
                            await write_frame(writer, {"type": "TRANSFER_CANCEL", "transferId": transfer_id, "reason": "Cancelled"})
                            raise RuntimeError("Cancelled")
                        chunk = fh.read(CHUNK_SIZE)
                        if not chunk:
                            break
                        hasher.update(chunk)
                        await write_frame(
                            writer,
                            {
                                "type": "FILE_CHUNK",
                                "transferId": transfer_id,
                                "index": idx,
                                "offset": offset,
                                "size": len(chunk),
                            },
                            payload=chunk,
                        )
                        offset += len(chunk)
                        bytes_sent_total += len(chunk)
                        elapsed = max(0.05, time.monotonic() - start_time)
                        on_progress(
                            TransferProgress(
                                transfer_id=transfer_id,
                                direction="sending",
                                peer_name=device.device_name,
                                current_file=sf.name,
                                file_index=idx + 1,
                                file_count=len(staged),
                                bytes_done=bytes_sent_total,
                                total_bytes=total_bytes,
                                speed_bps=bytes_sent_total / elapsed,
                                status="active",
                            )
                        )

                await write_frame(
                    writer,
                    {
                        "type": "FILE_END",
                        "transferId": transfer_id,
                        "index": idx,
                        "sha256": hasher.hexdigest(),
                    },
                )
                ack, _ = await asyncio.wait_for(read_frame(reader), timeout=60.0)
                if ack.get("type") == "TRANSFER_CANCEL":
                    raise RuntimeError("Cancelled by recipient")
                if ack.get("type") != "FILE_ACK" or not ack.get("ok"):
                    raise RuntimeError(ack.get("error", f"Transfer failed on {sf.name}"))

                self.store.add_history(
                    HistoryEntry(
                        entry_id=f"{transfer_id}-{idx}",
                        direction="sent",
                        kind="file",
                        peer_name=device.device_name,
                        title=sf.name,
                        detail=f"{format_bytes(sf.size)} · SHA-256 verified",
                        path=str(sf.local_path),
                        verified=True,
                    )
                )

            await write_frame(writer, {"type": "TRANSFER_DONE", "transferId": transfer_id, "filesOk": len(staged)})
            elapsed = max(0.05, time.monotonic() - start_time)
            on_progress(
                TransferProgress(
                    transfer_id=transfer_id,
                    direction="sending",
                    peer_name=device.device_name,
                    current_file=f"Sent {len(staged)} file(s)",
                    file_index=len(staged),
                    file_count=len(staged),
                    bytes_done=total_bytes,
                    total_bytes=total_bytes,
                    speed_bps=bytes_sent_total / elapsed,
                    status="completed",
                )
            )
        except Exception as exc:
            status = "cancelled" if cancel_event.is_set() else "failed"
            on_progress(
                TransferProgress(
                    transfer_id=transfer_id,
                    direction="sending",
                    peer_name=device.device_name,
                    current_file="",
                    file_index=0,
                    file_count=len(staged),
                    bytes_done=bytes_sent_total,
                    total_bytes=total_bytes,
                    speed_bps=0.0,
                    status=status,
                    error=str(exc),
                )
            )
            raise
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    async def send_clipboard_async(self, device: TrustedDevice, text: str) -> None:
        if len(text.encode("utf-8")) > MAX_CLIPBOARD_BYTES:
            raise ValueError("Text snippet exceeds 1 MB limit")
        reader, writer, peer_cert_sha, challenge = await self._connect_and_challenge(device.last_ip, device.last_port)
        try:
            await self._authenticate(reader, writer, device, peer_cert_sha, challenge)
            msg_id = str(uuid.uuid4())
            await write_frame(writer, {"type": "CLIPBOARD_PUSH", "msgId": msg_id, "text": text})
            ack, _ = await asyncio.wait_for(read_frame(reader), timeout=10.0)
            if ack.get("type") != "CLIPBOARD_ACK" or not ack.get("ok"):
                raise RuntimeError("Recipient rejected clipboard push")
            self.store.add_history(
                HistoryEntry(
                    entry_id=msg_id,
                    direction="sent",
                    kind="clipboard",
                    peer_name=device.device_name,
                    title="Text snippet",
                    detail=f"{len(text)} chars",
                    text=text,
                    verified=True,
                )
            )
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    async def ping_async(self, device: TrustedDevice) -> bool:
        reader, writer, peer_cert_sha, challenge = await self._connect_and_challenge(device.last_ip, device.last_port, timeout=4.0)
        try:
            await self._authenticate(reader, writer, device, peer_cert_sha, challenge)
            await write_frame(writer, {"type": "PING", "ts": int(time.time())})
            pong, _ = await asyncio.wait_for(read_frame(reader), timeout=4.0)
            return pong.get("type") == "PONG"
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass
