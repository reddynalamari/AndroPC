"""Security primitives: path sanitization, rate limiting, and size/hash helpers."""

from __future__ import annotations

import hashlib
import os
import re
import time
from collections import deque
from pathlib import Path

from .version import PAIRING_LOCKOUT_SECONDS, PAIRING_MAX_ATTEMPTS

_WINDOWS_RESERVED = frozenset({
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
})
_INVALID_CHARS_RE = re.compile(r'[<>:"/\\|?*\x00-\x1f]')


class PathSecurityError(ValueError):
    """Raised when an incoming filename or relative path violates safety rules."""


def sanitize_filename(raw_name: str) -> str:
    """Sanitize a single filename component against traversal, control chars, and OS reserved names."""
    if not isinstance(raw_name, str):
        raise PathSecurityError("Filename must be a string")
    name = raw_name.strip().replace("\x00", "")
    # Reject any path separators in a leaf filename
    if "/" in name or "\\" in name:
        name = name.replace("\\", "/").split("/")[-1].strip()
    name = _INVALID_CHARS_RE.sub("_", name).strip(". ")
    if not name or name in (".", ".."):
        raise PathSecurityError(f"Unsafe filename: {raw_name!r}")
    stem = name.split(".")[0].upper()
    if stem in _WINDOWS_RESERVED:
        name = f"_{name}"
    if len(name) > 200:
        base, dot, ext = name.rpartition(".")
        if dot and len(ext) <= 16:
            name = f"{base[: 200 - len(ext) - 1]}.{ext}"
        else:
            name = name[:200]
    return name


def sanitize_relative_path(raw_rel_path: str | None, fallback_name: str) -> Path:
    """Convert an untrusted relative path into a safe, strictly relative Path inside the target folder."""
    if not raw_rel_path or not raw_rel_path.strip():
        return Path(sanitize_filename(fallback_name))

    normalized = raw_rel_path.replace("\\", "/").strip()
    if normalized.startswith("/") or (len(normalized) >= 2 and normalized[1] == ":"):
        raise PathSecurityError(f"Absolute path rejected: {raw_rel_path!r}")

    parts: list[str] = []
    for segment in normalized.split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            raise PathSecurityError(f"Path traversal rejected: {raw_rel_path!r}")
        parts.append(sanitize_filename(segment))

    if not parts:
        return Path(sanitize_filename(fallback_name))
    if len(parts) > 16:
        raise PathSecurityError("Nested folder depth exceeds safety limit (16)")
    return Path(*parts)


def resolve_unique_destination(base_dir: Path, rel_path: Path) -> Path:
    """Resolve destination inside base_dir, verifying containment and avoiding overwrites."""
    base_resolved = base_dir.resolve()
    candidate = (base_resolved / rel_path).resolve()
    if candidate != base_resolved and base_resolved not in candidate.parents:
        raise PathSecurityError(f"Destination escapes base directory: {candidate}")

    candidate.parent.mkdir(parents=True, exist_ok=True)
    if not candidate.exists():
        return candidate

    stem = candidate.stem
    suffix = candidate.suffix
    parent = candidate.parent
    for idx in range(1, 10_000):
        numbered = parent / f"{stem} ({idx}){suffix}"
        if not numbered.exists():
            return numbered
    raise PathSecurityError("Too many filename collisions in target directory")


def sha256_file(path: Path, chunk_size: int = 262144) -> str:
    """Compute lowercase SHA-256 hex digest of a file."""
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            buf = fh.read(chunk_size)
            if not buf:
                break
            h.update(buf)
    return h.hexdigest()


def format_bytes(size: int) -> str:
    """Human-readable byte formatter."""
    if size < 1024:
        return f"{size} B"
    units = ["KB", "MB", "GB", "TB"]
    val = float(size)
    for unit in units:
        val /= 1024.0
        if val < 1024.0 or unit == units[-1]:
            return f"{val:.1f} {unit}" if val < 100 else f"{val:.0f} {unit}"
    return f"{size} B"


class PairingRateLimiter:
    """Per-peer and global brute-force protection for 6-digit PIN pairing."""

    def __init__(
        self,
        max_attempts: int = PAIRING_MAX_ATTEMPTS,
        lockout_seconds: int = PAIRING_LOCKOUT_SECONDS,
    ) -> None:
        self.max_attempts = max_attempts
        self.lockout_seconds = lockout_seconds
        self._failures: deque[float] = deque()
        self._locked_until: float = 0.0

    def is_locked(self, now: float | None = None) -> tuple[bool, int]:
        t = time.monotonic() if now is None else now
        if t < self._locked_until:
            return True, max(1, int(self._locked_until - t + 0.999))
        return False, 0

    def record_failure(self, now: float | None = None) -> int:
        t = time.monotonic() if now is None else now
        while self._failures and t - self._failures[0] > self.lockout_seconds:
            self._failures.popleft()
        self._failures.append(t)
        if len(self._failures) >= self.max_attempts:
            self._locked_until = t + self.lockout_seconds
            self._failures.clear()
            return self.lockout_seconds
        return 0

    def reset(self) -> None:
        self._failures.clear()
        self._locked_until = 0.0
