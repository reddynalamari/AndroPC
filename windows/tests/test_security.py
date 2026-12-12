"""Security unit tests for path sanitization, containment, and pairing rate limiting."""

from pathlib import Path
import pytest

from andropc.security import (
    PairingRateLimiter,
    PathSecurityError,
    resolve_unique_destination,
    sanitize_filename,
    sanitize_relative_path,
    sha256_file,
)


def test_sanitize_filename_blocks_reserved_and_control_chars():
    assert sanitize_filename("CON") == "_CON"
    assert sanitize_filename("nul.txt") == "_nul.txt"
    assert sanitize_filename("COM1.log") == "_COM1.log"
    assert sanitize_filename("hello\x00world.txt") == "helloworld.txt"
    assert sanitize_filename("a<b>c:d/e\\f|g?h*i.jpg").endswith(".jpg")


def test_sanitize_filename_rejects_empty_and_dot_entries():
    for bad in ("", "   ", ".", "..", "..."):
        with pytest.raises(PathSecurityError):
            sanitize_filename(bad)


def test_sanitize_relative_path_blocks_traversal_and_absolute():
    for bad in ("../secret.txt", "a/../../b.txt", "..\\evil.exe", "/etc/passwd", "C:\\Windows\\system32\\cmd.exe"):
        with pytest.raises(PathSecurityError):
            sanitize_relative_path(bad, "fallback.bin")

    deep = "/".join(["d"] * 17) + "/file.txt"
    with pytest.raises(PathSecurityError):
        sanitize_relative_path(deep, "file.txt")

    safe = sanitize_relative_path("Vacation/2026/photo.jpg", "photo.jpg")
    assert safe == Path("Vacation/2026/photo.jpg")


def test_resolve_unique_destination_prevents_overwrite(tmp_path: Path):
    base = tmp_path / "dl"
    first = resolve_unique_destination(base, Path("report.pdf"))
    first.write_bytes(b"one")
    second = resolve_unique_destination(base, Path("report.pdf"))
    assert second.name == "report (1).pdf"
    second.write_bytes(b"two")
    third = resolve_unique_destination(base, Path("report.pdf"))
    assert third.name == "report (2).pdf"


def test_pairing_rate_limiter_locks_after_five_failures():
    rl = PairingRateLimiter(max_attempts=5, lockout_seconds=60)
    t = 100.0
    for i in range(4):
        assert rl.record_failure(now=t + i) == 0
        assert rl.is_locked(now=t + i)[0] is False
    assert rl.record_failure(now=t + 4) == 60
    locked, rem = rl.is_locked(now=t + 10)
    assert locked is True
    assert 50 <= rem <= 55
    assert rl.is_locked(now=t + 70)[0] is False


def test_sha256_file(tmp_path: Path):
    f = tmp_path / "sample.bin"
    f.write_bytes(b"AndroPC")
    assert len(sha256_file(f)) == 64
