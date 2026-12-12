"""Persistent settings, trusted paired device store, and transfer history."""

from __future__ import annotations

import json
import os
import socket
import threading
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any


ACCENTS: list[tuple[str, str]] = [
    ("Indigo", "#6C63FF"),
    ("Emerald", "#00C896"),
    ("Sky", "#0EA5E9"),
    ("Amber", "#F59E0B"),
    ("Rose", "#F43F5E"),
]


def default_data_dir() -> Path:
    if os.name == "nt":
        base = Path(os.environ.get("LOCALAPPDATA") or (Path.home() / "AppData" / "Local"))
        return base / "AndroPC"
    return Path.home() / ".local" / "share" / "andropc"


def default_download_dir() -> Path:
    return Path.home() / "Downloads" / "AndroPC"


@dataclass
class TrustedDevice:
    device_id: str
    device_name: str
    platform: str
    cert_sha256: str
    shared_key_hex: str
    last_ip: str = ""
    last_port: int = 49502
    paired_at: int = field(default_factory=lambda: int(time.time()))
    auto_accept: bool = True


@dataclass
class HistoryEntry:
    entry_id: str
    direction: str  # "sent" | "received"
    kind: str  # "file" | "clipboard"
    peer_name: str
    title: str
    detail: str
    path: str = ""
    text: str = ""
    verified: bool = True
    timestamp: int = field(default_factory=lambda: int(time.time()))


@dataclass
class AppConfig:
    device_name: str = field(default_factory=socket.gethostname)
    download_dir: str = field(default_factory=lambda: str(default_download_dir()))
    theme_mode: int = 2  # 0 system, 1 dark, 2 AMOLED black, 3 light
    accent: int = 0
    ask_before_accept: bool = True
    auto_copy_clipboard: bool = False
    minimize_to_tray: bool = True
    update_auto: bool = True
    update_last_check: int = 0
    update_skip: str = ""
    max_transfer_mb: int = 0  # 0 = unlimited


class ConfigStore:
    """Thread-safe JSON persistence for settings, paired devices, and recent history."""

    def __init__(self, data_dir: Path | None = None, download_dir: Path | None = None) -> None:
        self.data_dir = data_dir or default_data_dir()
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.identity_dir = self.data_dir / "identity"
        self._config_path = self.data_dir / "config.json"
        self._devices_path = self.data_dir / "trusted_devices.json"
        self._history_path = self.data_dir / "history.json"
        self._default_download_dir = download_dir
        self._lock = threading.RLock()

        self.config: AppConfig = self._load_config()
        self.devices: dict[str, TrustedDevice] = self._load_devices()
        self.history: list[HistoryEntry] = self._load_history()

    def _atomic_write(self, path: Path, data: Any) -> None:
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, indent=2), encoding="utf-8")
        os.replace(tmp, path)

    def _load_config(self) -> AppConfig:
        if not self._config_path.exists():
            cfg = AppConfig()
            if self._default_download_dir is not None:
                cfg.download_dir = str(self._default_download_dir)
            try:
                Path(cfg.download_dir).mkdir(parents=True, exist_ok=True)
            except OSError:
                pass
            return cfg
        try:
            raw = json.loads(self._config_path.read_text(encoding="utf-8"))
            valid = {k: v for k, v in raw.items() if k in AppConfig.__dataclass_fields__}
            return AppConfig(**valid)
        except Exception:
            return AppConfig()

    def save_config(self) -> None:
        with self._lock:
            self._atomic_write(self._config_path, asdict(self.config))

    def _load_devices(self) -> dict[str, TrustedDevice]:
        if not self._devices_path.exists():
            return {}
        try:
            raw = json.loads(self._devices_path.read_text(encoding="utf-8"))
            out: dict[str, TrustedDevice] = {}
            for item in raw:
                dev = TrustedDevice(**{k: v for k, v in item.items() if k in TrustedDevice.__dataclass_fields__})
                out[dev.device_id] = dev
            return out
        except Exception:
            return {}

    def save_devices(self) -> None:
        with self._lock:
            self._atomic_write(self._devices_path, [asdict(d) for d in self.devices.values()])

    def upsert_device(self, dev: TrustedDevice) -> None:
        with self._lock:
            self.devices[dev.device_id] = dev
            self.save_devices()

    def remove_device(self, device_id: str) -> None:
        with self._lock:
            if device_id in self.devices:
                del self.devices[device_id]
                self.save_devices()

    def get_device(self, device_id: str) -> TrustedDevice | None:
        with self._lock:
            return self.devices.get(device_id)

    def _load_history(self) -> list[HistoryEntry]:
        if not self._history_path.exists():
            return []
        try:
            raw = json.loads(self._history_path.read_text(encoding="utf-8"))
            return [
                HistoryEntry(**{k: v for k, v in item.items() if k in HistoryEntry.__dataclass_fields__})
                for item in raw
            ][:100]
        except Exception:
            return []

    def add_history(self, entry: HistoryEntry) -> None:
        with self._lock:
            self.history.insert(0, entry)
            self.history = self.history[:100]
            self._atomic_write(self._history_path, [asdict(h) for h in self.history])

    def clear_history(self) -> None:
        with self._lock:
            self.history.clear()
            self._atomic_write(self._history_path, [])
