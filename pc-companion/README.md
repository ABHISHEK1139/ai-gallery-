# AI Gallery PC processing backend

This is the PC backend and its localhost developer dashboard. Android is developed separately and owns media browsing, names, corrections, result import and offline search. Several phones may pair and upload; one worker processes their queued jobs in order. Each pairing has separate authorization, People records, stage history and results.

Source code is in `ai_gallery_pc/`, the dashboard in `ui/`, setup/validation tools in `scripts/`, tests in `tests/`, dependencies in `requirements/`, and packaging in `packaging/`. See [the workspace map](../docs/STRUCTURE.md). Installed environments, weights and evidence retain their existing paths.

Phone and PC developers should start with [the shared protocol](../docs/api/PROTOCOL.md), [the phone implementation guide](../docs/api/PHONE_IMPLEMENTATION.md), and [PC operations](../docs/api/PC_OPERATIONS.md). A runnable [phone transport simulator](examples/phone_sync_client.py) demonstrates uploading ahead and acknowledging results concurrently.

## Run on Windows

For the downloaded and verified assets on this PC, double-click `run_verified_backend.bat`. It selects `test_artifacts/models`, configures the isolated OCR interpreter and CUDA DLL paths, and uses `test_artifacts/backend-data` for its local state.

Python 3.12 is used for the tested environment. `run_backend.bat` starts the source backend and opens the developer dashboard. Alternatively:

```powershell
$env:AI_GALLERY_SKIP_VENV = '1'
.\.venv\Scripts\python.exe app.py --dashboard
```

The dashboard listens at **http://127.0.0.1:8766**. The phone sync API listens at **https://<PC-LAN-IP>:8765**. Phone clients must pin the certificate fingerprint obtained during pairing. The dashboard exposes pairing, model readiness, queue status, stage history, errors and advanced JSON model settings. Models belong to the default setup; the dashboard has no manual installation controls. The localhost admin API requires its dashboard token, saved in `<data directory>/admin_credentials.json`.

The default data directory is `~/.ai_gallery_pc_standalone`. Override it with `AI_GALLERY_DATA_DIR`; override the model directory with `AI_GALLERY_MODELS_DIR`. `AI_GALLERY_PORT` and `AI_GALLERY_UI_PORT` override the listening ports. `app.py --check` prints diagnostics without starting the servers.

## Models and runtime verification

The current stack is antelopev2 SCRFD/ArcFace, **Ollama `qwen3.5:0.8b` with vision**, EmbeddingGemma 2, PP-OCRv5 English/Devanagari, and faster-whisper large-v3-turbo with Silero VAD. The installed 0.8B build is Q8_0 (1,322,069,277 bytes); setup records its digest so a changed tag cannot silently reuse cached captions. Face inference uses ONNX Runtime, avoiding the InsightFace package's Windows C++ build requirement. Supply face weights consistent with their upstream license; the executable does not include them.

Use `requirements/server.txt` for the server, `requirements/media.txt` for decoders, and `requirements/ai.txt` for the inference environment. OCR may use a separate environment configured through `stage_python.ocr`. This repository's tested setup uses `.venv` and `.ocr-venv` to isolate Paddle dependencies. CUDA Whisper additionally needs compatible CUDA 12 cuBLAS and cuDNN 9 DLLs; configure their directories using `cuda_dll_directories`.

Explicit download and inference commands:

```powershell
.\.venv\Scripts\python.exe -m scripts.model_smoke --faces --download
ollama pull qwen3.5:0.8b
.\.venv\Scripts\python.exe -m scripts.download_models embedding speech ocr-det ocr-en ocr-hi
.\.venv\Scripts\python.exe -m scripts.configure_local_runtime
.\.venv\Scripts\python.exe -m scripts.verify_models faces captions embedding ocr speech
.\.venv\Scripts\python.exe -m scripts.model_smoke --embeddings
.\.venv\Scripts\python.exe -m scripts.configure_local_runtime
.\.venv\Scripts\python.exe -m scripts.verify_pipeline
```

Downloads go into `test_artifacts/models` and `test_artifacts/runtime`. The download manifests record pinned upstream revisions, byte counts and SHA-256 values. `verified-<stage>.json` stores actual inference output, elapsed time, errors and GPU samples. `verify-<stage>/worker.log` retains process diagnostics. These are small fixture checks; they do not establish accuracy on a family gallery, Hindi/Hinglish speech quality, or Android vector compatibility.

Set `AI_GALLERY_MODELS_DIR` to the downloaded `test_artifacts/models` to use these weights. A local `embedding/` directory and `speech/` directory are loaded directly. OCR uses `ocr-det/`, `ocr-en/`, and `ocr-hi/`. Faces use `models/antelopev2/` beneath the model root.

The default caption configuration uses `caption_backend: "ollama"`, `caption_endpoint: "http://127.0.0.1:11434"`, `caption_model: "qwen3.5:0.8b"` and the installed `caption_revision` digest. Start Ollama before launching the backend. Requests disable thinking, use structured JSON, cap generation at 160 tokens and use a 4,096-token context. The model stays loaded across the caption pass and is unloaded before Whisper. The earlier backend-owned llama.cpp 2B mode remains available with `caption_managed: true` and its local weights/runtime; retained 2B validation evidence is historical.

Queued multi-file batches now use separate **photo and video groups**: up to **64 photos** or **8 videos** by default, with stable photo-first partitioning inside a mixed batch. Within each group, prepare files, load faces once, load Qwen once, then OCR, speech and embeddings. Each file's stage is checkpointed independently; workers exit between stages to release memory. A ready group starts immediately without waiting to fill. `image_group_items` accepts 1–128 and `video_group_items` 1–8; an explicit legacy `stage_group_items` remains a fallback. Tensor batches remain independently bounded by `embedding_batch_size` (1–16, locally eight). Groups apply within a batch; paired libraries and FIFO batch delivery remain isolated. The reference phone sorts photos first and sends homogeneous batches using the handshake's group and byte advice. A small first batch starts work; later batches amortize model loading. The new scheduling has behavioral validation, but no measured end-to-end speedup yet.

See [media scheduling validation](../docs/validation/MEDIA_SCHEDULING.md) for the 64-test regression run, last-photo overflow, oversized-source recovery, lossless codec checks and remaining Android/quality acceptance work.

The verified local setup now uses CUDA/BF16 for EmbeddingGemma 2, with only text and vision loaded. `embedding_many` batches images and texts across files, reduces the tensor batch on CUDA out-of-memory errors, and preserves separate checkpoints and original timestamps. The active output is **768D**, retaining the full vectors. Optional `embedding_dimensions: 256` uses MRL truncation and L2-normalization again, with a distinct `-mrl256` profile; this is not the active configuration. The handshake advertises dimensions. Android query vectors must match. Eight photos plus eight captions measured **3.60 s warm at 768D**; the separate 256D pass measured 3.61 s warm and 16.36 s including worker/model loading, versus the earlier **79.22 s** CPU stage. These figures do not include other stages.

OCR uses one shared detector and both English/Hindi recognizers, with no document orientation, unwarping or line orientation modules. The locally verified CPU setup enables MKL-DNN. With `ocr_text_gate: "caption"`, Qwen returns `has_readable_text` for each temporal window. Only explicit false values covering a frame skip OCR; missing fields, missing captions, unassessed frames or overlapping positive windows run it. This gate skipped 57/155 corpus frames without dropping any of the 43 previously recognized regions. It is a small execution sample; small text can still be missed. Set `ocr_text_gate: "off"` to run the detector on every frame. Exact duplicate frames reuse face/OCR/embedding computation while retaining timestamps; approximate deduplication remains disabled.

To create the isolated GPU environment on Windows, run `scripts/setup_embedding_gpu.ps1` after installing `.venv` dependencies. It installs CUDA Torch 2.11.0 and matching Torchvision without replacing the main CPU environment. Run `python -m scripts.benchmark_acceleration embedding` and `python -m scripts.configure_local_runtime` through `.venv` to publish and select verified GPU settings. GPU model weights use BF16, not FP16; measured allocation was approximately 1.52 GB including activations. OCR gating can be evaluated separately with `python -m scripts.benchmark_acceleration gating`.

## Recovery and ownership

The PC provides a shared **2 GiB temporary upload buffer**, configurable to **1 GiB** with `AI_GALLERY_UPLOAD_BUFFER_GIB=1`. The first chunk reserves the whole file, so partial uploads can finish even when new files cannot fit. `GET /sync/buffer` reports capacity. Full-buffer responses return `429` and `Retry-After`; originals are deleted only after durable phone import/acknowledgment and verified cleanup.

If the next photo would cross the byte limit, seal and trigger the completed batch, drain results/acknowledgments, and retry that photo in a new batch. Never admit a partial reservation for it. A single file larger than the whole buffer returns structured `413 file_exceeds_buffer` with `retryable: false`. Oversized videos can use the new `original_segment` contract: independently verified stream-copy parts, each with its own hash, source hash and original timeline. `python -m scripts.split_video <video> --output <parts-directory> --max-bytes 268435456` creates parts and a manifest, checking encoded packets and decoded video frames against the source. The reference client invokes it automatically for oversized videos when run as a module in the media environment. Unsupported open-GOP/container cases fail explicitly. Independent segment boundaries can still change caption/speech context and sampling; model-output parity is not established. See the [phone guide](../docs/api/PHONE_IMPLEMENTATION.md) for import, source completion and revocation rules.

To reduce idle time, the phone must trigger a small first batch immediately, then upload subsequent batches while inference runs and import/acknowledge ready results concurrently. The PC never waits for the buffer to fill. The limit covers uploaded media on disk; model files, subprocess memory and inference scratch are additional. A slow/disconnected phone can still exhaust queued work.

SQLite records each stage independently with its provenance and dependencies. Reconnect planning loads completed keys in bulk. Successful stages survive a partial failure; failed stages can retry, and model revision changes invalidate dependent work. Entirely cached results can be delivered in a fresh batch without another media upload.

PC People IDs are stable within a pairing. Signatures remain on the PC. The phone confirms observation-to-person links and sends revisioned person snapshots; stale revisions cannot replace newer names. Ambiguous identities remain pending review. Video face tracks use conservative spatial/signature association; this implementation does not use ByteTrack or establish who performed an action from mere presence.

The complete [Android API handoff](../docs/api/README.md) now includes a paginated startup identity inventory, **15 reference photos per person**, metadata-only rename/merge/undo and per-observation split corrections. A mixed PC group can retain different confirmed phone identities for its individual faces while leaving unreviewed faces unresolved; automatic physical re-clustering is not implemented. See [identity synchronization](../docs/api/IDENTITY_SYNC.md) for payloads and required phone persistence rules.

Authorized derived results remain in the PC index for reuse. Temporary originals and derived frame files are removed after the phone verifies and acknowledges the result digest. A durable receipt is written before cleanup. Locked files produce `cleanup_pending`, and cleanup is retried. Revocation removes PC derived evidence and prevents late inference results from restoring it. This is filesystem deletion; it is not a claim of secure physical erasure.

## Validate and package

```powershell
.\.venv\Scripts\python.exe -m pytest -q
.\.venv\Scripts\python.exe -m PyInstaller --noconfirm packaging\ai_gallery_pc.spec
.\dist\AI-Gallery-PC-Companion.exe --check
.\.venv\Scripts\python.exe -m scripts.verify_executable
.\.venv\Scripts\python.exe -m scripts.export_api
```

`build_windows.bat` creates an isolated build environment. The resulting executable includes the web server, developer dashboard and worker sources. AI packages, model weights and llama.cpp remain external and must be configured on the target PC. Android integration uses [the protocol guide](../docs/api/PROTOCOL.md); its protocol is version 3 and result schema is version 2. Model inference evidence and limitations are in [model validation](../docs/validation/MODELS.md).

## Downloaded media corpus

Run a reproducible test on ten public images and ten short original videos:

```powershell
.\.venv\Scripts\python.exe -m scripts.test_downloaded_media download
.\.venv\Scripts\python.exe -m scripts.test_downloaded_media run
.\.venv\Scripts\python.exe -m scripts.test_downloaded_media summary
.\.venv\Scripts\python.exe -m scripts.benchmark_grouped_pipeline --mode captions
.\.venv\Scripts\python.exe -m scripts.benchmark_grouped_pipeline --mode pipeline
.\.venv\Scripts\python.exe -m scripts.benchmark_grouped_pipeline --verify-results
.\.venv\Scripts\python.exe -m scripts.benchmark_thinking
```

The corpus lives in `test_artifacts/corpus20/`. Its manifest records pinned upstream repositories, URLs, file hashes, dimensions, durations and audio-stream counts. No generated media or trimmed clips are substituted. The test uses the real checkpointed PC engine and configured model environments. The original harness runs one item at a time; the grouped harness uses stage passes across files. Both validate all six stages, captions, normalized vectors at the configured 256D or 768D size, boxes, video timestamps and cache replay. This exercises the same engine used by queued jobs; it does not simulate an Android client. Use `--output test_artifacts/accelerated-pipeline` with the grouped harness to keep current acceleration evidence separate from the earlier CPU run.

`report.html` displays previews and model output; `summary.json` contains concise results. `results/` keeps full per-file inference evidence, and `logs/` keeps stage requests, responses and model logs. Reruns preserve previous attempts. Use `run --ids image-01 video-09` to retry selected items, or `summary` to regenerate the report from completed results. Completion checks do not establish caption, identity, OCR or transcription accuracy on arbitrary media; review the retained outputs separately.

`benchmark_thinking` compares installed Ollama 0.8B and 2B tags on identical prepared images and six-frame video windows. Each mode runs twice with reversed order, temperature zero, seed 42, a 4,096-token context and the same 1,024-token output budget. That larger budget lets thinking finish; the production caption adapter retains its 160-token limit and disabled thinking. Separate warm-up records include loading and residency; timed requests record first answer, total time and native generation counters. Reports under `test_artifacts/thinking-comparison/` retain final answers and counts of reasoning characters. A request that exhausts the output limit is incomplete. Run this benchmark with other inference jobs idle to avoid GPU contention.
