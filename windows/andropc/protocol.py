"""Framed TLS wire protocol compatible with the AndroPC Android application."""

from __future__ import annotations

import asyncio
import json
import struct
from typing import Any

from .version import CHUNK_SIZE, MAX_HEADER_BYTES


class ProtocolError(RuntimeError):
    """Raised on malformed, oversized, or unexpected protocol frames."""


async def write_frame(
    writer: asyncio.StreamWriter,
    header: dict[str, Any],
    payload: bytes | memoryview = b"",
) -> None:
    """Serialize and write one length-prefixed JSON header + optional binary payload."""
    header_bytes = json.dumps(header, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    if len(header_bytes) > MAX_HEADER_BYTES:
        raise ProtocolError(f"Header exceeds limit ({len(header_bytes)} bytes)")
    if payload and len(payload) > CHUNK_SIZE:
        raise ProtocolError(f"Payload chunk exceeds limit ({len(payload)} bytes)")
    writer.write(struct.pack(">I", len(header_bytes)))
    writer.write(header_bytes)
    if payload:
        writer.write(payload)
    await writer.drain()


async def read_frame(reader: asyncio.StreamReader) -> tuple[dict[str, Any], bytes]:
    """Read one framed message and optional FILE_CHUNK binary payload."""
    len_buf = await reader.readexactly(4)
    (header_len,) = struct.unpack(">I", len_buf)
    if header_len <= 0 or header_len > MAX_HEADER_BYTES:
        raise ProtocolError(f"Invalid frame header length: {header_len}")

    header_bytes = await reader.readexactly(header_len)
    try:
        header = json.loads(header_bytes.decode("utf-8"))
    except Exception as exc:
        raise ProtocolError(f"Malformed JSON frame: {exc}") from exc

    if not isinstance(header, dict) or not isinstance(header.get("type"), str):
        raise ProtocolError("Frame missing string 'type'")

    payload = b""
    if header["type"] == "FILE_CHUNK":
        size = header.get("size")
        if not isinstance(size, int) or size <= 0 or size > CHUNK_SIZE:
            raise ProtocolError(f"Invalid FILE_CHUNK size: {size!r}")
        payload = await reader.readexactly(size)
    return header, payload


def get_peer_cert_sha256(writer_or_transport: asyncio.StreamWriter | asyncio.Transport) -> str:
    """Extract the peer X.509 DER certificate SHA-256 fingerprint from an active TLS stream."""
    import hashlib

    transport = (
        writer_or_transport.transport
        if isinstance(writer_or_transport, asyncio.StreamWriter)
        else writer_or_transport
    )
    ssl_obj = transport.get_extra_info("ssl_object")
    if ssl_obj is None:
        raise ProtocolError("Connection is not using TLS")
    cert_der = ssl_obj.getpeercert(binary_form=True)
    if not cert_der:
        raise ProtocolError("Peer did not present an X.509 certificate")
    return hashlib.sha256(cert_der).hexdigest()
