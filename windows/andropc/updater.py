"""GitHub Releases updater for Windows with mandatory SHA-256 verification."""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .version import APP_VERSION, GITHUB_OWNER, GITHUB_REPO

RELEASES_API = f"https://api.github.com/repos/{GITHUB_OWNER}/{GITHUB_REPO}/releases?per_page=10"


@dataclass(frozen=True)
class WindowsReleaseInfo:
    tag: str
    title: str
    notes: str
    published_at: str
    exe_name: str
    exe_url: str
    exe_size: int
    sha256: str | None


def parse_version_tuple(tag: str) -> tuple[int, ...]:
    nums = [int(x) for x in re.findall(r"\d+", tag.lstrip("vV"))]
    return tuple(nums) if nums else (0,)


def is_newer_version(candidate_tag: str, current_version: str = APP_VERSION) -> bool:
    a = parse_version_tuple(candidate_tag)
    b = parse_version_tuple(current_version)
    width = max(len(a), len(b))
    a += (0,) * (width - len(a))
    b += (0,) * (width - len(b))
    return a > b


def parse_sha256sums(text: str) -> dict[str, str]:
    sums: dict[str, str] = {}
    for line in text.splitlines():
        parts = line.strip().split()
        if len(parts) >= 2 and len(parts[0]) == 64:
            filename = parts[-1].lstrip("*").split("/")[-1]
            sums[filename] = parts[0].lower()
    return sums


def fetch_windows_releases(timeout: float = 12.0) -> list[WindowsReleaseInfo]:
    req = urllib.request.Request(
        RELEASES_API,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": f"AndroPC-Windows/{APP_VERSION}",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = json.loads(resp.read().decode("utf-8"))

    out: list[WindowsReleaseInfo] = []
    for rel in data:
        if rel.get("draft") or rel.get("prerelease"):
            continue
        assets = rel.get("assets") or []
        exe_asset = next((a for a in assets if str(a.get("name", "")).lower().endswith(".exe")), None)
        if not exe_asset:
            continue
        sums_asset = next((a for a in assets if a.get("name") == "SHA256SUMS.txt"), None)
        sha_map: dict[str, str] = {}
        if sums_asset and sums_asset.get("browser_download_url"):
            try:
                sreq = urllib.request.Request(
                    sums_asset["browser_download_url"],
                    headers={"User-Agent": f"AndroPC-Windows/{APP_VERSION}"},
                )
                with urllib.request.urlopen(sreq, timeout=timeout) as sresp:
                    sha_map = parse_sha256sums(sresp.read().decode("utf-8"))
            except Exception:
                pass
        exe_name = str(exe_asset["name"])
        sha_val = sha_map.get(exe_name)
        if not sha_val:
            digest = str(exe_asset.get("digest") or "")
            if digest.startswith("sha256:"):
                sha_val = digest.removeprefix("sha256:").lower()
        out.append(
            WindowsReleaseInfo(
                tag=str(rel.get("tag_name", "")),
                title=str(rel.get("name") or rel.get("tag_name") or ""),
                notes=str(rel.get("body") or ""),
                published_at=str(rel.get("published_at") or "")[:10],
                exe_name=exe_name,
                exe_url=str(exe_asset["browser_download_url"]),
                exe_size=int(exe_asset.get("size") or 0),
                sha256=sha_val,
            )
        )
    return out


def download_and_verify_release(
    release: WindowsReleaseInfo,
    on_progress: Callable[[float], None] | None = None,
) -> Path:
    """Download release EXE and strictly verify its SHA-256 checksum."""
    if not release.sha256:
        raise RuntimeError("Release is missing SHA-256 checksum; refusing unverified update.")

    tmp_dir = Path(tempfile.gettempdir()) / "AndroPC_Update"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    dest = tmp_dir / release.exe_name

    req = urllib.request.Request(release.exe_url, headers={"User-Agent": f"AndroPC-Windows/{APP_VERSION}"})
    hasher = hashlib.sha256()
    downloaded = 0
    with urllib.request.urlopen(req, timeout=60.0) as resp, dest.open("wb") as fh:
        total = int(resp.headers.get("Content-Length") or release.exe_size or 0)
        while True:
            chunk = resp.read(131072)
            if not chunk:
                break
            fh.write(chunk)
            hasher.update(chunk)
            downloaded += len(chunk)
            if on_progress and total > 0:
                on_progress(min(1.0, downloaded / total))

    actual = hasher.hexdigest().lower()
    if actual != release.sha256.lower():
        dest.unlink(missing_ok=True)
        raise RuntimeError("Downloaded executable failed SHA-256 verification!")
    return dest


def apply_verified_update_and_restart(verified_exe: Path) -> None:
    """Replace the running frozen executable safely after exit and relaunch."""
    if not getattr(sys, "frozen", False):
        raise RuntimeError(f"Verified update saved to {verified_exe}. Running from source; replace manually.")

    current_exe = Path(sys.executable).resolve()
    pid = os.getpid()
    bat = verified_exe.with_suffix(".apply_update.bat")
    bat.write_text(
        "@echo off\n"
        f":wait\ntasklist /FI \"PID eq {pid}\" 2>NUL | find /I \"{pid}\" >NUL\n"
        "if not errorlevel 1 (\n"
        "  timeout /t 1 /nobreak >NUL\n"
        "  goto wait\n"
        ")\n"
        f"copy /Y \"{verified_exe}\" \"{current_exe}\" >NUL\n"
        f"start \"\" \"{current_exe}\"\n"
        f"del /F /Q \"{verified_exe}\" >NUL 2>&1\n"
        f"del /F /Q \"%~f0\" >NUL 2>&1\n",
        encoding="utf-8",
    )
    creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    subprocess.Popen(["cmd.exe", "/c", str(bat)], creationflags=creationflags)
