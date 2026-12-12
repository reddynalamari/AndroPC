"""End-to-end TLS server <-> client pairing, file transfer, clipboard, and security rejection tests."""

import asyncio
import threading
import time
from pathlib import Path
import pytest

from andropc.client import TransferClient, expand_paths_to_staged_files
from andropc.config import ConfigStore
from andropc.crypto_identity import load_or_create_identity
from andropc.protocol import ProtocolError
from andropc.server import TransferServer


def _make_node(base: Path, name: str):
    store = ConfigStore(base / name)
    store.config.device_name = name
    store.config.download_dir = str(base / f"{name}_downloads")
    store.config.ask_before_accept = False
    store.save_config()
    ident = load_or_create_identity(store.identity_dir)
    return store, ident


def test_end_to_end_tls_pairing_transfer_and_pin_mismatch(tmp_path: Path):
    srv_store, srv_ident = _make_node(tmp_path, "WindowsPC")
    cli_store, cli_ident = _make_node(tmp_path, "AndroidSim")

    srv_store.config.ask_before_accept = False
    server = TransferServer(srv_store, srv_ident)
    # Use ephemeral free port by binding via _start_server? Actually TransferServer binds 49502..49510
    port = server.start()
    client = TransferClient(cli_store, cli_ident, lambda: 49509)

    try:
        pin = server.open_pairing()
        qr_json = server.build_pairing_qr_payload(["127.0.0.1"])
        assert qr_json is not None and pin in qr_json

        # 1. Wrong PIN must fail
        async def _wrong_pin(_name: str, _safety: str):
            return "000000" if pin != "000000" else "999999"

        with pytest.raises(ProtocolError):
            asyncio.run(client.pair_async("127.0.0.1", port, srv_ident.cert_sha256, _wrong_pin))

        # 2. Correct PIN succeeds and pairs both sides
        async def _right_pin(_name: str, _safety: str):
            return pin

        paired_dev = asyncio.run(client.pair_async("127.0.0.1", port, srv_ident.cert_sha256, _right_pin))
        assert paired_dev.device_id == srv_ident.device_id
        assert srv_store.get_device(cli_ident.device_id) is not None

        # 3. Send files + nested folder over verified TLS + mutual HMAC
        src_dir = tmp_path / "src"
        (src_dir / "nested").mkdir(parents=True)
        f1 = src_dir / "hello.txt"
        f2 = src_dir / "nested" / "binary.bin"
        f1.write_text("Hello AndroPC!", encoding="utf-8")
        f2.write_bytes(bytes(range(256)) * 2048)  # 512 KB

        staged = expand_paths_to_staged_files([f1, src_dir / "nested"])
        progress_events = []
        cancel_ev = threading.Event()
        asyncio.run(client.send_files_async(paired_dev, staged, progress_events.append, cancel_ev))

        assert any(p.status == "completed" for p in progress_events)
        dl_dir = Path(srv_store.config.download_dir)
        assert (dl_dir / "hello.txt").read_text(encoding="utf-8") == "Hello AndroPC!"
        assert (dl_dir / "nested" / "binary.bin").read_bytes() == bytes(range(256)) * 2048

        # 4. Clipboard push over authenticated TLS
        asyncio.run(client.send_clipboard_async(paired_dev, "https://github.com/reddynalamari/AndroPC"))
        assert srv_store.history[0].kind == "clipboard"
        assert "AndroPC" in srv_store.history[0].text

        # 5. Tampered pinned cert fingerprint must abort immediately!
        tampered = paired_dev
        tampered.cert_sha256 = "0" * 64
        with pytest.raises(ProtocolError, match="SECURITY ALERT"):
            asyncio.run(client.ping_async(tampered))
    finally:
        server.stop()
        time.sleep(0.1)
