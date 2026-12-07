@echo off
setlocal
cd /d "%~dp0"

echo ============================================================
echo   Building AI Gallery PC Companion (Windows .exe)
echo ============================================================

python -c "import sys; assert sys.version_info >= (3, 10), f'Python 3.10+ required, found {sys.version}'" 2>nul
if errorlevel 1 (
    echo ERROR: Python 3.10 or newer is required on PATH to build the PC Companion.
    echo Please install Python 3.10+ from https://www.python.org/downloads/ and check "Add Python to PATH".
    exit /b 1
)

if not exist ".build-venv\Scripts\python.exe" (
    echo [1/3] Creating local build virtual environment...
    python -m venv .build-venv
    if errorlevel 1 exit /b 1
)

echo [2/3] Installing server and PyInstaller dependencies...
".build-venv\Scripts\python.exe" -m pip install --upgrade pip -q
if errorlevel 1 exit /b 1
".build-venv\Scripts\python.exe" -m pip install -r requirements\server.txt
if errorlevel 1 exit /b 1

echo [3/3] Packaging standalone AI-Gallery-PC-Companion.exe...
".build-venv\Scripts\pyinstaller.exe" --noconfirm --clean packaging\ai_gallery_pc.spec
if errorlevel 1 exit /b 1

if not exist "dist\AI-Gallery-PC-Companion.exe" (
    echo ERROR: Expected output dist\AI-Gallery-PC-Companion.exe was not created.
    exit /b 1
)

echo.
echo Build complete! Standalone executable is located at:
echo   %cd%\dist\AI-Gallery-PC-Companion.exe
endlocal
