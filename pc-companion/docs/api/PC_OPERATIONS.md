# PC operations and API guide

Run `run_backend.bat` at the backend root. The default local setup selects downloaded assets, applies model interpreter configuration and opens the loopback dashboard. Run `app.py --check` with the configured environment for headless diagnostics. [PROTOCOL.md](PROTOCOL.md) describes phone requests; [PHONE_IMPLEMENTATION.md](PHONE_IMPLEMENTATION.md) describes the corresponding client behavior.

| Setting | Default | Purpose |
| --- | --- | --- |
| `AI_GALLERY_DATA_DIR` | `~/.ai_gallery_pc_standalone` | SQLite, profiles, batch ledger, TLS keys, temporary uploads |
| `AI_GALLERY_MODELS_DIR` | `<data>/models` | External model weights and readiness markers |
| `AI_GALLERY_PORT` | `8765` | HTTPS phone sync listener |
| `AI_GALLERY_UI_PORT` | `8766` | HTTP developer dashboard on loopback only |
| `AI_GALLERY_UPLOAD_BUFFER_GIB` | `2` | Shared upload buffer, accepts `1` or `2` |
| `AI_GALLERY_SKIP_VENV` | unset | Set `1` when deliberately using an already configured Python environment |

The verified local launcher uses `test_artifacts/backend-data` and `test_artifacts/models`. Weights and installed environments are deliberately retained at their existing paths during source reorganization. Moving a Python virtual environment can break its scripts. Model files, runtime binaries and test evidence are ignored by Git.

## Queue and resource behavior

The network API receives chunks while one worker performs inference. Upload filesystem writes and checksums run in a thread pool to keep status requests responsive. Every file reserves its declared full size at admission, under the same lock used by every phone. Files remain charged through processing and ready delivery until verified deletion. Failed worker cleanup and revoked files that cannot be deleted remain charged. The PC does not intentionally wait for the buffer to reach a minimum before processing a queued batch.

The 1–2 GiB limit covers temporary uploaded media, including queued, processing and unacknowledged delivery batches. Models and inference scratch have separate requirements. At admission, the backend also checks free disk space with a scratch headroom allowance. This is not a filesystem quota against unrelated programs consuming disk. Existing data from a previous larger configuration can exceed a newly reduced cap; new reservations are blocked until cleanup reduces usage.

Phone clients must trigger small ready batches promptly and continue importing/acknowledging results concurrently. A server cannot infer a file's media type or consent manifest from bytes alone, and it cannot keep processing after its queue runs dry. A buffer mitigates transfer delays only when the phone supports pipelining and the network can keep up.

Qwen, Whisper and embeddings run sequentially on CUDA in the verified local setup; faces and OCR use CPU. Embeddings use the isolated `.embedding-gpu-venv`, BF16, full normalized 768D text/vision vectors and tensor batches of eight. Model weights and activations occupy more than the quantized model-size estimate; the measured eight-photo embedding pass allocated approximately 1.52 GB on CUDA. A multi-file batch now partitions into homogeneous groups: up to 64 photos, then up to eight videos by default. It runs each group stage by stage, reusing loaded models across its files. Model subprocesses release their memory after each stage. The grouping count does not increase the GPU tensor batch size. There is no wait to fill a group, no cross-batch coalescing and no parallel GPU inference; FIFO batches preserve member/delivery boundaries. A one-file batch retains startup overhead. More simultaneous prepared videos require extra scratch space outside the upload buffer.

`embedding_device` accepts `cpu` or `cuda`; requesting CUDA with a CPU-only Torch runtime fails explicitly. `embedding_dimensions` accepts 256 or 768, `embedding_batch_size` accepts 1–16, `image_group_items` accepts 1–128 and `video_group_items` accepts 1–8. An explicit legacy `stage_group_items` (1–32) remains a fallback for unspecified per-type limits. The local runtime configurator preserves selected per-type settings and chooses 64/eight for a new setup. Scheduling changes do not invalidate inference checkpoints. Per-file results record device, dtype, dimensions, tensor batch size and peak allocated CUDA bytes. A batched embedding call apportions its measured time across files and records `shared_batch_elapsed_sec`; those shares describe throughput rather than individual completion latency. A failed combined request retries files separately so successful neighboring files can retain checkpoints.

The handshake advertises `media_groups_v1`, per-type group/byte advice, and `video_segments_v1`. Whole files that exceed the configured capacity return `413 file_exceeds_buffer` before body admission. Lossless stream-copy video segments carry separate source and part identities, explicit source timeline metadata and an upload source-hash header. The PC validates metadata consistency and part checksums; the source-owning client must verify packets and decoded frames against its original. Known source segments are included in source-level revocation. A photo that would cross the remaining buffer is deferred until acknowledged cleanup releases capacity. The reference phone seals complete batch prefixes under backpressure and persists their deferred suffixes. See [PHONE_IMPLEMENTATION.md](PHONE_IMPLEMENTATION.md) for Android work and segmentation limitations.

`ocr_text_gate: "caption"` uses Qwen's per-window `has_readable_text` field to skip explicit negative frames; missing or conflicting coverage runs OCR. Use `"off"` to run every frame. `ocr_mkldnn: true` selects the locally verified CPU optimization. The adapter uses detector/recognizer components directly, so document orientation, unwarping and text-line orientation modules are absent. Changing the gate or dimensions invalidates the corresponding checkpoints; a gate also fingerprints its caption dependency.

The default caption model is Ollama `qwen3.5:0.8b`; start the local Ollama service before the backend. `scripts.configure_local_runtime` selects the installed model and records its digest. Native requests use `think: false`, a structured JSON schema, `num_ctx: 4096` and `num_predict: 160`. The backend unloads the model at the end of the caption pass before starting Whisper. Switching the model invalidates caption and dependent embedding checkpoints. The older 2B llama.cpp assets remain available for explicit comparisons.

## APIs and generated references

The phone API serves `/docs` and `/openapi.json` on HTTPS. Its authenticated routes include planning, handshake/resume, chunk upload, trigger, status, delta pull, acknowledgment, buffer status, People decisions and revocation. `/health` and PIN exchange do not require a bearer token. OpenAPI provides the route/header inventory; JSON body semantics are specified in the shared protocol guide because several routes parse bounded raw JSON themselves.

The developer API uses HTTP loopback and requires `X-Dashboard-Token` from `<data>/admin_credentials.json`. Never expose it over LAN. Dashboard tokens change at startup. `/api/dashboard` includes models, batch queue, stage history and `upload_buffer`. `/api/settings` reads/writes permitted pipeline settings. `/api/libraries/{member_id}` reports a profile's derived data; `/api/libraries/{member_id}/search?q=...` performs developer text search. `/api/local-jobs` copies explicitly supplied test paths into temporary staging; `/api/jobs/{batch_id}/result` retrieves results; `/api/jobs/{batch_id}/clear` removes local-test staging.

Generate static endpoint references without copying tokens:

```powershell
.\.venv\Scripts\python.exe -m scripts.export_api
```

This writes `docs/api/generated/phone.openapi.json` and `pc.openapi.json`. These files describe endpoints and are safe to share with the Android developer. Do not share model directories, database contents, `admin_credentials.json`, pairing exports, TLS private keys or bearer tokens.

## Persistence and recovery

SQLite checkpoints independent stages and authorized derived results. Atomic JSON files persist upload metadata and batch state. On restart, active uploads reset, processing batches requeue, and recorded payloads are checked against their sizes and hashes. Interrupted unverified bytes remain resumable; missing/corrupted queued files return to uploading. The global buffer is reconstructed from persistent file reservations rather than a process-local counter.

Abandoned uploading batches expire after 24 hours; ready delivery expires after 72 hours. Originals remain on the phone. Durable acknowledgment receipts are saved before cleanup. `cleanup_pending` means deletion has not yet been verified; it does not mean the disk space is available. Repeat acknowledgment to retry promptly; the reaper also retries periodically. Pair removal revokes the library. Filesystem deletion does not guarantee physical secure erasure.

Validate with `python -m pytest -q`, then build using `build_windows.bat`. Model inference and media-corpus commands live in `scripts/`; results live in `test_artifacts/`. The developer dashboard, automated API simulations and inference smoke tests do not establish physical Android interoperability until both apps run the acceptance scenarios together.
