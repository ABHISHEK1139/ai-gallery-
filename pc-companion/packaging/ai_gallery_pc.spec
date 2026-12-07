# -*- mode: python ; coding: utf-8 -*-
"""
PyInstaller spec for AI Gallery Family Home PC Companion.
Builds a single self-contained executable bundling app.py + dashboard.html + web server runtime.
"""

from PyInstaller.utils.hooks import collect_submodules
from pathlib import Path

project = Path(SPECPATH).parent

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
    [str(project / "app.py")],
    pathex=[str(project)],
    binaries=[],
    datas=[(str(project / "ui/dashboard.html"), "ui"),
        *[(str(project / "ai_gallery_pc" / name), "ai_gallery_pc") for name in
          ("__init__.py", "stage_worker.py", "store.py", "identity.py", "face_onnx.py", "qwen_runtime.py", "media_decode.py", "video_segments.py")]],
    hiddenimports=hidden_imports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["tkinter", "matplotlib", "torch", "sentence_transformers", "transformers", "paddleocr", "paddle", "insightface", "cv2", "scenedetect", "av"],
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
    upx=False,
    upx_exclude=[],
    runtime_tmpdir=None,
    console=True,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)
