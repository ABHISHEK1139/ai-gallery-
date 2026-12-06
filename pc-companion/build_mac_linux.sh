#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

echo "============================================================"
echo "  Building AI Gallery PC Companion (macOS / Linux)"
echo "============================================================"

if [ ! -x ".build-venv/bin/python" ]; then
  echo "[1/3] Creating local build virtual environment..."
  python3 -m venv .build-venv
fi

echo "[2/3] Installing server and PyInstaller dependencies..."
.build-venv/bin/python -m pip install --upgrade pip -q
.build-venv/bin/python -m pip install -r requirements.txt

echo "[3/3] Packaging standalone AI-Gallery-PC-Companion binary..."
.build-venv/bin/pyinstaller --noconfirm --clean ai_gallery_pc.spec

echo ""
echo "Build complete! Standalone binary is located at:"
echo "  $(pwd)/dist/AI-Gallery-PC-Companion"
