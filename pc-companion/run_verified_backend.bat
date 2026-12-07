@echo off
setlocal
cd /d "%~dp0"
set "AI_GALLERY_DATA_DIR=%~dp0test_artifacts\backend-data"
set "AI_GALLERY_MODELS_DIR=%~dp0test_artifacts\models"
set "AI_GALLERY_SKIP_VENV=1"
".venv\Scripts\python.exe" -m scripts.configure_local_runtime
if errorlevel 1 exit /b 1
".venv\Scripts\python.exe" app.py --dashboard
endlocal
