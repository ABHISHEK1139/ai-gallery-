# PC operations and API guide

Run `run_backend.bat` inside `pc-companion/`. Run `app.py --check` with the configured environment for headless diagnostics. [PROTOCOL.md](PROTOCOL.md) describes phone requests; [PHONE_IMPLEMENTATION.md](PHONE_IMPLEMENTATION.md) describes the corresponding client behavior.

| Setting | Default | Purpose |
| --- | --- | --- |
| `AI_GALLERY_DATA_DIR` | `~/.ai_gallery_pc_standalone` | SQLite, profiles, batch ledger, TLS keys, temporary uploads |
| `AI_GALLERY_MODELS_DIR` | `<data>/models` | External model weights and readiness markers |
| `AI_GALLERY_PORT` | `8765` | HTTPS phone sync listener |
| `AI_GALLERY_UI_PORT` | `8766` | HTTP developer dashboard on loopback only |
| `AI_GALLERY_UPLOAD_BUFFER_GIB` | `2` | Shared upload buffer, accepts `1` or `2` |
| `AI_GALLERY_SKIP_VENV` | unset | Set `1` when using an already configured Python environment |

## Queue, staging, and model orchestration

- The HTTPS sync API receives chunks up to 4 MiB in a worker thread pool while a serial FIFO worker processes queued batches in photo-then-video groups (default 64 photos / 8 videos).
- Every file reserves its declared full size atomically at chunk 0 and releases capacity only after verified phone acknowledgment and disk cleanup.
- EmbeddingGemma 2 exports full **768D L2-normalized** vectors (pinned revision `f9972ac22e696a105c482202646979e33e4b5a1e`).
- Live stage progress (`prepare`, `faces`, `captions`, `ocr`, `speech`, `embedding`) is reported through `GET /sync/status`.

## OpenAPI export

From `pc-companion/`, run:

```powershell
.\.venv\Scripts\python.exe -m scripts.export_api
```

This writes `docs/api/generated/phone.openapi.json` and `docs/api/generated/pc.openapi.json` at the shared repository root.
