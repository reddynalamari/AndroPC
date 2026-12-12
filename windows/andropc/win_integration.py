"""Windows native integrations: DWM dark titlebar, Explorer Drag&Drop (WM_DROPFILES), and Firewall rule."""

from __future__ import annotations

import ctypes
import os
import subprocess
import sys
from ctypes import wintypes
from pathlib import Path
from typing import Callable


def set_dark_titlebar(tk_window, dark: bool = True) -> None:
    """Enable Windows 10/11 dark window titlebar via DwmSetWindowAttribute."""
    if os.name != "nt":
        return
    try:
        tk_window.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(tk_window.winfo_id()) or tk_window.winfo_id()
        value = ctypes.c_int(1 if dark else 0)
        # DWMWA_USE_IMMUTABLE_DARK_MODE = 20 (Win11 / Win10 20H1+), fallback 19
        for attr in (20, 19):
            ctypes.windll.dwmapi.DwmSetWindowAttribute(
                hwnd, attr, ctypes.byref(value), ctypes.sizeof(value)
            )
    except Exception:
        pass


class FileDropHook:
    """Registers a tkinter/CTk window as a native Windows Explorer file/folder drop target."""

    GWL_WNDPROC = -4
    WM_DROPFILES = 0x0233

    def __init__(self, tk_window, on_drop: Callable[[list[Path]], None]) -> None:
        self._hwnd = None
        self._orig_wndproc = None
        self._new_wndproc = None
        self._on_drop = on_drop

        if os.name != "nt":
            return
        try:
            tk_window.update_idletasks()
            hwnd = ctypes.windll.user32.GetParent(tk_window.winfo_id()) or tk_window.winfo_id()
            self._hwnd = hwnd
            shell32 = ctypes.windll.shell32
            user32 = ctypes.windll.user32

            LRESULT = ctypes.c_ssize_t
            WNDPROC = ctypes.WINFUNCTYPE(LRESULT, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)

            if ctypes.sizeof(ctypes.c_void_p) == 8:
                set_win_long = user32.SetWindowLongPtrW
                call_win_proc = user32.CallWindowProcW
                set_win_long.restype = ctypes.c_void_p
                set_win_long.argtypes = [wintypes.HWND, ctypes.c_int, WNDPROC]
                call_win_proc.restype = LRESULT
                call_win_proc.argtypes = [ctypes.c_void_p, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
            else:
                set_win_long = user32.SetWindowLongW
                call_win_proc = user32.CallWindowProcW

            shell32.DragQueryFileW.argtypes = [wintypes.HANDLE, wintypes.UINT, wintypes.LPWSTR, wintypes.UINT]
            shell32.DragQueryFileW.restype = wintypes.UINT
            shell32.DragFinish.argtypes = [wintypes.HANDLE]

            def _wndproc(h, msg, wparam, lparam):
                if msg == self.WM_DROPFILES:
                    hdrop = wintypes.HANDLE(wparam)
                    count = shell32.DragQueryFileW(hdrop, 0xFFFFFFFF, None, 0)
                    paths: list[Path] = []
                    for i in range(count):
                        length = shell32.DragQueryFileW(hdrop, i, None, 0)
                        buf = ctypes.create_unicode_buffer(length + 1)
                        shell32.DragQueryFileW(hdrop, i, buf, length + 1)
                        paths.append(Path(buf.value))
                    shell32.DragFinish(hdrop)
                    if paths:
                        tk_window.after(0, lambda p=paths: self._on_drop(p))
                    return 0
                return call_win_proc(self._orig_wndproc, h, msg, wparam, lparam)

            self._new_wndproc = WNDPROC(_wndproc)
            self._orig_wndproc = set_win_long(hwnd, self.GWL_WNDPROC, self._new_wndproc)
            shell32.DragAcceptFiles(hwnd, True)
        except Exception:
            self._hwnd = None


def configure_windows_firewall(port_tcp: int, port_udp: int) -> tuple[bool, str]:
    """Add Private-network inbound rules for AndroPC via elevated UAC prompt if needed."""
    if os.name != "nt":
        return False, "Only applicable on Windows"

    exe_path = str(Path(sys.executable).resolve())
    cmds = (
        f'netsh advfirewall firewall delete rule name="AndroPC TCP" >NUL 2>&1 & '
        f'netsh advfirewall firewall delete rule name="AndroPC UDP" >NUL 2>&1 & '
        f'netsh advfirewall firewall add rule name="AndroPC TCP" dir=in action=allow '
        f'protocol=TCP localport={port_tcp} profile=private program="{exe_path}" & '
        f'netsh advfirewall firewall add rule name="AndroPC UDP" dir=in action=allow '
        f'protocol=UDP localport={port_udp} profile=private'
    )
    try:
        rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", "cmd.exe", f"/c {cmds}", None, 0)
        if int(rc) > 32:
            return True, "Firewall rules requested (Private network)."
        return False, "Elevation was cancelled."
    except Exception as exc:
        return False, str(exc)


def open_path_in_explorer(path: Path) -> None:
    if os.name != "nt":
        return
    try:
        if path.is_file():
            subprocess.Popen(["explorer", "/select,", str(path)])
        else:
            subprocess.Popen(["explorer", str(path)])
    except Exception:
        pass
