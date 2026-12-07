# PC-Side AI Optimization, Memory Co-Residency & Benchmark Report

> [!NOTE]
> All timings, VRAM figures, and quality comparisons in this report were measured directly on this workstation (**12th Gen Intel Core i5-12500H** — 12 cores / 16 logical threads, **15.69 GB RAM**, **NVIDIA GeForce RTX 3050 Laptop GPU — 4,096 MiB VRAM**, plus **Intel Iris Xe Graphics**) against the repository's 20-file multimodal corpus (`10` images + `10` videos, `155` sampled frames) and labeled OCR evaluation datasets (`qwen-ocr`).

---

## 1. Executive Summary & Live End-to-End Speedup

Comparing the baseline full pipeline (`qwen08/pipeline`), the intermediate accelerated baseline (`accelerated-pipeline`), and the **implemented & live-verified Dual-Track + Co-Resident + Qwen-Primary upgrade (`upgraded-pipeline-v2`)**:

| Pipeline Version | Wall Time (`20` files) | Speedup vs Baseline | Speedup vs Accelerated | Peak VRAM (`nvidia-smi`) | Validation (`validate()`) | Cache Replay |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Original Baseline (`qwen08`) | `1,850.23 s` | `1.00x` | — | ~1.7 GB | `20 / 20 passed` | — |
| Intermediate (`accelerated-pipeline`) | `789.95 s` | `2.34x` | `1.00x` | `2,809 MiB` | `20 / 20 passed` | — |
| **Upgraded Production Pipeline (`Dual-Track + Co-Residency + Qwen-Primary`)** | **`148.01 s`** | **`12.50x`** | **`5.34x`** | **`3,771 MiB / 4,096 MiB`** *(zero OOM)* | **`20 / 20 passed`** | **`1.25 s`** (`all_cache_reused`) |

### Complete AI-by-AI Work & Timing Breakdown (Live `148.01 s` Run)

| AI Model / Stage | Device & Precision | Exact Work Performed (`corpus20`) | Photos (`10`) | Videos (`10`) | Total Stage Sum | Previous (`accelerated`) | Speedup |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| **Media Prep** (`Pillow` + `PySceneDetect` + `OpenCV/FFmpeg`) | CPU | EXIF-rotated `10` photos (`<=768px`) + adaptive shot sampling across `10` videos (`145` video frames, `155` total) | `0.64 s` | `6.53 s` | **`7.18 s`** | `8.36 s` | `1.16x` |
| **Faces** (`antelopev2`: `SCRFD-10G` + `glintr100.onnx`) | CPU (`12 threads`, batched ArcFace + track reuse) | Detected **`47` face observations** (`4` photo, `43` video incl. `37` in `video-04`), `512D` L2 signatures, identity clustering *(concurrent with GPU Captions!)* | `8.43 s` | `78.72 s` | **`87.15 s`** | `207.94 s` | **`2.39x`** |
| **Captions & Scene Text** (`Ollama qwen3.5:0.8b`, `Q8_0`, `think=off`) | GPU (`~1.64–1.67 GB` VRAM) | Processed **`45` windows** (`10` photo `ctx=2048`, `35` video `ctx=4096`), extracted `visible_text`, set `has_readable_text` & `needs_precise_ocr` | `13.87 s` | `57.39 s` | **`71.27 s`** | `82.90 s` | `1.16x` |
| **OCR** (`qwen_primary` → selective `PP-OCRv5` fallback) | CPU | **`14` no-text** skipped, **`6` text items** (`image-01/06/07/09`, `video-05/07`) handled by Qwen (`9` records indexed), **`0` heavy Paddle runs** needed | `0.46 s` | `0.29 s` | **`0.75 s`** | `341.37 s` | **`455x`** |
| **Speech** (`faster-whisper large-v3-turbo`, `int8_float16`, VAD) | GPU (`1,105 MiB` VRAM) | `PyAV` pre-probe skipped **`5` silent videos (`0 s`)**; transcribed **`5` audio videos** → **`10` utterances** | `0.00 s` | `21.91 s` | **`21.91 s`** | `26.65 s` | `1.22x` |
| **Embeddings** (`google/embeddinggemma-2`, `BF16` CUDA) | GPU (`bs=4` imgs / `bs=8` texts, `1,415 MiB` VRAM) | Computed **`210` `768D` L2 vectors** (`155` visual + `55` caption/transcript text) across 3 groups with **1 warm persistent worker** | `13.97 s` | `29.31 s` | **`43.28 s`** | `109.59 s` | **`2.53x`** |

*(Sum of stage times `231.54 s` compressed into **`148.01 s` wall time** — **`83.53 s` saved by concurrent CPU+GPU Dual-Track overlap**.)*

---

## 2. Live VRAM Footprint & Co-Residency Matrix (`4 GB`, `6 GB`, `8 GB+`)

Measured using `nvidia-smi --query-gpu=memory.used,memory.free`, Ollama `/api/ps`, and PyTorch `torch.cuda.max_memory_allocated()` on RTX 3050 Laptop GPU (**4,096 MiB total**, **~3,096 MiB free** at Windows desktop idle with `865–867 MiB` OS/display overhead).

### 2.1 Single-Model VRAM & Throughput Profiles

| Model / Engine | Precision / Config | Disk Size | Ollama `size_vram` / PyTorch Alloc | **Actual `nvidia-smi` Delta (MiB)** | Latency / Throughput Measured | Notes |
| --- | --- | ---: | ---: | ---: | --- | --- |
| `qwen3.5:0.8b` (Ollama) | `Q8_0`, `num_ctx=4096`, `think=off` | 1.3 GB | 519.2 MiB | **1,673 MiB** | **0.694 s/req** (`130.9 tok/s`) | Reported `size_vram` excludes ~1.15 GB `mmproj` + KV + CUDA compute buffer! |
| `qwen3.5:0.8b` (Ollama) | `Q8_0`, **`num_ctx=2048`**, `think=off` | 1.3 GB | ~519 MiB | **1,641 MiB** | ~0.69 s/req | Fits cleanly on single photos (`max(ctx, 4096)` auto-expands multi-frame windows). |
| `qwen3.5:2b` (Ollama) | GGUF, `num_ctx=4096`, `think=off` | 2.7 GB | 1,834.0 / 2,824.9 MiB | **2,581 MiB** (+CPU spill) | **2.331 s/req** (`43.7 tok/s`) | **Spills ~991 MiB to host RAM** on 4 GB GPU (`3.3x` slower than 0.8B). |
| `EmbeddingGemma 2` | `BF16` CUDA, `audio=None`, `bs=1` | 1,455 MB | 939.6 MiB peak alloc | **1,069 MiB** | **2.70 img/s** (2.96 s / 8 imgs) | Slowest batch size; lowest peak memory. |
| `EmbeddingGemma 2` | `BF16` CUDA, `audio=None`, `bs=2` | 1,455 MB | 1,022.0 MiB peak alloc | **1,193 MiB** | **4.91 img/s** (1.63 s / 8 imgs) | Fallback batch size for tight (`<3.0 GiB` free) GPUs. |
| `EmbeddingGemma 2` | `BF16` CUDA, `audio=None`, **`bs=4`** | 1,455 MB | 1,190.0 MiB peak alloc | **1,415 MiB** | **5.19 img/s** (**1.542 s** / 8 imgs) | **Best throughput overall** + saves **436 MiB** vs `bs=8`! |
| `EmbeddingGemma 2` | `FP16` CUDA, `audio=None`, **`bs=4`** | 1,455 MB | ~1,190 MiB | **~1,415 MiB** | **5.24 img/s** (**1.526 s** warm / 8 imgs) | **`0.99925` min cosine vs BF16** (`0.075%` delta) — avoids `FP32` fallback on Turing GPUs! |
| `EmbeddingGemma 2` | `BF16` CUDA, `audio=None`, `bs=8` | 1,455 MB | 1,448.4 MiB peak alloc | **1,851 MiB** | 5.14 img/s (1.558 s / 8 imgs) | Former default: **more VRAM, no faster**. |
| `faster-whisper large-v3-turbo` | `int8_float16` CUDA, `beam=3`, VAD | 1,547 MB | — | **1,105 MiB** (`1,087` load) | 21.91–26.65 s | Compact & fast in `int8_float16`. |
| `faster-whisper large-v3-turbo` | `float16` CUDA | 1,547 MB | — | **2,024 MiB** | 0.538 s warm short clip | Nearly doubles VRAM; leaves too little headroom on 4 GB GPU. |

### 2.2 Co-Residency Matrix (`Photos First → Videos Last`)

| Hardware Tier | Co-Resident Strategy | Measured / Budgeted Peak VRAM | Fits Without Swap? | Notes |
| --- | --- | --- | --- | --- |
| **4 GB Laptop GPU** *(Photos Phase & Silent Videos)* | **Captions (`qwen3.5:0.8b`) + Embeddings (`EmbeddingGemma bs=2..4`)** | **3,701 MiB** (`bs=2`) / **3,766–3,771 MiB** (`bs=4`) | **Yes (Live Tested ✓)** | `Whisper` is never loaded until an audio video arrives. |
| **4 GB Laptop GPU** *(Video Speech Handoff)* | Evict `Qwen` (`keep_alive=0`) → **Whisper (`int8_float16`) + warm Embedding (`bs=4`)** | **~3,387 MiB** (`338–576 MiB` free) | **Yes** | `EmbeddingGemma` stays anchored with **0 cold reloads** across the whole session! |
| **4 GB Laptop GPU** *(All-3 on GPU at once)* | `qwen3.5:0.8b` + `whisper int8_float16` + `EmbeddingGemma bs=4` | `~4,161 MiB` delta (+OS) | **No (OOM / Spills)** | Prevented automatically by `"pair"` residency policy in `StageRunner`. |
| **6–12+ GB GPU** (`>= 5.2 GiB` free) | **All-GPU residency** (`qwen3.5:0.8b/2b` + `whisper` + `EmbeddingGemma` + optional CUDA `AntelopeV2` / `Paddle GPU`) | `~4.7–6.8 GB` delta | **Yes** | `"all"` residency keeps every worker warm simultaneously (`0` swaps). |

---

## 3. Architecture: Dual-Track Photos-First → Videos-Last Execution

Implemented in [engine.py](../../pc-companion/ai_gallery_pc/engine.py), [stage_worker.py](../../pc-companion/ai_gallery_pc/stage_worker.py), and [face_onnx.py](../../pc-companion/ai_gallery_pc/face_onnx.py):

```mermaid
flowchart TB
    subgraph Phase1["Phase 1: Photos Batch (Zero Whisper)"]
        direction LR
        P_CPU["CPU Track (12 threads)\nprepare -> faces (batched glintr100)\n-> ocr (qwen_primary / gated det)"]
        P_GPU["GPU Track (~3,766 MiB — Warm Pair)\nQwen 0.8B (ctx=2048)\n+ EmbeddingGemma bs=4"]
        P_CPU -- "EXIF frames" --> P_GPU
        P_GPU -- "has_readable_text / needs_precise_ocr" --> P_CPU
    end

    Check{"Any video with\naudio stream?"}
    Phase1 --> Check
    Check -- "No" --> SkipW["Whisper NEVER loaded (0s, 0 MiB)"]

    subgraph Phase2["Phase 2: Videos Batch Last"]
        direction TB
        V1["Step 2A — Video Captions + CPU Faces/OCR (Same Warm Pair)\nAlready-warm Qwen (ctx=4096) + CPU prepare/faces/OCR"]
        Swap["Step 2B — Evict Qwen (keep_alive=0), Keep EmbeddingGemma Warm\nLoad Whisper large-v3-turbo int8_fp16 (~3,387 MiB)"]
        V2["Step 2C — Transcribe Audio -> Unload Whisper -> Batched Embedding"]
        V1 --> Swap --> V2
    end

    Check -- "Yes" --> V1
```

---

## 4. Stage Optimization Findings & Code Upgrades Applied

1. **OCR (`PP-OCRv5` vs `Qwen-Primary`, [stage_worker.py](../../pc-companion/ai_gallery_pc/stage_worker.py)):**
   - Live profiling on `.ocr-venv` (`83` frames, `43` regions) proved `PP-OCRv5_server_det` consumes **98.7%** (`282.13 s / 285.73 s`) of OCR CPU time, while `en` + `hi` mobile recognizers combined take `< 1%` (`2.73 s`).
   - Added **shape-grouped `TextDetection.predict(..., batch_size=4)`** (**`1.87x`** faster on video frames with `100%` identical boxes), **perceptual video frame dedup (`MAE <= 2.5`)**, **conditional Hindi cascade (`hi_thresh=0.90`)**, and **`ocr_text_gate="qwen_primary"`** (Qwen handles English scenes/signs/code inside the existing caption pass, escalating to `PP-OCRv5` only for dense bills/receipts/Devanagari where `qwen3.5:0.8b` scored `0–54.6%` F1).
2. **Faces (`antelopev2`, [face_onnx.py](../../pc-companion/ai_gallery_pc/face_onnx.py) & [stage_worker.py](../../pc-companion/ai_gallery_pc/stage_worker.py)):**
   - `glintr100.onnx` (`248.6 MB`) dominated **84–88%** of face runtime on CPU (`batch=1`, `threads=4`).
   - Added **batched ArcFace (`[N, 3, 112, 112] -> [N, 512]`)**, **`intra_op_num_threads = min(12, cores)`** (`1.27x` at `0%` loss), and **temporal track embedding reuse (`IoU >= 0.85`, `det >= 0.75`, max 2 intermediate skips)** — reducing `video-04` (`37` faces) from `134.08 s` → **`21.95 s` (`6.1x`)**.
3. **Embeddings (`EmbeddingGemma 2`, [stage_worker.py](../../pc-companion/ai_gallery_pc/stage_worker.py) & [configure_local_runtime.py](../../pc-companion/scripts/configure_local_runtime.py)):**
   - Set default image **`batch_size=4`** (faster than `bs=8` and **`-436 MiB` VRAM**), added **`torch.inference_mode()`**, fixed CUDA **`FP16` fallback** (replacing silent `FP32` fallback when `not is_bf16_supported()`), and eliminated multi-group cold reloads via `StageRunner` worker pooling.
4. **Settings & Runtime Auto-Tuning ([server.py](../../pc-companion/ai_gallery_pc/server.py), [configure_local_runtime.py](../../pc-companion/scripts/configure_local_runtime.py), [test_acceleration.py](../../pc-companion/tests/test_acceleration.py)):**
   - Validated new settings in `/api/settings`, added free-VRAM auto-selection (`<2.6 GiB` → `bs=2`, `2.6–5.2 GiB` → `bs=4` + `num_ctx=2048` + `"pair"`, `>=5.2 GiB` → `bs=8` + `"all"`), and added regression tests (**76 passed** in `pytest`).

---

## 5. 5,000-Photo Scaling Projection (4 GB RTX 3050 + i5-12500H)

Using measured steady-state rates (`prepare ~0.06 s`, `qwen0.8b ~0.75 s GPU`, `faces ~0.55–0.65 s CPU`, `EmbeddingGemma bs=4 ~0.23 s GPU`, `Whisper = 0 s`, CPU `faces+ocr` overlapped with GPU `captions` across `64`-photo groups):

- **Typical Personal Gallery (~`5%` dense bills/Hindi escalations):** **`~1 hr 25 min – 1 hr 35 min`** (`~1.05–1.10 s/photo` effective).
- **Casual Scene-Heavy Gallery (~`0%` `PP-OCRv5` escalation):** **`~1 hr 25 min`**.
- **Document/Receipt-Heavy Gallery (~`35%` `PP-OCRv5` escalations):** **`~3 hr 25 min`** *(down from `~15+ hours`)*.

---

## Benchmark Verification Ledger

| Benchmark / Suite | Scope | Measured Result |
| --- | --- | --- |
| `pytest` Regression Suite ([test_acceleration.py](../../pc-companion/tests/test_acceleration.py) + 8 backend test modules) | `76` unit & integration tests | **76 passed** in `35.18 s` |
| Live E2E `corpus20` Run (`upgraded-pipeline-v2`) | `20` files (`10` imgs, `10` vids, `155` frames, `210` `768D` vectors) | **20 / 20 passed** in **`148.01 s`** (`12.50x` vs baseline), peak **`3,771 MiB` VRAM**, cache replay **`1.25 s`** |
| Live VRAM & Co-Residency Sweep | `qwen3.5:0.8b/2b`, `EmbeddingGemma bs=1/2/4/8` BF16/FP16, `Whisper` | `0.8b ctx=2048 + Whisper` = `3,625 MiB` ✓; `0.8b ctx=2048 + Emb bs=4` = `3,766 MiB` ✓ |
| Live Face ONNX & OCR Sweeps | `AntelopeV2` (`video-04` 37 faces), `PP-OCRv5` (`83` frames, `43` regions) | `batch_rec` + `threads=12` = `1.27x` (`0%` loss); `det batch_size=4` = `1.87x` (`0%` loss) |
