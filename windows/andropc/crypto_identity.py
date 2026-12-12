"""Cryptographic identity, TLS contexts, PIN proofs, Safety Codes, and mutual HMAC auth."""

from __future__ import annotations

import datetime as dt
import hashlib
import hmac
import ipaddress
import os
import secrets
import ssl
import uuid
from dataclasses import dataclass
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


@dataclass(frozen=True)
class DeviceIdentity:
    """Device cryptographic identity backed by a persistent ECDSA P-256 X.509 cert."""

    device_id: str
    cert_path: Path
    key_path: Path
    cert_sha256: str


def compute_cert_sha256(cert_der: bytes) -> str:
    """Return lowercase 64-char hex SHA-256 fingerprint of DER-encoded X.509 cert."""
    return hashlib.sha256(cert_der).hexdigest()


def format_fingerprint(cert_sha256: str) -> str:
    """Format a 64-hex cert hash into readable 4-char uppercase groups."""
    clean = cert_sha256.upper()
    return " · ".join(clean[i : i + 4] for i in range(0, min(len(clean), 32), 4))


def compute_safety_code(cert_a_hex: str, cert_b_hex: str) -> str:
    """Compute a deterministic 16-hex-char (4x4) Safety Code identical on both peers."""
    pair = sorted((cert_a_hex.lower(), cert_b_hex.lower()))
    digest = hashlib.sha256(f"{pair[0]}:{pair[1]}".encode("utf-8")).hexdigest().upper()
    return " · ".join(digest[i : i + 4] for i in range(0, 16, 4))


def compute_pin_proof(pin: str, nonce_hex: str, client_cert_hex: str, server_cert_hex: str) -> str:
    """Compute HMAC-SHA256 proof of the 6-digit PIN bound to the TLS endpoints and nonce."""
    msg = f"andropc-pin-v1:{nonce_hex.lower()}:{client_cert_hex.lower()}:{server_cert_hex.lower()}".encode("utf-8")
    return hmac.new(pin.encode("utf-8"), msg, hashlib.sha256).hexdigest()


def verify_pin_proof(pin: str, nonce_hex: str, client_cert_hex: str, server_cert_hex: str, proof_hex: str) -> bool:
    expected = compute_pin_proof(pin, nonce_hex, client_cert_hex, server_cert_hex)
    return hmac.compare_digest(expected.lower(), proof_hex.lower())


def derive_shared_key(
    client_random_hex: str,
    server_random_hex: str,
    cert_a_hex: str,
    cert_b_hex: str,
) -> str:
    """Derive a 256-bit mutual authentication key over the verified TLS pairing tunnel."""
    pair = sorted((cert_a_hex.lower(), cert_b_hex.lower()))
    material = f"andropc-key-v1:{client_random_hex.lower()}:{server_random_hex.lower()}:{pair[0]}:{pair[1]}"
    return hashlib.sha256(material.encode("utf-8")).hexdigest()


def compute_auth_hmac(
    shared_key_hex: str,
    role_tag: str,
    nonce_hex: str,
    sender_id: str,
    peer_id: str,
    sender_cert_hex: str,
    peer_cert_hex: str,
) -> str:
    """Compute mutual authentication HMAC ('andropc-auth-c' or 'andropc-auth-s')."""
    msg = (
        f"{role_tag}:{nonce_hex.lower()}:{sender_id}:{peer_id}:"
        f"{sender_cert_hex.lower()}:{peer_cert_hex.lower()}"
    ).encode("utf-8")
    return hmac.new(bytes.fromhex(shared_key_hex), msg, hashlib.sha256).hexdigest()


def verify_auth_hmac(
    shared_key_hex: str,
    role_tag: str,
    nonce_hex: str,
    sender_id: str,
    peer_id: str,
    sender_cert_hex: str,
    peer_cert_hex: str,
    candidate_hex: str,
) -> bool:
    expected = compute_auth_hmac(
        shared_key_hex, role_tag, nonce_hex, sender_id, peer_id, sender_cert_hex, peer_cert_hex
    )
    return hmac.compare_digest(expected.lower(), candidate_hex.lower())


def load_or_create_identity(identity_dir: Path, device_id: str | None = None, rotate: bool = False) -> DeviceIdentity:
    """Load persistent ECDSA P-256 certificate & private key, or generate a fresh identity."""
    identity_dir.mkdir(parents=True, exist_ok=True)
    cert_path = identity_dir / "cert.pem"
    key_path = identity_dir / "key.pem"
    id_path = identity_dir / "device_id.txt"

    if not rotate and cert_path.exists() and key_path.exists() and id_path.exists():
        stored_id = id_path.read_text(encoding="utf-8").strip()
        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        cert_sha = compute_cert_sha256(cert.public_bytes(serialization.Encoding.DER))
        return DeviceIdentity(device_id=stored_id, cert_path=cert_path, key_path=key_path, cert_sha256=cert_sha)

    final_id = device_id or (id_path.read_text(encoding="utf-8").strip() if id_path.exists() and not rotate else str(uuid.uuid4()))
    private_key = ec.generate_private_key(ec.SECP256R1())
    now = dt.datetime.now(dt.timezone.utc)
    subject = issuer = x509.Name([
        x509.NameAttribute(NameOID.COMMON_NAME, f"AndroPC-{final_id[:8]}"),
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "AndroPC Local"),
    ])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(private_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.SubjectAlternativeName([
                x509.DNSName("andropc.local"),
                x509.IPAddress(ipaddress.IPv4Address("127.0.0.1")),
            ]),
            critical=False,
        )
        .sign(private_key, hashes.SHA256())
    )

    key_bytes = private_key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    cert_bytes = cert.public_bytes(serialization.Encoding.PEM)

    key_path.write_bytes(key_bytes)
    cert_path.write_bytes(cert_bytes)
    id_path.write_text(final_id, encoding="utf-8")

    if os.name != "nt":
        os.chmod(key_path, 0o600)

    cert_sha = compute_cert_sha256(cert.public_bytes(serialization.Encoding.DER))
    return DeviceIdentity(device_id=final_id, cert_path=cert_path, key_path=key_path, cert_sha256=cert_sha)


def create_server_ssl_context(identity: DeviceIdentity) -> ssl.SSLContext:
    """Create a TLS 1.2+ server SSLContext using the device identity cert/key."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(identity.cert_path), keyfile=str(identity.key_path))
    ctx.set_ciphers("ECDHE+AESGCM:ECDHE+CHACHA20")
    return ctx


def create_client_ssl_context() -> ssl.SSLContext:
    """Create a TLS 1.2+ client SSLContext; certificate authenticity is verified via SHA-256 pinning."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    # Self-signed P2P certs are verified explicitly by DER SHA-256 fingerprint pinning & HMAC.
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.set_ciphers("ECDHE+AESGCM:ECDHE+CHACHA20")
    return ctx


def generate_pairing_pin() -> str:
    """Generate a cryptographically random 6-digit pairing PIN."""
    return f"{secrets.randbelow(1_000_000):06d}"
