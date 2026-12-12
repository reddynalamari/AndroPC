"""AndroPC Windows Desktop GUI built with CustomTkinter."""

from __future__ import annotations

import asyncio
import datetime as dt
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox
from typing import Any

import customtkinter as ctk
import darkdetect
from PIL import Image

from .client import StagedFile, TransferClient, expand_paths_to_staged_files
from .config import ACCENTS, ConfigStore, TrustedDevice
from .crypto_identity import compute_safety_code, format_fingerprint, load_or_create_identity
from .discovery import DiscoveredPeer, DiscoveryService, get_local_ipv4_addresses
from .icons import ensure_app_assets, generate_app_icon_image, generate_qr_image
from .security import format_bytes
from .server import IncomingOffer, TransferProgress, TransferServer
from .updater import (
    WindowsReleaseInfo,
    apply_verified_update_and_restart,
    download_and_verify_release,
    fetch_windows_releases,
    is_newer_version,
)
from .version import APP_NAME, APP_VERSION
from .win_integration import FileDropHook, configure_windows_firewall, is_firewall_rule_configured, open_path_in_explorer


def _palette(theme_mode: int, accent_idx: int) -> dict[str, str]:
    is_dark = (
        darkdetect.isDark() if theme_mode == 0 else theme_mode in (1, 2)
    )
    amoled = theme_mode == 2 or (theme_mode == 0 and is_dark)
    accent = ACCENTS[accent_idx % len(ACCENTS)][1]
    if is_dark:
        return {
            "mode": "dark",
            "accent": accent,
            "bg": "#000000" if amoled else "#0E0E12",
            "surface": "#111114" if amoled else "#18181D",
            "surface2": "#1C1C22" if amoled else "#23232B",
            "border": "#2B2B34",
            "text": "#F5F5F7",
            "muted": "#8E8E93",
            "green": "#30D158",
            "orange": "#FF9F0A",
            "red": "#FF453A",
        }
    return {
        "mode": "light",
        "accent": accent,
        "bg": "#F4F4F8",
        "surface": "#FFFFFF",
        "surface2": "#EAEAF0",
        "border": "#D1D1DC",
        "text": "#111114",
        "muted": "#6B6B76",
        "green": "#189E41",
        "orange": "#D97706",
        "red": "#DC2626",
    }


def _resource_assets_dir() -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(sys._MEIPASS) / "assets"
    return Path(__file__).resolve().parent.parent / "assets"


class PinPromptDialog(ctk.CTkToplevel):
    """Modal dialog asking the user for the 6-digit PIN and showing the Safety Code."""

    def __init__(self, master, peer_name: str, safety_code: str, colors: dict[str, str]) -> None:
        super().__init__(master)
        self.title("Verify & Pair Device")
        self.geometry("420x290")
        self.resizable(False, False)
        self.configure(fg_color=colors["surface"])
        self.transient(master)
        self.grab_set()
        self.result: str | None = None

        ctk.CTkLabel(
            self,
            text=f"Pair with {peer_name}",
            font=ctk.CTkFont(size=18, weight="bold"),
            text_color=colors["text"],
        ).pack(padx=24, pady=(20, 6), anchor="w")

        ctk.CTkLabel(
            self,
            text="Confirm this Safety Code matches your phone, then enter the 6-digit PIN shown on your phone:",
            wraplength=372,
            justify="left",
            font=ctk.CTkFont(size=13),
            text_color=colors["muted"],
        ).pack(padx=24, pady=(0, 12), anchor="w")

        code_box = ctk.CTkFrame(self, fg_color=colors["surface2"], corner_radius=10)
        code_box.pack(fill="x", padx=24, pady=(0, 14))
        ctk.CTkLabel(
            code_box,
            text=f"Safety Code:  {safety_code}",
            font=ctk.CTkFont(family="Consolas", size=14, weight="bold"),
            text_color=colors["green"],
        ).pack(padx=14, pady=10)

        self.entry = ctk.CTkEntry(
            self,
            placeholder_text="6-digit PIN (e.g. 482910)",
            height=40,
            font=ctk.CTkFont(family="Consolas", size=16),
            justify="center",
        )
        self.entry.pack(fill="x", padx=24, pady=(0, 16))
        self.entry.focus_set()
        self.entry.bind("<Return>", lambda _e: self._submit())

        btns = ctk.CTkFrame(self, fg_color="transparent")
        btns.pack(fill="x", padx=24, pady=(0, 16))
        ctk.CTkButton(
            btns,
            text="Cancel",
            fg_color=colors["surface2"],
            text_color=colors["text"],
            hover_color=colors["border"],
            width=110,
            command=self._cancel,
        ).pack(side="left")
        ctk.CTkButton(
            btns,
            text="Verify & Pair",
            fg_color=colors["accent"],
            width=150,
            command=self._submit,
        ).pack(side="right")

        self.protocol("WM_DELETE_WINDOW", self._cancel)
        self.wait_window(self)

    def _submit(self) -> None:
        val = self.entry.get().strip()
        if len(val) == 6 and val.isdigit():
            self.result = val
            self.destroy()
        else:
            messagebox.showwarning("Invalid PIN", "Please enter the exact 6-digit numeric PIN.", parent=self)

    def _cancel(self) -> None:
        self.result = None
        self.destroy()


class ManualPairDialog(ctk.CTkToplevel):
    """Manual IP:Port entry for restricted networks where UDP broadcast is blocked."""

    def __init__(self, master, colors: dict[str, str]) -> None:
        super().__init__(master)
        self.title("Connect by IP Address")
        self.geometry("380x240")
        self.resizable(False, False)
        self.configure(fg_color=colors["surface"])
        self.transient(master)
        self.grab_set()
        self.result: tuple[str, int] | None = None

        ctk.CTkLabel(
            self,
            text="Add Android Device by IP",
            font=ctk.CTkFont(size=18, weight="bold"),
            text_color=colors["text"],
        ).pack(padx=24, pady=(20, 6), anchor="w")

        ctk.CTkLabel(
            self,
            text="Enter the IP address and port shown on AndroPC on your phone:",
            wraplength=330,
            justify="left",
            font=ctk.CTkFont(size=13),
            text_color=colors["muted"],
        ).pack(padx=24, pady=(0, 12), anchor="w")

        row = ctk.CTkFrame(self, fg_color="transparent")
        row.pack(fill="x", padx=24, pady=(0, 18))
        self.ip_entry = ctk.CTkEntry(row, placeholder_text="192.168.1.25", height=38)
        self.ip_entry.pack(side="left", fill="x", expand=True, padx=(0, 8))
        self.port_entry = ctk.CTkEntry(row, width=82, height=38)
        self.port_entry.insert(0, "49502")
        self.port_entry.pack(side="right")
        self.ip_entry.focus_set()

        btns = ctk.CTkFrame(self, fg_color="transparent")
        btns.pack(fill="x", padx=24)
        ctk.CTkButton(
            btns,
            text="Cancel",
            fg_color=colors["surface2"],
            text_color=colors["text"],
            width=100,
            command=self._cancel,
        ).pack(side="left")
        ctk.CTkButton(
            btns,
            text="Pair",
            fg_color=colors["accent"],
            width=120,
            command=self._submit,
        ).pack(side="right")

        self.protocol("WM_DELETE_WINDOW", self._cancel)
        self.wait_window(self)

    def _submit(self) -> None:
        ip = self.ip_entry.get().strip()
        port_s = self.port_entry.get().strip()
        if not ip or not port_s.isdigit() or not (1024 <= int(port_s) <= 65535):
            messagebox.showwarning("Invalid Input", "Enter a valid IPv4 address and port (1024-65535).", parent=self)
            return
        self.result = (ip, int(port_s))
        self.destroy()

    def _cancel(self) -> None:
        self.result = None
        self.destroy()


class AndroPCApp(ctk.CTk):
    """Main AndroPC Windows Desktop Window."""

    def __init__(self) -> None:
        super().__init__()
        self.store = ConfigStore()
        self.identity = load_or_create_identity(self.store.identity_dir)
        self.colors = _palette(self.store.config.theme_mode, self.store.config.accent)

        ctk.set_appearance_mode(self.colors["mode"])
        self.title(f"{APP_NAME}  v{APP_VERSION}")
        self.geometry("1040x700")
        self.minsize(900, 620)
        self.configure(fg_color=self.colors["bg"])

        assets_dir = _resource_assets_dir()
        ico_path, _ = ensure_app_assets(assets_dir)
        try:
            self.iconbitmap(str(ico_path))
        except Exception:
            pass
        self._logo_img = ctk.CTkImage(
            light_image=generate_app_icon_image(64, self.colors["accent"]),
            dark_image=generate_app_icon_image(64, self.colors["accent"]),
            size=(34, 34),
        )

        # Runtime state
        self.current_tab = "transfer"
        self.staged_files: list[StagedFile] = []
        self.nearby_peers: list[DiscoveredPeer] = []
        self.selected_device_id: str | None = next(iter(self.store.devices), None)
        self.active_cancel_event: threading.Event | None = None
        self.active_progress: TransferProgress | None = None
        self.pending_offers: list[IncomingOffer] = []
        self.available_release: WindowsReleaseInfo | None = None
        self.update_status_text = f"Installed: v{APP_VERSION}"
        self._qr_status_label: ctk.CTkLabel | None = None
        self._qr_ips_text: str = ""
        self.firewall_ok: bool = True  # updated async right after init

        # Services
        self.server = TransferServer(
            store=self.store,
            identity=self.identity,
            on_progress=lambda p: self.after(0, lambda prog=p: self._on_progress(prog)),
            on_incoming_offer=lambda off: self.after(0, lambda o=off: self._on_incoming_offer(o)),
            on_clipboard_received=lambda d, txt: self.after(0, lambda dev=d, t=txt: self._on_clipboard(dev, t)),
            on_paired=lambda d: self.after(0, lambda dev=d: self._on_paired(dev)),
            on_pairing_state=lambda o, p, s: self.after(0, self._refresh_devices_view_if_active),
        )
        self.listen_port = self.server.start()
        self.client = TransferClient(self.store, self.identity, lambda: self.listen_port)
        self.discovery = DiscoveryService(
            device_id=self.identity.device_id,
            get_device_name=lambda: self.store.config.device_name,
            cert_sha256=self.identity.cert_sha256,
            get_transfer_port=lambda: self.listen_port,
            is_pairing_open=self.server.is_pairing_open,
            on_peers_updated=lambda peers: self.after(0, lambda ps=peers: self._on_peers_updated(ps)),
        )
        self.discovery.start()

        # On first launch with no paired devices, open QR pairing immediately for instant 1-scan setup.
        if not self.store.devices:
            self.server.open_pairing()
            self.discovery.send_beacon_now()

        self._build_shell()
        self._select_tab("transfer")

        self.after(50, lambda: set_dark_titlebar(self, self.colors["mode"] == "dark"))
        self.after(100, lambda: setattr(self, "_drop_hook", FileDropHook(self, self._on_files_dropped)))
        self.after(200, self._refresh_firewall_status)
        self.after(1000, self._tick_pairing_timer)
        if self.store.config.update_auto:
            self.after(1500, lambda: self._check_updates(manual=False))

        self.protocol("WM_DELETE_WINDOW", self._on_close)

    # ------------------------------------------------------------------
    # Shell Layout
    # ------------------------------------------------------------------

    def _build_shell(self) -> None:
        for w in self.winfo_children():
            w.destroy()

        c = self.colors
        self.configure(fg_color=c["bg"])

        root = ctk.CTkFrame(self, fg_color=c["bg"], corner_radius=0)
        root.pack(fill="both", expand=True)
        root.grid_columnconfigure(1, weight=1)
        root.grid_rowconfigure(0, weight=1)

        # Sidebar
        self.sidebar = ctk.CTkFrame(root, width=224, fg_color=c["surface"], corner_radius=0)
        self.sidebar.grid(row=0, column=0, sticky="nsw")
        self.sidebar.grid_propagate(False)

        brand = ctk.CTkFrame(self.sidebar, fg_color="transparent")
        brand.pack(fill="x", padx=18, pady=(20, 16))
        ctk.CTkLabel(brand, image=self._logo_img, text="").pack(side="left", padx=(0, 10))
        title_col = ctk.CTkFrame(brand, fg_color="transparent")
        title_col.pack(side="left", fill="x")
        ctk.CTkLabel(
            title_col,
            text=APP_NAME,
            font=ctk.CTkFont(size=18, weight="bold"),
            text_color=c["text"],
        ).pack(anchor="w")
        ctk.CTkLabel(
            title_col,
            text=f"v{APP_VERSION} · TLS Encrypted",
            font=ctk.CTkFont(size=11),
            text_color=c["green"],
        ).pack(anchor="w")

        self.nav_buttons: dict[str, ctk.CTkButton] = {}
        nav_items = [
            ("transfer", "Send & Receive"),
            ("devices", "Devices & Pairing"),
            ("history", "Clipboard & History"),
            ("settings", "Settings & Security"),
        ]
        for key, label in nav_items:
            btn = ctk.CTkButton(
                self.sidebar,
                text=label,
                anchor="w",
                height=42,
                corner_radius=10,
                font=ctk.CTkFont(size=14, weight="bold"),
                command=lambda k=key: self._select_tab(k),
            )
            btn.pack(fill="x", padx=14, pady=4)
            self.nav_buttons[key] = btn

        # Bottom status pill in sidebar
        self.sidebar_status = ctk.CTkFrame(self.sidebar, fg_color=c["surface2"], corner_radius=12)
        self.sidebar_status.pack(side="bottom", fill="x", padx=14, pady=16)
        ips = get_local_ipv4_addresses()
        ip_label = ips[0] if ips else "No LAN IP"
        ctk.CTkLabel(
            self.sidebar_status,
            text="This PC Listening",
            font=ctk.CTkFont(size=12, weight="bold"),
            text_color=c["text"],
        ).pack(anchor="w", padx=12, pady=(10, 2))
        ctk.CTkLabel(
            self.sidebar_status,
            text=f"{ip_label}:{self.listen_port}",
            font=ctk.CTkFont(family="Consolas", size=12),
            text_color=c["accent"],
        ).pack(anchor="w", padx=12, pady=(0, 10))

        # Main content area
        self.content = ctk.CTkFrame(root, fg_color=c["bg"], corner_radius=0)
        self.content.grid(row=0, column=1, sticky="nsew", padx=24, pady=20)

    def _select_tab(self, tab: str) -> None:
        self.current_tab = tab
        c = self.colors
        for key, btn in self.nav_buttons.items():
            active = key == tab
            btn.configure(
                fg_color=c["accent"] if active else "transparent",
                text_color="#FFFFFF" if active else c["text"],
                hover_color=c["accent"] if active else c["surface2"],
            )
        for w in self.content.winfo_children():
            w.destroy()

        if tab == "transfer":
            self._render_transfer_tab()
        elif tab == "devices":
            self._render_devices_tab()
        elif tab == "history":
            self._render_history_tab()
        elif tab == "settings":
            self._render_settings_tab()

    # ------------------------------------------------------------------
    # Tab 1: Transfer (Send & Receive)
    # ------------------------------------------------------------------

    def _render_transfer_tab(self) -> None:
        c = self.colors
        scroll = ctk.CTkScrollableFrame(self.content, fg_color="transparent")
        scroll.pack(fill="both", expand=True)

        ctk.CTkLabel(
            scroll,
            text="Send & Receive Files",
            font=ctk.CTkFont(size=24, weight="bold"),
            text_color=c["text"],
        ).pack(anchor="w", pady=(0, 4))
        ctk.CTkLabel(
            scroll,
            text="End-to-end encrypted over local Wi-Fi with SHA-256 verification.",
            font=ctk.CTkFont(size=13),
            text_color=c["muted"],
        ).pack(anchor="w", pady=(0, 16))

        # Firewall warning banner if rule missing
        if not self.firewall_ok:
            self._render_firewall_banner(scroll)

        # Incoming approval banner if pending
        for offer in self.pending_offers:
            self._render_offer_banner(scroll, offer)

        # Target device card
        target_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        target_card.pack(fill="x", pady=(0, 14))
        t_row = ctk.CTkFrame(target_card, fg_color="transparent")
        t_row.pack(fill="x", padx=18, pady=14)

        left = ctk.CTkFrame(t_row, fg_color="transparent")
        left.pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(left, text="Target Android Device", font=ctk.CTkFont(size=12, weight="bold"), text_color=c["muted"]).pack(anchor="w")

        devices = list(self.store.devices.values())
        if devices:
            names = [f"{d.device_name}  ({d.last_ip or 'offline'})" for d in devices]
            cur = self.store.get_device(self.selected_device_id or "") or devices[0]
            self.selected_device_id = cur.device_id
            cur_label = f"{cur.device_name}  ({cur.last_ip or 'offline'})"

            def _on_pick(choice: str) -> None:
                for d in devices:
                    if f"{d.device_name}  ({d.last_ip or 'offline'})" == choice:
                        self.selected_device_id = d.device_id
                        self._select_tab("transfer")
                        break

            menu = ctk.CTkOptionMenu(
                left,
                values=names,
                command=_on_pick,
                fg_color=c["surface2"],
                button_color=c["accent"],
                text_color=c["text"],
                height=36,
                width=320,
            )
            menu.set(cur_label)
            menu.pack(anchor="w", pady=(6, 0))

            online = any(p.device_id == cur.device_id for p in self.nearby_peers)
            dot_color = c["green"] if online else c["orange"]
            dot_text = "Online on Wi-Fi" if online else f"Saved ({cur.last_ip}:{cur.last_port})"
            ctk.CTkLabel(
                left,
                text=f"● {dot_text}  ·  Safety {compute_safety_code(self.identity.cert_sha256, cur.cert_sha256)}",
                font=ctk.CTkFont(size=12),
                text_color=dot_color,
            ).pack(anchor="w", pady=(6, 0))
        else:
            ctk.CTkLabel(
                left,
                text="No paired phone yet — pair once on the Devices tab.",
                font=ctk.CTkFont(size=14, weight="bold"),
                text_color=c["orange"],
            ).pack(anchor="w", pady=(6, 0))

        ctk.CTkButton(
            t_row,
            text="Show Pair QR",
            fg_color=c["accent"],
            text_color="#FFFFFF",
            height=36,
            command=self._open_qr_pairing_and_switch,
        ).pack(side="right", padx=(12, 0))

        # Show QR pairing card directly on Home when no device is paired yet or pairing is active
        if not devices or self.server.is_pairing_open():
            self._render_qr_card(scroll)

        # Drag & Drop zone
        drop_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=2, border_color=c["accent"])
        drop_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(
            drop_card,
            text="Drop files or folders anywhere on this window",
            font=ctk.CTkFont(size=17, weight="bold"),
            text_color=c["text"],
        ).pack(pady=(24, 6))
        ctk.CTkLabel(
            drop_card,
            text="Or pick files/folders from Windows Explorer — sent directly over TLS with SHA-256 verification.",
            font=ctk.CTkFont(size=13),
            text_color=c["muted"],
        ).pack(pady=(0, 16))

        btn_row = ctk.CTkFrame(drop_card, fg_color="transparent")
        btn_row.pack(pady=(0, 22))
        ctk.CTkButton(btn_row, text="Choose Files", fg_color=c["accent"], height=38, width=140, command=self._pick_files).pack(side="left", padx=6)
        ctk.CTkButton(btn_row, text="Choose Folder", fg_color=c["surface2"], text_color=c["text"], hover_color=c["border"], height=38, width=140, command=self._pick_folder).pack(side="left", padx=6)
        ctk.CTkButton(btn_row, text="Send Clipboard", fg_color=c["surface2"], text_color=c["text"], hover_color=c["border"], height=38, width=150, command=self._send_clipboard_now).pack(side="left", padx=6)

        # Staged queue
        if self.staged_files:
            q_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
            q_card.pack(fill="x", pady=(0, 14))
            q_top = ctk.CTkFrame(q_card, fg_color="transparent")
            q_top.pack(fill="x", padx=18, pady=(14, 8))
            total_sz = sum(f.size for f in self.staged_files)
            ctk.CTkLabel(
                q_top,
                text=f"Ready to Send: {len(self.staged_files)} file(s) · {format_bytes(total_sz)}",
                font=ctk.CTkFont(size=15, weight="bold"),
                text_color=c["text"],
            ).pack(side="left")

            ctk.CTkButton(
                q_top,
                text="Send Encrypted",
                fg_color=c["green"],
                text_color="#000000",
                hover_color="#25B84B",
                height=36,
                width=150,
                font=ctk.CTkFont(weight="bold"),
                command=self._start_send,
            ).pack(side="right", padx=(8, 0))
            ctk.CTkButton(
                q_top,
                text="Clear",
                fg_color=c["surface2"],
                text_color=c["text"],
                hover_color=c["border"],
                height=36,
                width=80,
                command=self._clear_staged,
            ).pack(side="right")

            for sf in self.staged_files[:8]:
                ctk.CTkLabel(
                    q_card,
                    text=f"  •  {sf.rel_path}  ({format_bytes(sf.size)})",
                    font=ctk.CTkFont(size=12),
                    text_color=c["muted"],
                ).pack(anchor="w", padx=18, pady=2)
            if len(self.staged_files) > 8:
                ctk.CTkLabel(
                    q_card,
                    text=f"  … and {len(self.staged_files) - 8} more file(s)",
                    font=ctk.CTkFont(size=12),
                    text_color=c["muted"],
                ).pack(anchor="w", padx=18, pady=(2, 10))
            else:
                ctk.CTkFrame(q_card, height=8, fg_color="transparent").pack()

        # Active transfer progress card
        if self.active_progress:
            self._render_progress_card(scroll, self.active_progress)

    def _render_offer_banner(self, parent, offer: IncomingOffer) -> None:
        c = self.colors
        card = ctk.CTkFrame(parent, fg_color=c["surface"], corner_radius=16, border_width=2, border_color=c["orange"])
        card.pack(fill="x", pady=(0, 14))
        row = ctk.CTkFrame(card, fg_color="transparent")
        row.pack(fill="x", padx=18, pady=14)
        info = ctk.CTkFrame(row, fg_color="transparent")
        info.pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(
            info,
            text=f"Incoming transfer from {offer.peer.device_name}",
            font=ctk.CTkFont(size=15, weight="bold"),
            text_color=c["text"],
        ).pack(anchor="w")
        ctk.CTkLabel(
            info,
            text=f"{len(offer.files)} file(s) · {format_bytes(offer.total_bytes)} · Verified paired device",
            font=ctk.CTkFont(size=13),
            text_color=c["muted"],
        ).pack(anchor="w")

        def _reply(accept: bool) -> None:
            offer.respond(accept)
            if offer in self.pending_offers:
                self.pending_offers.remove(offer)
            self._select_tab(self.current_tab)

        ctk.CTkButton(row, text="Accept", fg_color=c["green"], text_color="#000000", width=95, command=lambda: _reply(True)).pack(side="right", padx=(8, 0))
        ctk.CTkButton(row, text="Decline", fg_color=c["red"], width=95, command=lambda: _reply(False)).pack(side="right")

    def _render_progress_card(self, parent, p: TransferProgress) -> None:
        c = self.colors
        card = ctk.CTkFrame(parent, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        card.pack(fill="x", pady=(0, 14))
        top = ctk.CTkFrame(card, fg_color="transparent")
        top.pack(fill="x", padx=18, pady=(14, 6))

        label_dir = "Sending to" if p.direction == "sending" else "Receiving from"
        ctk.CTkLabel(
            top,
            text=f"{label_dir} {p.peer_name}  ·  {p.status.replace('_', ' ').title()}",
            font=ctk.CTkFont(size=14, weight="bold"),
            text_color=c["green"] if p.status == "completed" else (c["red"] if p.status == "failed" else c["text"]),
        ).pack(side="left")

        if p.status in ("active", "pending_approval"):
            ctk.CTkButton(
                top,
                text="Cancel",
                fg_color=c["red"],
                width=80,
                height=28,
                command=lambda tid=p.transfer_id: self._cancel_transfer(tid),
            ).pack(side="right")

        ratio = (p.bytes_done / p.total_bytes) if p.total_bytes > 0 else (1.0 if p.status == "completed" else 0.0)
        bar = ctk.CTkProgressBar(card, progress_color=c["green"] if p.status == "completed" else c["accent"])
        bar.set(min(1.0, max(0.0, ratio)))
        bar.pack(fill="x", padx=18, pady=(4, 8))

        speed_txt = f"{format_bytes(int(p.speed_bps))}/s" if p.speed_bps > 0 else ""
        detail = p.error if p.error else f"{p.current_file}  ({p.file_index}/{p.file_count})  ·  {format_bytes(p.bytes_done)} / {format_bytes(p.total_bytes)}  {speed_txt}"
        ctk.CTkLabel(card, text=detail, font=ctk.CTkFont(size=12), text_color=c["muted"]).pack(anchor="w", padx=18, pady=(0, 14))

    # ------------------------------------------------------------------
    # Tab 2: Devices & Pairing
    # ------------------------------------------------------------------

    def _render_devices_tab(self) -> None:
        c = self.colors
        scroll = ctk.CTkScrollableFrame(self.content, fg_color="transparent")
        scroll.pack(fill="both", expand=True)

        ctk.CTkLabel(scroll, text="Devices & Pairing", font=ctk.CTkFont(size=24, weight="bold"), text_color=c["text"]).pack(anchor="w", pady=(0, 4))
        ctk.CTkLabel(scroll, text="Devices pair once using a 6-digit PIN and verify each other with cryptographic certificates.", font=ctk.CTkFont(size=13), text_color=c["muted"]).pack(anchor="w", pady=(0, 16))

        if not self.firewall_ok:
            self._render_firewall_banner(scroll)

        # This PC card + Pairing Mode
        pc_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        pc_card.pack(fill="x", pady=(0, 14))
        row = ctk.CTkFrame(pc_card, fg_color="transparent")
        row.pack(fill="x", padx=18, pady=16)

        info = ctk.CTkFrame(row, fg_color="transparent")
        info.pack(side="left", fill="x", expand=True)
        ips = ", ".join(get_local_ipv4_addresses()) or "Unavailable"
        ctk.CTkLabel(info, text=f"This PC: {self.store.config.device_name}", font=ctk.CTkFont(size=16, weight="bold"), text_color=c["text"]).pack(anchor="w")
        ctk.CTkLabel(info, text=f"IP: {ips}   ·   Port: {self.listen_port}", font=ctk.CTkFont(size=13), text_color=c["muted"]).pack(anchor="w", pady=(2, 2))
        ctk.CTkLabel(info, text=f"Identity: {format_fingerprint(self.identity.cert_sha256)}", font=ctk.CTkFont(family="Consolas", size=12), text_color=c["accent"]).pack(anchor="w")

        rem = self.server.pairing_remaining_seconds()
        if rem > 0 and self.server._pair_pin:
            self._render_qr_card(scroll, inside_devices=True)
        else:
            ctk.CTkButton(row, text="Show Pairing QR (5m)", fg_color=c["accent"], height=38, command=self._open_pairing).pack(side="right")

        # Nearby discovered devices
        near_hdr = ctk.CTkFrame(scroll, fg_color="transparent")
        near_hdr.pack(fill="x", pady=(6, 8))
        ctk.CTkLabel(near_hdr, text="Nearby Android Devices", font=ctk.CTkFont(size=16, weight="bold"), text_color=c["text"]).pack(side="left")
        ctk.CTkButton(near_hdr, text="Pair by IP", fg_color=c["surface2"], text_color=c["text"], height=32, width=100, command=self._manual_pair).pack(side="right", padx=(8, 0))
        ctk.CTkButton(near_hdr, text="Scan Now", fg_color=c["surface2"], text_color=c["text"], height=32, width=100, command=self._scan_now).pack(side="right")

        if not self.nearby_peers:
            empty = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14)
            empty.pack(fill="x", pady=(0, 14))
            ctk.CTkLabel(
                empty,
                text="Listening on Wi-Fi… Open AndroPC on your Android phone on the same Wi-Fi or Hotspot.",
                font=ctk.CTkFont(size=13),
                text_color=c["muted"],
            ).pack(padx=18, pady=18)
        else:
            for peer in self.nearby_peers:
                paired = self.store.get_device(peer.device_id) is not None
                card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14, border_width=1, border_color=c["border"])
                card.pack(fill="x", pady=(0, 8))
                prow = ctk.CTkFrame(card, fg_color="transparent")
                prow.pack(fill="x", padx=16, pady=12)
                pleft = ctk.CTkFrame(prow, fg_color="transparent")
                pleft.pack(side="left", fill="x", expand=True)
                ctk.CTkLabel(pleft, text=peer.device_name, font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w")
                ctk.CTkLabel(
                    pleft,
                    text=f"{peer.ip}:{peer.port}  ·  {'Pairing Open' if peer.pairing_open else 'Online'}  ·  {peer.cert_sha256[:12].upper()}",
                    font=ctk.CTkFont(size=12),
                    text_color=c["green"] if peer.pairing_open else c["muted"],
                ).pack(anchor="w")
                btn_lbl = "Re-pair" if paired else "Pair"
                ctk.CTkButton(
                    prow,
                    text=btn_lbl,
                    fg_color=c["surface2"] if paired else c["accent"],
                    text_color=c["text"] if paired else "#FFFFFF",
                    width=90,
                    command=lambda p=peer: self._pair_with_peer(p.ip, p.port, p.cert_sha256),
                ).pack(side="right")

        # Paired devices
        ctk.CTkLabel(scroll, text="Trusted Paired Devices", font=ctk.CTkFont(size=16, weight="bold"), text_color=c["text"]).pack(anchor="w", pady=(12, 8))
        if not self.store.devices:
            empty2 = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14)
            empty2.pack(fill="x")
            ctk.CTkLabel(empty2, text="No paired devices yet.", font=ctk.CTkFont(size=13), text_color=c["muted"]).pack(padx=18, pady=18)
        else:
            for dev in list(self.store.devices.values()):
                card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14, border_width=1, border_color=c["border"])
                card.pack(fill="x", pady=(0, 8))
                drow = ctk.CTkFrame(card, fg_color="transparent")
                drow.pack(fill="x", padx=16, pady=12)
                dleft = ctk.CTkFrame(drow, fg_color="transparent")
                dleft.pack(side="left", fill="x", expand=True)
                ctk.CTkLabel(dleft, text=dev.device_name, font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w")
                safety = compute_safety_code(self.identity.cert_sha256, dev.cert_sha256)
                ctk.CTkLabel(dleft, text=f"{dev.last_ip}:{dev.last_port}  ·  Safety: {safety}", font=ctk.CTkFont(size=12), text_color=c["muted"]).pack(anchor="w")

                auto_var = ctk.BooleanVar(value=dev.auto_accept)

                def _toggle_auto(d_id=dev.device_id, var=auto_var) -> None:
                    d = self.store.get_device(d_id)
                    if d:
                        d.auto_accept = bool(var.get())
                        self.store.upsert_device(d)

                ctk.CTkSwitch(drow, text="Auto-accept", variable=auto_var, command=_toggle_auto, progress_color=c["accent"]).pack(side="right", padx=(10, 0))
                ctk.CTkButton(
                    drow,
                    text="Unpair",
                    fg_color=c["surface2"],
                    text_color=c["red"],
                    hover_color=c["border"],
                    width=80,
                    command=lambda d_id=dev.device_id: self._unpair_device(d_id),
                ).pack(side="right", padx=(8, 0))

    # ------------------------------------------------------------------
    # Tab 3: Clipboard & History
    # ------------------------------------------------------------------

    def _render_history_tab(self) -> None:
        c = self.colors
        scroll = ctk.CTkScrollableFrame(self.content, fg_color="transparent")
        scroll.pack(fill="both", expand=True)

        ctk.CTkLabel(scroll, text="Clipboard & Transfer History", font=ctk.CTkFont(size=24, weight="bold"), text_color=c["text"]).pack(anchor="w", pady=(0, 12))

        clip_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        clip_card.pack(fill="x", pady=(0, 16))
        ctk.CTkLabel(clip_card, text="Send Text or Link to Phone", font=ctk.CTkFont(size=14, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 6))
        self.text_box = ctk.CTkTextbox(clip_card, height=84, fg_color=c["surface2"], text_color=c["text"], corner_radius=10)
        self.text_box.pack(fill="x", padx=18, pady=(0, 10))
        ctk.CTkButton(clip_card, text="Send Encrypted Text", fg_color=c["accent"], height=34, command=self._send_textbox).pack(anchor="e", padx=18, pady=(0, 14))

        hdr = ctk.CTkFrame(scroll, fg_color="transparent")
        hdr.pack(fill="x", pady=(4, 8))
        ctk.CTkLabel(hdr, text="Recent Activity", font=ctk.CTkFont(size=16, weight="bold"), text_color=c["text"]).pack(side="left")
        if self.store.history:
            ctk.CTkButton(hdr, text="Clear All", fg_color=c["surface2"], text_color=c["text"], height=30, width=90, command=self._clear_history).pack(side="right")

        if not self.store.history:
            empty = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14)
            empty.pack(fill="x")
            ctk.CTkLabel(empty, text="No transfers or snippets yet.", font=ctk.CTkFont(size=13), text_color=c["muted"]).pack(padx=18, pady=18)
        else:
            for item in self.store.history[:40]:
                card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=14, border_width=1, border_color=c["border"])
                card.pack(fill="x", pady=(0, 8))
                row = ctk.CTkFrame(card, fg_color="transparent")
                row.pack(fill="x", padx=16, pady=10)
                left = ctk.CTkFrame(row, fg_color="transparent")
                left.pack(side="left", fill="x", expand=True)
                ts = dt.datetime.fromtimestamp(item.timestamp).strftime("%Y-%m-%d %H:%M")
                arrow = "↗ Sent to" if item.direction == "sent" else "↙ Received from"
                ctk.CTkLabel(left, text=f"{item.title}  ({arrow} {item.peer_name})", font=ctk.CTkFont(size=14, weight="bold"), text_color=c["text"]).pack(anchor="w")
                ctk.CTkLabel(left, text=f"{item.detail}  ·  {ts}", font=ctk.CTkFont(size=12), text_color=c["muted"]).pack(anchor="w")
                if item.kind == "clipboard" and item.text:
                    ctk.CTkButton(row, text="Copy", fg_color=c["surface2"], text_color=c["text"], width=80, command=lambda t=item.text: self._copy_text(t)).pack(side="right")
                elif item.path:
                    ctk.CTkButton(row, text="Show", fg_color=c["surface2"], text_color=c["text"], width=80, command=lambda p=Path(item.path): open_path_in_explorer(p)).pack(side="right")

    # ------------------------------------------------------------------
    # Tab 4: Settings & Security
    # ------------------------------------------------------------------

    def _render_settings_tab(self) -> None:
        c = self.colors
        scroll = ctk.CTkScrollableFrame(self.content, fg_color="transparent")
        scroll.pack(fill="both", expand=True)

        ctk.CTkLabel(scroll, text="Settings & Security", font=ctk.CTkFont(size=24, weight="bold"), text_color=c["text"]).pack(anchor="w", pady=(0, 16))

        # Storage & Identity
        s_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        s_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(s_card, text="Storage & Device Name", font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 8))

        name_row = ctk.CTkFrame(s_card, fg_color="transparent")
        name_row.pack(fill="x", padx=18, pady=(0, 10))
        ctk.CTkLabel(name_row, text="PC Name:", width=110, anchor="w", text_color=c["muted"]).pack(side="left")
        name_entry = ctk.CTkEntry(name_row, height=34)
        name_entry.insert(0, self.store.config.device_name)
        name_entry.pack(side="left", fill="x", expand=True, padx=(0, 8))

        def _save_name() -> None:
            val = name_entry.get().strip()[:48]
            if val:
                self.store.config.device_name = val
                self.store.save_config()
                messagebox.showinfo("Saved", f"PC name updated to '{val}'.", parent=self)

        ctk.CTkButton(name_row, text="Save", width=80, fg_color=c["accent"], command=_save_name).pack(side="right")

        dl_row = ctk.CTkFrame(s_card, fg_color="transparent")
        dl_row.pack(fill="x", padx=18, pady=(0, 14))
        ctk.CTkLabel(dl_row, text="Save Folder:", width=110, anchor="w", text_color=c["muted"]).pack(side="left")
        ctk.CTkLabel(dl_row, text=self.store.config.download_dir, anchor="w", text_color=c["text"]).pack(side="left", fill="x", expand=True)
        ctk.CTkButton(dl_row, text="Open", width=70, fg_color=c["surface2"], text_color=c["text"], command=lambda: open_path_in_explorer(Path(self.store.config.download_dir))).pack(side="right", padx=(6, 0))
        ctk.CTkButton(dl_row, text="Change", width=80, fg_color=c["surface2"], text_color=c["text"], command=self._change_download_dir).pack(side="right")

        # Security controls
        sec_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        sec_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(sec_card, text="Security & Network", font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 8))

        ask_var = ctk.BooleanVar(value=self.store.config.ask_before_accept)
        clip_var = ctk.BooleanVar(value=self.store.config.auto_copy_clipboard)

        def _save_toggles() -> None:
            self.store.config.ask_before_accept = bool(ask_var.get())
            self.store.config.auto_copy_clipboard = bool(clip_var.get())
            self.store.save_config()

        ctk.CTkSwitch(sec_card, text="Require confirmation before saving incoming files", variable=ask_var, command=_save_toggles, progress_color=c["accent"]).pack(anchor="w", padx=18, pady=6)
        ctk.CTkSwitch(sec_card, text="Automatically copy incoming clipboard text", variable=clip_var, command=_save_toggles, progress_color=c["accent"]).pack(anchor="w", padx=18, pady=6)

        sec_btns = ctk.CTkFrame(sec_card, fg_color="transparent")
        sec_btns.pack(fill="x", padx=18, pady=(10, 14))
        ctk.CTkButton(sec_btns, text="Allow in Windows Firewall", fg_color=c["surface2"], text_color=c["text"], command=self._allow_firewall).pack(side="left", padx=(0, 8))
        ctk.CTkButton(sec_btns, text="Rotate Identity Keys", fg_color=c["surface2"], text_color=c["red"], command=self._rotate_keys).pack(side="left")

        # Appearance
        app_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        app_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(app_card, text="Appearance", font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 8))

        theme_names = ["System", "Dark", "AMOLED Black", "Light"]
        t_seg = ctk.CTkSegmentedButton(
            app_card,
            values=theme_names,
            command=lambda val: self._set_theme(theme_names.index(val)),
            selected_color=c["accent"],
        )
        t_seg.set(theme_names[self.store.config.theme_mode])
        t_seg.pack(anchor="w", padx=18, pady=(0, 10))

        acc_row = ctk.CTkFrame(app_card, fg_color="transparent")
        acc_row.pack(fill="x", padx=18, pady=(0, 14))
        ctk.CTkLabel(acc_row, text="Accent:", text_color=c["muted"]).pack(side="left", padx=(0, 10))
        for idx, (aname, ahex) in enumerate(ACCENTS):
            ctk.CTkButton(
                acc_row,
                text=aname,
                width=74,
                height=30,
                fg_color=ahex,
                border_width=2 if idx == self.store.config.accent else 0,
                border_color=c["text"],
                command=lambda i=idx: self._set_accent(i),
            ).pack(side="left", padx=4)

        # Updates
        upd_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        upd_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(upd_card, text="Updates (GitHub Releases + SHA-256)", font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 6))
        ctk.CTkLabel(upd_card, text=self.update_status_text, font=ctk.CTkFont(size=13), text_color=c["muted"]).pack(anchor="w", padx=18, pady=(0, 10))
        ubtns = ctk.CTkFrame(upd_card, fg_color="transparent")
        ubtns.pack(fill="x", padx=18, pady=(0, 14))
        ctk.CTkButton(ubtns, text="Check Now", fg_color=c["surface2"], text_color=c["text"], command=lambda: self._check_updates(manual=True)).pack(side="left", padx=(0, 8))
        if self.available_release:
            ctk.CTkButton(ubtns, text=f"Install {self.available_release.tag}", fg_color=c["accent"], command=self._install_update).pack(side="left")

        # Developer Options (Diagnostics & Live Log)
        dev_card = ctk.CTkFrame(scroll, fg_color=c["surface"], corner_radius=16, border_width=1, border_color=c["border"])
        dev_card.pack(fill="x", pady=(0, 14))
        ctk.CTkLabel(dev_card, text="Developer Options", font=ctk.CTkFont(size=15, weight="bold"), text_color=c["text"]).pack(anchor="w", padx=18, pady=(14, 6))
        diag_text = self._build_diagnostics_report()
        dev_btns = ctk.CTkFrame(dev_card, fg_color="transparent")
        dev_btns.pack(fill="x", padx=18, pady=(0, 8))
        ctk.CTkButton(dev_btns, text="Copy All", width=95, fg_color=c["accent"], command=lambda: self._copy_text(diag_text)).pack(side="left", padx=(0, 8))
        ctk.CTkButton(dev_btns, text="Clear Log", width=95, fg_color=c["surface2"], text_color=c["text"], command=self._clear_dev_log).pack(side="left", padx=(0, 8))
        ctk.CTkButton(dev_btns, text="Test Local TLS", width=120, fg_color=c["surface2"], text_color=c["text"], command=self._test_local_tls).pack(side="left", padx=(0, 8))
        ctk.CTkButton(dev_btns, text="Restart Server", width=120, fg_color=c["surface2"], text_color=c["text"], command=self._restart_server).pack(side="left")

        log_box = ctk.CTkTextbox(dev_card, height=190, fg_color=c["surface2"], text_color=c["text"], font=ctk.CTkFont(family="Consolas", size=11), corner_radius=10)
        log_box.pack(fill="x", padx=18, pady=(0, 14))
        log_box.insert("1.0", diag_text)
        log_box.configure(state="disabled")

    # ------------------------------------------------------------------
    # Actions & Event Handlers
    # ------------------------------------------------------------------

    def _on_files_dropped(self, paths: list[Path]) -> None:
        self.staged_files.extend(expand_paths_to_staged_files(paths))
        if self.current_tab != "transfer":
            self._select_tab("transfer")
        else:
            self._select_tab("transfer")

    def _pick_files(self) -> None:
        chosen = filedialog.askopenfilenames(title="Select files to send")
        if chosen:
            self.staged_files.extend(expand_paths_to_staged_files([Path(p) for p in chosen]))
            self._select_tab("transfer")

    def _pick_folder(self) -> None:
        folder = filedialog.askdirectory(title="Select folder to send")
        if folder:
            self.staged_files.extend(expand_paths_to_staged_files([Path(folder)]))
            self._select_tab("transfer")

    def _clear_staged(self) -> None:
        self.staged_files.clear()
        self._select_tab("transfer")

    def _get_selected_device(self) -> TrustedDevice | None:
        if self.selected_device_id:
            d = self.store.get_device(self.selected_device_id)
            if d:
                return d
        return next(iter(self.store.devices.values()), None)

    def _start_send(self) -> None:
        dev = self._get_selected_device()
        if not dev:
            messagebox.showinfo("No Device", "Pair an Android device first on the Devices tab.", parent=self)
            return
        if not self.staged_files:
            return
        # Update IP from live discovery if available
        for p in self.nearby_peers:
            if p.device_id == dev.device_id:
                dev.last_ip = p.ip
                dev.last_port = p.port
                break
        if not dev.last_ip:
            messagebox.showerror("Offline", f"{dev.device_name} has no known IP address yet.", parent=self)
            return

        files = list(self.staged_files)
        self.staged_files.clear()
        cancel_ev = threading.Event()
        self.active_cancel_event = cancel_ev

        def _worker() -> None:
            loop = asyncio.new_event_loop()
            try:
                loop.run_until_complete(
                    self.client.send_files_async(
                        dev,
                        files,
                        lambda p: self.after(0, lambda prog=p: self._on_progress(prog)),
                        cancel_ev,
                    )
                )
            except Exception as exc:
                self.after(0, lambda m=str(exc): messagebox.showerror("Transfer Failed", m, parent=self))
            finally:
                loop.close()

        threading.Thread(target=_worker, daemon=True).start()
        self._select_tab("transfer")

    def _send_clipboard_now(self) -> None:
        try:
            txt = self.clipboard_get()
        except tk.TclError:
            txt = ""
        if not txt.strip():
            messagebox.showinfo("Clipboard Empty", "Copy text to your Windows clipboard first, or use the Clipboard tab.", parent=self)
            return
        self._send_text_payload(txt)

    def _send_textbox(self) -> None:
        txt = self.text_box.get("1.0", "end-1c")
        if not txt.strip():
            return
        self._send_text_payload(txt)

    def _send_text_payload(self, txt: str) -> None:
        dev = self._get_selected_device()
        if not dev:
            messagebox.showinfo("No Device", "Pair an Android device first.", parent=self)
            return
        for p in self.nearby_peers:
            if p.device_id == dev.device_id:
                dev.last_ip = p.ip
                dev.last_port = p.port
                break

        def _worker() -> None:
            loop = asyncio.new_event_loop()
            try:
                loop.run_until_complete(self.client.send_clipboard_async(dev, txt))
                self.after(0, lambda: self._select_tab(self.current_tab))
            except Exception as exc:
                self.after(0, lambda m=str(exc): messagebox.showerror("Send Text Failed", m, parent=self))
            finally:
                loop.close()

        threading.Thread(target=_worker, daemon=True).start()

    def _cancel_transfer(self, transfer_id: str) -> None:
        if self.active_cancel_event:
            self.active_cancel_event.set()
        self.server.cancel_transfer(transfer_id)

    def _on_progress(self, progress: TransferProgress) -> None:
        self.active_progress = progress
        if self.current_tab == "transfer":
            self._select_tab("transfer")

    def _on_incoming_offer(self, offer: IncomingOffer) -> None:
        self.pending_offers.append(offer)
        self.deiconify()
        self.lift()
        self._select_tab("transfer")

    def _on_clipboard(self, dev: TrustedDevice, text: str) -> None:
        if self.store.config.auto_copy_clipboard:
            self.clipboard_clear()
            self.clipboard_append(text)
        if self.current_tab == "history":
            self._select_tab("history")

    def _on_paired(self, dev: TrustedDevice) -> None:
        self.selected_device_id = dev.device_id
        self._refresh_devices_view_if_active()
        messagebox.showinfo("Device Paired", f"Securely paired with {dev.device_name}!", parent=self)

    def _on_peers_updated(self, peers: list[DiscoveredPeer]) -> None:
        self.nearby_peers = peers
        for p in peers:
            d = self.store.get_device(p.device_id)
            if d and (d.last_ip != p.ip or d.last_port != p.port):
                d.last_ip = p.ip
                d.last_port = p.port
                self.store.upsert_device(d)
        if self.current_tab in ("devices", "transfer"):
            self._select_tab(self.current_tab)

    def _render_qr_card(self, parent, inside_devices: bool = False) -> None:
        c = self.colors
        ips = get_local_ipv4_addresses()
        qr_payload = self.server.build_pairing_qr_payload(ips)
        if not qr_payload:
            return
        rem = self.server.pairing_remaining_seconds()

        qr_card = ctk.CTkFrame(parent, fg_color=c["surface"], corner_radius=16, border_width=2, border_color=c["accent"])
        qr_card.pack(fill="x", pady=(0, 14))
        row = ctk.CTkFrame(qr_card, fg_color="transparent")
        row.pack(fill="x", padx=18, pady=16)

        qr_pil = generate_qr_image(qr_payload, size=184)
        qr_ctk = ctk.CTkImage(light_image=qr_pil, dark_image=qr_pil, size=(184, 184))
        qr_lbl = ctk.CTkLabel(row, image=qr_ctk, text="")
        qr_lbl.image = qr_ctk
        qr_lbl.pack(side="left", padx=(0, 20))

        info = ctk.CTkFrame(row, fg_color="transparent")
        info.pack(side="left", fill="both", expand=True)
        ctk.CTkLabel(
            info,
            text="Scan QR with AndroPC on Android",
            font=ctk.CTkFont(size=17, weight="bold"),
            text_color=c["text"],
        ).pack(anchor="w")
        ctk.CTkLabel(
            info,
            text="Open AndroPC on your phone and tap 'Scan PC QR'. It verifies this PC's certificate fingerprint and connects automatically.",
            wraplength=420,
            justify="left",
            font=ctk.CTkFont(size=13),
            text_color=c["muted"],
        ).pack(anchor="w", pady=(4, 10))
        self._qr_ips_text = ips[0] if ips else "No LAN IP"
        self._qr_status_label = ctk.CTkLabel(
            info,
            text=f"PIN: {self.server._pair_pin}   ·   {self._qr_ips_text}:{self.listen_port}   ·   Expires in {rem}s",
            font=ctk.CTkFont(family="Consolas", size=13, weight="bold"),
            text_color=c["green"],
        )
        self._qr_status_label.pack(anchor="w", pady=(0, 10))

        btns = ctk.CTkFrame(info, fg_color="transparent")
        btns.pack(anchor="w")
        ctk.CTkButton(btns, text="Refresh QR", fg_color=c["surface2"], text_color=c["text"], width=110, command=self._open_pairing).pack(side="left", padx=(0, 8))
        ctk.CTkButton(btns, text="Close QR", fg_color=c["border"], text_color=c["text"], width=100, command=self._close_pairing).pack(side="left")

    def _open_qr_pairing_and_switch(self) -> None:
        self.server.open_pairing()
        self.discovery.send_beacon_now()
        self._select_tab("devices")

    def _open_pairing(self) -> None:
        self.server.open_pairing()
        self.discovery.send_beacon_now()
        self._select_tab(self.current_tab)

    def _close_pairing(self) -> None:
        self.server.close_pairing()
        self.discovery.send_beacon_now()
        self._select_tab(self.current_tab)

    def _scan_now(self) -> None:
        self.discovery.send_beacon_now()
        self._refresh_devices_view_if_active()

    def _tick_pairing_timer(self) -> None:
        rem = self.server.pairing_remaining_seconds()
        if rem > 0 and self.server._pair_pin and self._qr_status_label is not None:
            try:
                if self._qr_status_label.winfo_exists():
                    self._qr_status_label.configure(
                        text=f"PIN: {self.server._pair_pin}   ·   {self._qr_ips_text}:{self.listen_port}   ·   Expires in {rem}s"
                    )
            except Exception:
                pass
        self.after(1000, self._tick_pairing_timer)

    def _refresh_devices_view_if_active(self) -> None:
        if self.current_tab == "devices":
            self._select_tab("devices")

    def _manual_pair(self) -> None:
        dlg = ManualPairDialog(self, self.colors)
        if dlg.result:
            ip, port = dlg.result
            self._pair_with_peer(ip, port, None)

    def _pair_with_peer(self, ip: str, port: int, cert_sha: str | None) -> None:
        def _worker() -> None:
            loop = asyncio.new_event_loop()

            async def _ask_pin(peer_name: str, safety_code: str) -> str | None:
                fut: asyncio.Future[str | None] = loop.create_future()

                def _show() -> None:
                    dlg = PinPromptDialog(self, peer_name, safety_code, self.colors)
                    loop.call_soon_threadsafe(lambda: fut.set_result(dlg.result))

                self.after(0, _show)
                return await fut

            try:
                dev = loop.run_until_complete(self.client.pair_async(ip, port, cert_sha, _ask_pin))
                self.after(0, lambda d=dev: self._on_paired(d))
            except Exception as exc:
                if "cancelled" not in str(exc).lower():
                    self.after(0, lambda m=str(exc): messagebox.showerror("Pairing Failed", m, parent=self))
            finally:
                loop.close()

        threading.Thread(target=_worker, daemon=True).start()

    def _unpair_device(self, device_id: str) -> None:
        dev = self.store.get_device(device_id)
        if not dev:
            return
        if messagebox.askyesno("Unpair Device", f"Revoke trust and keys for {dev.device_name}?", parent=self):
            self.store.remove_device(device_id)
            if self.selected_device_id == device_id:
                self.selected_device_id = next(iter(self.store.devices), None)
            self._select_tab("devices")

    def _copy_text(self, text: str) -> None:
        self.clipboard_clear()
        self.clipboard_append(text)

    def _clear_history(self) -> None:
        self.store.clear_history()
        self._select_tab("history")

    def _change_download_dir(self) -> None:
        chosen = filedialog.askdirectory(initialdir=self.store.config.download_dir)
        if chosen:
            self.store.config.download_dir = chosen
            self.store.save_config()
            self._select_tab("settings")

    def _render_firewall_banner(self, parent) -> None:
        c = self.colors
        banner = ctk.CTkFrame(parent, fg_color=c["surface"], corner_radius=14, border_width=2, border_color=c["orange"])
        banner.pack(fill="x", pady=(0, 14))
        row = ctk.CTkFrame(banner, fg_color="transparent")
        row.pack(fill="x", padx=16, pady=12)
        info = ctk.CTkFrame(row, fg_color="transparent")
        info.pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(
            info,
            text="Windows Firewall rule not configured",
            font=ctk.CTkFont(size=14, weight="bold"),
            text_color=c["orange"],
        ).pack(anchor="w")
        ctk.CTkLabel(
            info,
            text="If your phone says 'connection fail', allow AndroPC ports (TCP 49502-49510, UDP 49501) in Windows Firewall.",
            font=ctk.CTkFont(size=12),
            text_color=c["muted"],
        ).pack(anchor="w")
        ctk.CTkButton(
            row,
            text="Fix Firewall",
            fg_color=c["orange"],
            text_color="#000000",
            font=ctk.CTkFont(weight="bold"),
            width=120,
            command=self._allow_firewall,
        ).pack(side="right", padx=(12, 0))

    def _refresh_firewall_status(self) -> None:
        def _check() -> None:
            ok = is_firewall_rule_configured()
            self.server.log(f"Firewall rule check: {'OK' if ok else 'NOT FOUND'}")
            self.after(0, lambda v=ok: self._set_firewall_state(v))

        threading.Thread(target=_check, daemon=True).start()

    def _set_firewall_state(self, ok: bool) -> None:
        changed = self.firewall_ok != ok
        self.firewall_ok = ok
        if changed and self.current_tab in ("transfer", "devices", "settings"):
            self._select_tab(self.current_tab)

    def _build_diagnostics_report(self) -> str:
        import platform as _plat

        ips = ", ".join(get_local_ipv4_addresses()) or "none"
        lines = [
            f"App: AndroPC Windows v{APP_VERSION}",
            f"OS: {_plat.system()} {_plat.release()} ({_plat.version()})",
            f"Local IPs: {ips}",
            f"Listening Port: {self.listen_port}",
            f"Firewall Rule: {'Configured' if self.firewall_ok else 'Missing'}",
            f"Pairing Open: {self.server.is_pairing_open()} ({self.server.pairing_remaining_seconds()}s)",
            f"Identity: {self.identity.cert_sha256[:16]}...",
            f"Nearby Peers: {len(self.nearby_peers)} | Paired: {len(self.store.devices)}",
            "--- Log ---",
        ]
        logs = self.server.get_logs()
        lines.extend(logs if logs else ["(empty)"])
        return "\n".join(lines)

    def _clear_dev_log(self) -> None:
        self.server.clear_logs()
        if self.current_tab == "settings":
            self._select_tab("settings")

    def _test_local_tls(self) -> None:
        def _run() -> None:
            import ssl
            import socket as _sock
            try:
                ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
                with _sock.create_connection(("127.0.0.1", self.listen_port), timeout=3) as raw:
                    with ctx.wrap_socket(raw) as tls:
                        self.server.log(f"Loopback TLS self-test OK: {tls.version()} {tls.cipher()[0]}")
                self.after(0, lambda: messagebox.showinfo("Self-Test Passed", f"TLS server responded on 127.0.0.1:{self.listen_port}.", parent=self))
            except Exception as exc:
                self.server.log(f"Loopback TLS self-test FAILED: {exc}")
                self.after(0, lambda m=str(exc): messagebox.showerror("Self-Test Failed", m, parent=self))
            self.after(0, lambda: self.current_tab == "settings" and self._select_tab("settings"))

        threading.Thread(target=_run, daemon=True).start()

    def _restart_server(self) -> None:
        self.server.stop()
        self.listen_port = self.server.start()
        self.discovery.send_beacon_now()
        if self.current_tab == "settings":
            self._select_tab("settings")

    def _allow_firewall(self) -> None:
        ok, msg = configure_windows_firewall(self.listen_port, 49501)
        self.server.log(f"Firewall configure: {msg}")
        self.after(1500, self._refresh_firewall_status)
        messagebox.showinfo("Windows Firewall", msg, parent=self)

    def _rotate_keys(self) -> None:
        if messagebox.askyesno(
            "Rotate Identity Keys",
            "Generating a new certificate will require re-pairing your Android devices. Continue?",
            parent=self,
        ):
            self.identity = load_or_create_identity(self.store.identity_dir, rotate=True)
            self.store.devices.clear()
            self.store.save_devices()
            messagebox.showinfo("Rotated", "New cryptographic identity generated. Restart AndroPC to reload server TLS.", parent=self)

    def _set_theme(self, mode: int) -> None:
        self.store.config.theme_mode = mode
        self.store.save_config()
        self.colors = _palette(mode, self.store.config.accent)
        ctk.set_appearance_mode(self.colors["mode"])
        self._build_shell()
        self._select_tab("settings")
        set_dark_titlebar(self, self.colors["mode"] == "dark")

    def _set_accent(self, idx: int) -> None:
        self.store.config.accent = idx
        self.store.save_config()
        self.colors = _palette(self.store.config.theme_mode, idx)
        self._logo_img = ctk.CTkImage(
            light_image=generate_app_icon_image(64, self.colors["accent"]),
            dark_image=generate_app_icon_image(64, self.colors["accent"]),
            size=(34, 34),
        )
        self._build_shell()
        self._select_tab("settings")

    def _check_updates(self, manual: bool) -> None:
        self.update_status_text = "Checking GitHub Releases…"
        if self.current_tab == "settings":
            self._select_tab("settings")

        def _worker() -> None:
            try:
                rels = fetch_windows_releases()
                latest = rels[0] if rels else None
                if latest and is_newer_version(latest.tag, APP_VERSION):
                    self.available_release = latest
                    self.update_status_text = f"Update available: {latest.tag} ({latest.published_at})"
                else:
                    self.available_release = None
                    self.update_status_text = f"You're up to date (v{APP_VERSION})"
            except Exception as exc:
                if manual:
                    self.update_status_text = f"Update check failed: {exc}"
                else:
                    self.update_status_text = f"Installed: v{APP_VERSION}"
            self.after(0, lambda: self.current_tab == "settings" and self._select_tab("settings"))

        threading.Thread(target=_worker, daemon=True).start()

    def _install_update(self) -> None:
        rel = self.available_release
        if not rel:
            return
        self.update_status_text = f"Downloading and verifying {rel.tag}…"
        self._select_tab("settings")

        def _worker() -> None:
            try:
                exe = download_and_verify_release(rel)
                apply_verified_update_and_restart(exe)
                self.after(0, self._on_close)
            except Exception as exc:
                self.after(0, lambda m=str(exc): messagebox.showerror("Update Failed", m, parent=self))

        threading.Thread(target=_worker, daemon=True).start()

    def _on_close(self) -> None:
        self.discovery.stop()
        self.server.stop()
        self.destroy()
