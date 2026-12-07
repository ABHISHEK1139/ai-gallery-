# Workspace layout

The repository separates the **Phone (Android)** codebase, the **PC Companion** codebase, and the **Shared Documentation** hub while keeping Android's Gradle entrypoints at the repository root so builds and the Android toolchain work seamlessly.

```text
/
  app/                           Phone (Android Kotlin + Jetpack Compose + Room + 768D Search)
    src/main/java/com/example/
      ai/                        EmbeddingGemma 2 768D LiteRT-LM engine
      data/                      Room database, FTS5, repository, preferences, backup
      domain/                    Solar/temporal/relationship parsing rules
      media/                     Android 14+ MediaStore incremental sync & deletion reconciliation
      search/                    20k-item hybrid search engine & zero-alloc 768D vector scorer
      sync/                      Protocol v3 pipelined PC sync client & WorkManager worker
      ui/                        Photos, Search, People, Albums, PC & Sync Control Center
    src/test/java/com/example/   Unit, Robolectric, and cross-side Protocol v3 contract tests
  pc-companion/                  Home PC Companion (Python FastAPI + Staged AI Pipeline)
    app.py                       Stable source/executable entry point
    run_backend.bat              Windows launcher
    run_verified_backend.bat     Configured local model launcher
    build_windows.bat            Windows packaging command
    build_mac_linux.sh           macOS/Linux packaging command
    ai_gallery_pc/               Core backend package
      server.py                  HTTPS Protocol v3 sync API, loopback admin API, queue/ledger
      engine.py                  Checkpointed stage-grouped pipeline orchestration
      store.py                   SQLite stages, People, authorization, receipts & vectorized matching
      identity.py                Per-face phone links, aliases, merge/split & snapshot validation
      scheduling.py              Homogeneous photo/video group policy
      video_segments.py          Segment metadata & original source timeline mapping
      stage_worker.py            Model adapters (SCRFD/ArcFace, Qwen, PP-OCRv5, Whisper, EmbeddingGemma 2 768D)
      face_onnx.py               SCRFD/ArcFace ONNX inference
      qwen_runtime.py            Managed llama.cpp lifecycle
      upload_buffer.py           Shared 2 GiB disk reservations and capacity snapshots
    ui/dashboard.html            Localhost developer & family pairing dashboard
    scripts/                     Setup, downloads, OpenAPI export, and verification tools
    examples/phone_sync_client.py Pinned-TLS phone transport simulator
    tests/                       Automated backend, API, identity, buffer & recovery tests
    requirements/                server.txt, media.txt, ai.txt
    packaging/                   PyInstaller build definition & handoff notes
  docs/                          Shared documentation for both Phone and PC
    STRUCTURE.md                 This workspace map
    api/                         Protocol v3 wire contract, identity sync, implementation guides & OpenAPI JSON
    validation/                  Model, acceleration, scheduling, identity & backend validation reports
```

Android Gradle root files (`settings.gradle.kts`, `build.gradle.kts`, `gradle/`, `gradle.properties`) stay at the root as required by Gradle and AI Studio Android builds. There is zero build-time asset copying between `pc-companion/` and `app/`.
