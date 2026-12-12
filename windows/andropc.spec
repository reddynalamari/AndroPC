# -*- mode: python ; coding: utf-8 -*-

from PyInstaller.utils.hooks import collect_all

ctk_datas, ctk_bins, ctk_hidden = collect_all("customtkinter")

a = Analysis(
    ["main.py"],
    pathex=["."],
    binaries=ctk_bins,
    datas=[("assets", "assets"), *ctk_datas],
    hiddenimports=[*ctk_hidden, "darkdetect", "PIL._tkinter_finder", "qrcode"],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["pytest", "numpy", "scipy", "pandas", "torch", "matplotlib"],
    noarchive=False,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name="AndroPC-win64",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon="assets/icon.ico",
    version="version_info.txt",
)
