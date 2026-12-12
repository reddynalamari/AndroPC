"""Entry point for AndroPC Windows application."""

from __future__ import annotations

import ctypes
import os

from andropc.app import AndroPCApp


def main() -> None:
    if os.name == "nt":
        try:
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("com.andropc.windows")
        except Exception:
            pass
    app = AndroPCApp()
    app.mainloop()


if __name__ == "__main__":
    main()
