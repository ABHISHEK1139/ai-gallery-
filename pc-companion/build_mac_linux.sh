#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

echo "============================================================"
echo "  Building AI Gallery PC Companion (macOS / Linux)"
echo "============================================================"

if ! command -v python3 >/dev/null 2>&1; then
  echo "ERROR: python3 is required (Python 3.10 or newer)."
  exit 1
fi

python3 -c 'import sys; assert sys.version_info >= (3, 10), f"Python 3.10+ required, found {sys.version}"'

if [ ! -x ".build-venv/bin/python" ]; then
  echo "[1/3] Creating local build virtual environment..."
  python3 -m venv .build-venv
fi

echo "[2/3] Installing pinned server and PyInstaller dependencies..."
.build-venv/bin/python -m pip install --upgrade pip -q
.build-venv/bin/python -m pip install -r requirements/server.txt

echo "[3/3] Packaging standalone AI-Gallery-PC-Companion binary..."
.build-venv/bin/pyinstaller --noconfirm --clean packaging/ai_gallery_pc.spec

if [ ! -f "dist/AI-Gallery-PC-Companion" ]; then
  echo "ERROR: Expected binary dist/AI-Gallery-PC-Companion was not created."
  exit 1
fi

echo ""
echo "Build complete! Standalone binary is located at:"
echo "  $(pwd)/dist/AI-Gallery-PC-Companion"
