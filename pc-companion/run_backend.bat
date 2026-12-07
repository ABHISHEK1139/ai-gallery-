@echo off
setlocal
cd /d "%~dp0"
if exist "test_artifacts\models\qwen\Qwen3.5-2B-Q4_K_M.gguf" (
    call run_verified_backend.bat
    exit /b
)
if exist ".venv\Scripts\python.exe" (
    set AI_GALLERY_SKIP_VENV=1
    ".venv\Scripts\python.exe" app.py --dashboard
) else (
    python app.py --dashboard
)
endlocal
