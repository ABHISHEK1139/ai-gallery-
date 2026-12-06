# -*- mode: python ; coding: utf-8 -*-
"""
PyInstaller spec for AI Gallery Family Home PC Companion.
Builds a single self-contained executable bundling app.py + dashboard.html + web server runtime.
"""

from PyInstaller.utils.hooks import collect_submodules

hidden_imports = (
    collect_submodules("uvicorn")
    + collect_submodules("zeroconf")
    + [
        "fastapi",
        "starlette",
        "pydantic",
        "cryptography",
        "PIL",
        "numpy",
        "qrcode",
        "qrcode.image.svg",
    ]
)

a = Analysis(
    ["app.py"],
    pathex=[],
    binaries=[],
    datas=[("dashboard.html", ".")],
    hiddenimports=hidden_imports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["tkinter", "matplotlib", "scipy"],
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name="AI-Gallery-PC-Companion",
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)
