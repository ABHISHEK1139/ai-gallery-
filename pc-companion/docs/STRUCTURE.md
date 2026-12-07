# Backend layout

```text
pc-companion/
  app.py                         stable source/executable entry point
  run_backend.bat                normal Windows launcher
  run_verified_backend.bat       configured local model launcher
  build_windows.bat              Windows packaging command
  build_mac_linux.sh             macOS/Linux packaging command
  ai_gallery_pc/                 application package
    server.py                    HTTPS sync API, loopback admin API, queue/ledger
    engine.py                    checkpoint orchestration and grouped stage workers
    store.py                     SQLite stages, People, authorization and receipts
    identity.py                  per-face phone links, aliases and snapshot validation
    scheduling.py                separate image/video group policy
    video_segments.py            segment metadata and original source timeline
    stage_worker.py              model adapters and media preparation
    face_onnx.py                 SCRFD/ArcFace inference
    qwen_runtime.py              managed llama.cpp lifecycle
    upload_buffer.py             shared disk reservations and capacity snapshots
  ui/dashboard.html              local developer interface
  scripts/                       setup, downloads and explicit inference checks
  examples/phone_sync_client.py   pinned-TLS phone transport simulator
  tests/                         automated backend/API/recovery tests
  requirements/                  server.txt, media.txt, ai.txt
  packaging/ai_gallery_pc.spec    PyInstaller build definition
  docs/
    api/                         shared protocol, phone and PC guides
      README.md                  Android handoff entry point and ownership rules
      IDENTITY_SYNC.md           15 references/person, startup, names, merge and split
      generated/                 exported phone/admin OpenAPI references
    validation/                  model and downloaded-corpus validation reports
  test_artifacts/                ignored local weights, runtimes, data and evidence
  .venv/                         existing main inference/server environment
  .ocr-venv/                     existing Paddle environment
  .embedding-gpu-venv/           isolated CUDA Torch, sharing main inference dependencies
  build/, dist/                  ignored generated executable artifacts
```

Use `python -m scripts.<name>` from this directory. Tests live under `tests/`, and pytest configuration prevents explicit download/inference tools from being collected as routine tests. The small root `stage_worker.py` compatibility entry keeps already-running jobs valid across the reorganization; new jobs use the package worker.

Runtime assets and evidence retain their original on-disk locations so installed virtual environments and saved manifests remain valid. Source reorganization is scoped to the PC backend; the Android project and unrelated top-level audits are owned separately.
