"""Asyncio TLS server for receiving pairing requests, files, and clipboard pushes."""

from __future__ import annotations

import asyncio
import datetime as dt
import hashlib
import os
import secrets
import shutil
import threading
import time
import uuid
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .config import ConfigStore, HistoryEntry, TrustedDevice
from .crypto_identity import (
    DeviceIdentity,
    compute_auth_hmac,
    compute_safety_code,
    create_server_ssl_context,
    derive_shared_key,
    generate_pairing_pin,
    verify_auth_hmac,
    verify_pin_proof,
)
from .protocol import ProtocolError, read_frame, write_frame
from .security import (
    PairingRateLimiter,
    PathSecurityError,
    format_bytes,
    resolve_unique_destination,
    sanitize_relative_path,
)
from .version import (
    MAX_CLIPBOARD_BYTES,
    PAIRING_TTL_SECONDS,
    PROTOCOL_VERSION,
    TRANSFER_PORT,
    TRANSFER_PORT_FALLBACK_MAX,
)


@dataclass
class TransferProgress:
    transfer_id: str
    direction: str  # "receiving" | "sending"
    peer_name: str
    current_file: str
    file_index: int
    file_count: int
    bytes_done: int
    total_bytes: int
    speed_bps: float
    status: str  # "pending_approval" | "active" | "completed" | "failed" | "cancelled"
    error: str = ""


@dataclass
class IncomingOffer:
    transfer_id: str
    peer: TrustedDevice
    files: list[dict]
    total_bytes: int
    decision_future: asyncio.Future[bool]
    loop: asyncio.AbstractEventLoop

    def respond(self, accept: bool) -> None:
        def _set() -> None:
            if not self.decision_future.done():
                self.decision_future.set_result(accept)

        self.loop.call_soon_threadsafe(_set)


class TransferServer:
    """Runs the AndroPC TLS server in a dedicated asyncio background thread."""

    def __init__(
        self,
        store: ConfigStore,
        identity: DeviceIdentity,
        on_progress: Callable[[TransferProgress], None] | None = None,
        on_incoming_offer: Callable[[IncomingOffer], None] | None = None,
        on_clipboard_received: Callable[[TrustedDevice, str], None] | None = None,
        on_paired: Callable[[TrustedDevice], None] | None = None,
        on_pairing_state: Callable[[bool, str | None, int], None] | None = None,
    ) -> None:
        self.store = store
        self.identity = identity
        self.on_progress = on_progress
        self.on_incoming_offer = on_incoming_offer
        self.on_clipboard_received = on_clipboard_received
        self.on_paired = on_paired
        self.on_pairing_state = on_pairing_state

        self.port: int = TRANSFER_PORT
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._server: asyncio.AbstractServer | None = None
        self._ready = threading.Event()
        self._rate_limiter = PairingRateLimiter()

        self._pair_lock = threading.Lock()
        self._pair_pin: str | None = None
        self._pair_expires: float = 0.0
        self._cancel_transfers: set[str] = set()
        self._log_lock = threading.Lock()
        self._logs: deque[str] = deque(maxlen=250)

    def log(self, msg: str) -> None:
        ts = dt.datetime.now().strftime("%H:%M:%S")
        with self._log_lock:
            self._logs.append(f"{ts}  {msg}")

    def get_logs(self) -> list[str]:
        with self._log_lock:
            return list(self._logs)

    def clear_logs(self) -> None:
        with self._log_lock:
            self._logs.clear()

    def start(self) -> int:
        self._ready.clear()
        self._thread = threading.Thread(target=self._run_loop, name="andropc-tls-server", daemon=True)
        self._thread.start()
        self._ready.wait(timeout=5.0)
        return self.port

    def stop(self) -> None:
        if self._loop and self._loop.is_running():
            self._loop.call_soon_threadsafe(self._loop.stop)

    def open_pairing(self, ttl_seconds: int = PAIRING_TTL_SECONDS) -> str:
        pin = generate_pairing_pin()
        with self._pair_lock:
            self._pair_pin = pin
            self._pair_expires = time.monotonic() + ttl_seconds
        self.log(f"Pairing opened (PIN {pin}, TTL {ttl_seconds}s)")
        if self.on_pairing_state:
            self.on_pairing_state(True, pin, ttl_seconds)
        return pin

    def close_pairing(self) -> None:
        with self._pair_lock:
            self._pair_pin = None
            self._pair_expires = 0.0
        if self.on_pairing_state:
            self.on_pairing_state(False, None, 0)

    def is_pairing_open(self) -> bool:
        with self._pair_lock:
            if self._pair_pin and time.monotonic() < self._pair_expires:
                return True
            if self._pair_pin is not None:
                self._pair_pin = None
                self._pair_expires = 0.0
            return False

    def pairing_remaining_seconds(self) -> int:
        with self._pair_lock:
            if not self._pair_pin:
                return 0
            rem = int(self._pair_expires - time.monotonic())
            if rem <= 0:
                self._pair_pin = None
                self._pair_expires = 0.0
                return 0
            return rem

    def build_pairing_qr_payload(self, ips: list[str]) -> str | None:
        """Build the JSON string encoded in the Windows QR code when pairing mode is active."""
        import json

        with self._pair_lock:
            if not self._pair_pin or time.monotonic() >= self._pair_expires:
                return None
            pin = self._pair_pin
        primary_ip = ips[0] if ips else ""
        return json.dumps(
            {
                "proto": "andropc",
                "v": PROTOCOL_VERSION,
                "ip": primary_ip,
                "ips": ips[:8],
                "port": self.port,
                "id": self.identity.device_id,
                "name": self.store.config.device_name,
                "cert": self.identity.cert_sha256,
                "pin": pin,
            },
            separators=(",", ":"),
        )

    def cancel_transfer(self, transfer_id: str) -> None:
        self._cancel_transfers.add(transfer_id)

    def _run_loop(self) -> None:
        self._loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self._loop)
        try:
            self._loop.run_until_complete(self._start_server())
            self._ready.set()
            self._loop.run_forever()
        finally:
            if self._server:
                self._server.close()
            self._loop.close()

    async def _start_server(self) -> None:
        ssl_ctx = create_server_ssl_context(self.identity)
        last_err: OSError | None = None
        for candidate in range(TRANSFER_PORT, TRANSFER_PORT_FALLBACK_MAX + 1):
            try:
                self._server = await asyncio.start_server(
                    self._handle_client,
                    host="0.0.0.0",
                    port=candidate,
                    ssl=ssl_ctx,
                    limit=1024 * 1024,
                )
                self.port = candidate
                self.log(f"TLS server listening on 0.0.0.0:{candidate}")
                return
            except OSError as exc:
                self.log(f"Port {candidate} unavailable: {exc}")
                last_err = exc
        raise RuntimeError(f"Could not bind TLS port {TRANSFER_PORT}..{TRANSFER_PORT_FALLBACK_MAX}: {last_err}")

    async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        peer_addr = writer.get_extra_info("peername")
        peer_ip = peer_addr[0] if isinstance(peer_addr, tuple) else ""
        self.log(f"Incoming TLS connection from {peer_ip}")
        nonce_hex = secrets.token_bytes(32).hex()
        authed_device: TrustedDevice | None = None

        try:
            await write_frame(
                writer,
                {
                    "type": "CHALLENGE",
                    "protocol": PROTOCOL_VERSION,
                    "deviceId": self.identity.device_id,
                    "deviceName": self.store.config.device_name,
                    "platform": "windows",
                    "nonce": nonce_hex,
                    "certSha256": self.identity.cert_sha256,
                },
            )

            while True:
                try:
                    header, _ = await asyncio.wait_for(read_frame(reader), timeout=60.0)
                except asyncio.IncompleteReadError:
                    break
                msg_type = header.get("type")

                if msg_type == "PAIR_REQ":
                    authed_device = await self._handle_pairing(reader, writer, header, nonce_hex, peer_ip)
                    if authed_device is None:
                        break
                    continue

                if msg_type == "AUTH":
                    authed_device = await self._handle_auth(writer, header, nonce_hex, peer_ip)
                    if authed_device is None:
                        break
                    continue

                if authed_device is None:
                    await write_frame(writer, {"type": "ERROR", "code": "UNAUTHENTICATED", "message": "Authenticate first"})
                    break

                if msg_type == "PING":
                    await write_frame(
                        writer,
                        {
                            "type": "PONG",
                            "ts": header.get("ts", 0),
                            "deviceId": self.identity.device_id,
                            "deviceName": self.store.config.device_name,
                            "platform": "windows",
                        },
                    )
                elif msg_type == "CLIPBOARD_PUSH":
                    await self._handle_clipboard(writer, authed_device, header)
                elif msg_type == "TRANSFER_OFFER":
                    await self._handle_transfer(reader, writer, authed_device, header)
                else:
                    await write_frame(writer, {"type": "ERROR", "code": "UNKNOWN_TYPE", "message": f"Unsupported: {msg_type}"})

        except (ProtocolError, asyncio.TimeoutError, ConnectionError, OSError) as exc:
            self.log(f"Connection from {peer_ip} closed: {type(exc).__name__}: {exc}")
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _handle_pairing(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        req: dict,
        nonce_hex: str,
        peer_ip: str,
    ) -> TrustedDevice | None:
        locked, wait_s = self._rate_limiter.is_locked()
        if locked:
            await write_frame(writer, {"type": "PAIR_FAIL", "message": f"Too many attempts. Locked for {wait_s}s."})
            return None

        if not self.is_pairing_open():
            await write_frame(writer, {"type": "PAIR_FAIL", "message": "Pairing mode is closed on this PC. Open Pairing on PC first."})
            return None

        client_id = str(req.get("deviceId", "")).strip()
        client_name = str(req.get("deviceName", "Android Device")).strip()[:64]
        client_platform = str(req.get("platform", "android")).strip()[:24]
        client_cert = str(req.get("certSha256", "")).strip().lower()
        client_port = int(req.get("listenPort", TRANSFER_PORT)) if isinstance(req.get("listenPort"), int) else TRANSFER_PORT
        if not client_id or len(client_cert) != 64:
            await write_frame(writer, {"type": "PAIR_FAIL", "message": "Invalid pairing request"})
            return None

        safety_code = compute_safety_code(self.identity.cert_sha256, client_cert)
        await write_frame(writer, {"type": "PAIR_CHALLENGE", "safetyCode": safety_code})

        proof_hdr, _ = await asyncio.wait_for(read_frame(reader), timeout=120.0)
        if proof_hdr.get("type") != "PAIR_PROOF":
            await write_frame(writer, {"type": "PAIR_FAIL", "message": "Expected PAIR_PROOF"})
            return None

        proof_hex = str(proof_hdr.get("pinProof", ""))
        client_rand = str(proof_hdr.get("clientRandom", ""))
        with self._pair_lock:
            pin = self._pair_pin

        if not pin or len(client_rand) != 64 or not verify_pin_proof(pin, nonce_hex, client_cert, self.identity.cert_sha256, proof_hex):
            lock_s = self._rate_limiter.record_failure()
            msg = f"Invalid PIN. Locked for {lock_s}s." if lock_s else "Invalid 6-digit PIN."
            self.log(f"Pairing failed for {client_name} ({peer_ip}): {msg}")
            await write_frame(writer, {"type": "PAIR_FAIL", "message": msg})
            return None

        self._rate_limiter.reset()
        server_rand = secrets.token_bytes(32).hex()
        shared_key = derive_shared_key(client_rand, server_rand, client_cert, self.identity.cert_sha256)

        dev = TrustedDevice(
            device_id=client_id,
            device_name=client_name,
            platform=client_platform,
            cert_sha256=client_cert,
            shared_key_hex=shared_key,
            last_ip=peer_ip,
            last_port=client_port,
            auto_accept=True,
        )
        self.store.upsert_device(dev)
        self.close_pairing()
        self.log(f"Paired with {client_name} ({peer_ip})")

        await write_frame(
            writer,
            {
                "type": "PAIR_OK",
                "deviceId": self.identity.device_id,
                "deviceName": self.store.config.device_name,
                "platform": "windows",
                "certSha256": self.identity.cert_sha256,
                "serverRandom": server_rand,
            },
        )
        if self.on_paired:
            self.on_paired(dev)
        return dev

    async def _handle_auth(
        self,
        writer: asyncio.StreamWriter,
        hdr: dict,
        nonce_hex: str,
        peer_ip: str,
    ) -> TrustedDevice | None:
        client_id = str(hdr.get("deviceId", ""))
        client_cert = str(hdr.get("certSha256", "")).lower()
        client_hmac = str(hdr.get("hmac", ""))

        dev = self.store.get_device(client_id)
        if dev is None:
            await write_frame(writer, {"type": "AUTH_FAIL", "message": "Device is not paired"})
            return None
        if dev.cert_sha256.lower() != client_cert:
            await write_frame(writer, {"type": "AUTH_FAIL", "message": "Certificate fingerprint mismatch"})
            return None
        if not verify_auth_hmac(
            dev.shared_key_hex,
            "andropc-auth-c",
            nonce_hex,
            client_id,
            self.identity.device_id,
            client_cert,
            self.identity.cert_sha256,
            client_hmac,
        ):
            await write_frame(writer, {"type": "AUTH_FAIL", "message": "Invalid authentication token"})
            return None

        if peer_ip and peer_ip != dev.last_ip:
            dev.last_ip = peer_ip
            if isinstance(hdr.get("listenPort"), int):
                dev.last_port = hdr["listenPort"]
            self.store.upsert_device(dev)

        server_hmac = compute_auth_hmac(
            dev.shared_key_hex,
            "andropc-auth-s",
            nonce_hex,
            self.identity.device_id,
            client_id,
            self.identity.cert_sha256,
            client_cert,
        )
        await write_frame(writer, {"type": "AUTH_OK", "hmac": server_hmac})
        return dev

    async def _handle_clipboard(self, writer: asyncio.StreamWriter, dev: TrustedDevice, hdr: dict) -> None:
        msg_id = str(hdr.get("msgId", uuid.uuid4()))
        text = hdr.get("text")
        if not isinstance(text, str) or len(text.encode("utf-8")) > MAX_CLIPBOARD_BYTES:
            await write_frame(writer, {"type": "CLIPBOARD_ACK", "msgId": msg_id, "ok": False})
            return

        self.store.add_history(
            HistoryEntry(
                entry_id=msg_id,
                direction="received",
                kind="clipboard",
                peer_name=dev.device_name,
                title="Text snippet",
                detail=f"{len(text)} chars",
                text=text,
                verified=True,
            )
        )
        await write_frame(writer, {"type": "CLIPBOARD_ACK", "msgId": msg_id, "ok": True})
        if self.on_clipboard_received:
            self.on_clipboard_received(dev, text)

    async def _handle_transfer(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        dev: TrustedDevice,
        offer: dict,
    ) -> None:
        transfer_id = str(offer.get("transferId", uuid.uuid4()))
        files = offer.get("files")
        if not isinstance(files, list) or not files:
            await write_frame(writer, {"type": "TRANSFER_DECLINE", "transferId": transfer_id, "reason": "Empty offer"})
            return

        total_bytes = sum(max(0, int(f.get("size", 0))) for f in files if isinstance(f, dict))
        max_mb = self.store.config.max_transfer_mb
        if max_mb > 0 and total_bytes > max_mb * 1024 * 1024:
            await write_frame(
                writer,
                {"type": "TRANSFER_DECLINE", "transferId": transfer_id, "reason": f"Exceeds {max_mb} MB safety limit"},
            )
            return

        base_dir = Path(self.store.config.download_dir)
        base_dir.mkdir(parents=True, exist_ok=True)
        free_bytes = shutil.disk_usage(base_dir).free
        if total_bytes > free_bytes:
            await write_frame(writer, {"type": "TRANSFER_DECLINE", "transferId": transfer_id, "reason": "Not enough disk space"})
            return

        require_confirm = self.store.config.ask_before_accept or not dev.auto_accept
        if require_confirm and self.on_incoming_offer and self._loop:
            fut: asyncio.Future[bool] = self._loop.create_future()
            self.on_incoming_offer(
                IncomingOffer(
                    transfer_id=transfer_id,
                    peer=dev,
                    files=files,
                    total_bytes=total_bytes,
                    decision_future=fut,
                    loop=self._loop,
                )
            )
            self._emit_progress(transfer_id, "receiving", dev.device_name, "Waiting for approval…", 0, len(files), 0, total_bytes, 0.0, "pending_approval")
            try:
                accepted = await asyncio.wait_for(fut, timeout=120.0)
            except asyncio.TimeoutError:
                accepted = False
            if not accepted:
                await write_frame(writer, {"type": "TRANSFER_DECLINE", "transferId": transfer_id, "reason": "Declined by user"})
                self._emit_progress(transfer_id, "receiving", dev.device_name, "", 0, len(files), 0, total_bytes, 0.0, "cancelled", "Declined")
                return

        await write_frame(writer, {"type": "TRANSFER_ACCEPT", "transferId": transfer_id})

        bytes_done_total = 0
        start_time = time.monotonic()
        files_ok = 0
        current_part: Path | None = None
        current_fh = None

        try:
            for expected_idx in range(len(files)):
                meta_hdr, _ = await asyncio.wait_for(read_frame(reader), timeout=60.0)
                if meta_hdr.get("type") == "TRANSFER_CANCEL":
                    raise RuntimeError("Cancelled by sender")
                if meta_hdr.get("type") != "FILE_META":
                    raise ProtocolError(f"Expected FILE_META, got {meta_hdr.get('type')}")

                raw_name = str(meta_hdr.get("name", "file"))
                raw_rel = meta_hdr.get("relPath")
                file_size = int(meta_hdr.get("size", 0))
                if file_size < 0:
                    raise ProtocolError("Negative file size")

                try:
                    safe_rel = sanitize_relative_path(raw_rel if isinstance(raw_rel, str) else None, raw_name)
                    dest_path = resolve_unique_destination(base_dir, safe_rel)
                except PathSecurityError as exc:
                    await write_frame(writer, {"type": "FILE_ACK", "transferId": transfer_id, "index": expected_idx, "ok": False, "error": str(exc)})
                    raise

                current_part = dest_path.with_name(f".{dest_path.name}.{uuid.uuid4().hex[:8]}.andropc_part")
                hasher = hashlib.sha256()
                received_file_bytes = 0
                current_fh = current_part.open("wb")

                while True:
                    if transfer_id in self._cancel_transfers:
                        await write_frame(writer, {"type": "TRANSFER_CANCEL", "transferId": transfer_id, "reason": "Cancelled by receiver"})
                        raise RuntimeError("Cancelled by receiver")

                    frame_hdr, payload = await asyncio.wait_for(read_frame(reader), timeout=60.0)
                    ftype = frame_hdr.get("type")
                    if ftype == "FILE_CHUNK":
                        current_fh.write(payload)
                        hasher.update(payload)
                        received_file_bytes += len(payload)
                        bytes_done_total += len(payload)
                        if received_file_bytes > file_size:
                            raise ProtocolError("Sender exceeded declared file size")
                        elapsed = max(0.05, time.monotonic() - start_time)
                        self._emit_progress(
                            transfer_id,
                            "receiving",
                            dev.device_name,
                            dest_path.name,
                            expected_idx + 1,
                            len(files),
                            bytes_done_total,
                            total_bytes,
                            bytes_done_total / elapsed,
                            "active",
                        )
                    elif ftype == "FILE_END":
                        expected_sha = str(frame_hdr.get("sha256", "")).lower()
                        break
                    elif ftype == "TRANSFER_CANCEL":
                        raise RuntimeError("Cancelled by sender")
                    else:
                        raise ProtocolError(f"Unexpected frame during file stream: {ftype}")

                current_fh.close()
                current_fh = None

                actual_sha = hasher.hexdigest().lower()
                if received_file_bytes != file_size or actual_sha != expected_sha:
                    current_part.unlink(missing_ok=True)
                    await write_frame(writer, {"type": "FILE_ACK", "transferId": transfer_id, "index": expected_idx, "ok": False, "error": "SHA-256 verification failed"})
                    raise RuntimeError("SHA-256 integrity verification failed")

                os.replace(current_part, dest_path)
                current_part = None
                files_ok += 1
                await write_frame(writer, {"type": "FILE_ACK", "transferId": transfer_id, "index": expected_idx, "ok": True})

                self.store.add_history(
                    HistoryEntry(
                        entry_id=f"{transfer_id}-{expected_idx}",
                        direction="received",
                        kind="file",
                        peer_name=dev.device_name,
                        title=dest_path.name,
                        detail=f"{format_bytes(file_size)} · SHA-256 verified",
                        path=str(dest_path),
                        verified=True,
                    )
                )

            done_hdr, _ = await asyncio.wait_for(read_frame(reader), timeout=30.0)
            if done_hdr.get("type") != "TRANSFER_DONE":
                raise ProtocolError("Expected TRANSFER_DONE")

            elapsed = max(0.05, time.monotonic() - start_time)
            self._emit_progress(
                transfer_id,
                "receiving",
                dev.device_name,
                f"{files_ok} file(s) saved",
                len(files),
                len(files),
                total_bytes,
                total_bytes,
                bytes_done_total / elapsed,
                "completed",
            )
        except Exception as exc:
            if current_fh is not None:
                try:
                    current_fh.close()
                except Exception:
                    pass
            if current_part is not None:
                current_part.unlink(missing_ok=True)
            self._emit_progress(
                transfer_id,
                "receiving",
                dev.device_name,
                "",
                files_ok,
                len(files),
                bytes_done_total,
                total_bytes,
                0.0,
                "failed",
                str(exc),
            )
        finally:
            self._cancel_transfers.discard(transfer_id)

    def _emit_progress(
        self,
        transfer_id: str,
        direction: str,
        peer_name: str,
        current_file: str,
        file_index: int,
        file_count: int,
        bytes_done: int,
        total_bytes: int,
        speed_bps: float,
        status: str,
        error: str = "",
    ) -> None:
        if self.on_progress:
            self.on_progress(
                TransferProgress(
                    transfer_id=transfer_id,
                    direction=direction,
                    peer_name=peer_name,
                    current_file=current_file,
                    file_index=file_index,
                    file_count=file_count,
                    bytes_done=bytes_done,
                    total_bytes=total_bytes,
                    speed_bps=speed_bps,
                    status=status,
                    error=error,
                )
            )
