"""Cryptographic identity, PIN proof, Safety Code, and updater verification tests."""

from pathlib import Path

from andropc.crypto_identity import (
    compute_auth_hmac,
    compute_safety_code,
    derive_shared_key,
    generate_pairing_pin,
    load_or_create_identity,
    verify_auth_hmac,
    verify_pin_proof,
    compute_pin_proof,
)
from andropc.updater import is_newer_version, parse_sha256sums


def test_identity_persists_and_rotates(tmp_path: Path):
    id1 = load_or_create_identity(tmp_path / "id")
    id2 = load_or_create_identity(tmp_path / "id")
    assert id1.device_id == id2.device_id
    assert id1.cert_sha256 == id2.cert_sha256

    id3 = load_or_create_identity(tmp_path / "id", rotate=True)
    assert id3.device_id != id1.device_id
    assert id3.cert_sha256 != id1.cert_sha256


def test_safety_code_is_symmetric():
    a = "a" * 64
    b = "f" * 64
    assert compute_safety_code(a, b) == compute_safety_code(b, a)
    assert len(compute_safety_code(a, b).split(" · ")) == 4


def test_pin_proof_and_mutual_auth():
    pin = generate_pairing_pin()
    assert len(pin) == 6 and pin.isdigit()
    nonce = "11" * 32
    cert_c = "22" * 32
    cert_s = "33" * 32

    proof = compute_pin_proof(pin, nonce, cert_c, cert_s)
    assert verify_pin_proof(pin, nonce, cert_c, cert_s, proof) is True
    assert verify_pin_proof("000000" if pin != "000000" else "999999", nonce, cert_c, cert_s, proof) is False
    assert verify_pin_proof(pin, "44" * 32, cert_c, cert_s, proof) is False

    key = derive_shared_key("aa" * 32, "bb" * 32, cert_c, cert_s)
    mac = compute_auth_hmac(key, "andropc-auth-c", nonce, "dev-c", "dev-s", cert_c, cert_s)
    assert verify_auth_hmac(key, "andropc-auth-c", nonce, "dev-c", "dev-s", cert_c, cert_s, mac) is True
    assert verify_auth_hmac(key, "andropc-auth-s", nonce, "dev-c", "dev-s", cert_c, cert_s, mac) is False


def test_updater_version_and_checksum_parsing():
    assert is_newer_version("v0.2.0", "0.1.0") is True
    assert is_newer_version("v0.1.0", "0.1.0") is False
    assert is_newer_version("v0.0.9", "0.1.0") is False

    sums = parse_sha256sums(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  AndroPC-v0.1.0-win64.exe\n"
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa *AndroPC-v0.1.0.apk\n"
    )
    assert sums["AndroPC-v0.1.0-win64.exe"].startswith("e3b0c4")
    assert sums["AndroPC-v0.1.0.apk"] == "a" * 64
