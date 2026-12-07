# Keep CUDA Torch isolated; reuse the installed inference dependencies from .venv.
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$mainPython = Join-Path $projectRoot '.venv\Scripts\python.exe'
$gpuPython = Join-Path $projectRoot '.embedding-gpu-venv\Scripts\python.exe'
& $mainPython -m venv (Join-Path $projectRoot '.embedding-gpu-venv')
if ($LASTEXITCODE -ne 0) { throw 'Could not create embedding environment' }
Set-Content -LiteralPath (Join-Path $projectRoot '.embedding-gpu-venv\Lib\site-packages\gallery_shared.pth') -Value (Join-Path $projectRoot '.venv\Lib\site-packages') -Encoding ascii
& $gpuPython -m pip install --ignore-installed --no-deps torch==2.11.0+cu128 torchvision==0.26.0+cu128 --index-url https://download.pytorch.org/whl/cu128
if ($LASTEXITCODE -ne 0) { throw 'Could not install CUDA Torch' }
& $gpuPython -m pip install --ignore-installed 'setuptools<82'
if ($LASTEXITCODE -ne 0) { throw 'Could not install compatible setuptools' }
& $gpuPython -m pip check
if ($LASTEXITCODE -ne 0) { throw 'Embedding environment dependencies are inconsistent' }
& $gpuPython -c 'import torch; assert torch.cuda.is_available(); assert torch.cuda.is_bf16_supported(); print(torch.__version__, torch.cuda.get_device_name(0))'
if ($LASTEXITCODE -ne 0) { throw 'CUDA/BF16 verification failed' }
