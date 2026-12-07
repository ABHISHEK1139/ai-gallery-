# Local model validation — December 7, 2026

The active caption model is now **Ollama `qwen3.5:0.8b`**, as requested. Its installed Q8_0 build is 1,322,069,277 bytes, with digest `de63045f29755d4721c09d54c9b45c2dadb644f4fd7d604d4cac90d96049971c`. Thinking is disabled; the context is 4,096 tokens and generated output is capped at 160 tokens. `run_backend.bat` selects this configuration. The dashboard displays readiness and has no manual model installation controls.

The latest verified local setup also uses CUDA/BF16 batched embeddings, full normalized **768D** output, caption-based OCR gating and CPU MKL-DNN. The experimental 256D first eight-photo group fell from 190.042 s to 67.054 s; the warm embedding check measured essentially the same time at 768D and 256D. See [acceleration validation](ACCELERATION.md) for cold/warm timings, memory, vector consistency, the 48-request thinking comparison and limitations. The CPU-embedding measurements below remain historical evidence.

The 0.8B caption pass completed **10/10 images and 10/10 videos** with structured output. Warm photo requests averaged **0.854 s**, median **0.828 s**, range **0.494–1.246 s**. Whole-video caption requests ranged **0.812–11.488 s**, depending on the number of temporal windows. The complete caption benchmark, including media preparation, took **55.951 s**. These are caption-stage measurements, not full-pipeline latency. The first response reported only 8 ms of model loading, so this is a warm-model measurement. Ollama reported approximately 113 generated tokens/second across these requests, excluding visual prefill and other work.

Outputs, native runtime counters and reports are retained in `test_artifacts/qwen08/captions/`; `test_artifacts/qwen08/quality-review.json` records manual visual findings. Execution passed, but hallucinations remain: a blurred cockatoo was called a giraffe, an orange crest became a headband, and a street scene acquired an invented shotgun/microphone. No general accuracy improvement over 2B is claimed.

The real grouped 0.8B pipeline completed **20/20 files in 1,850.234 seconds (30 minutes 50 seconds)**. Saved outputs passed structural checks for normalized 768-dimensional vectors, boxes and original video timestamps; all six stages were reused on cache replay for every file. Timed stage totals were embeddings **984.208 s (53.2%)**, OCR **708.962 s (38.3%)**, captions **61.650 s (3.3%)**, faces **57.287 s**, speech **22.202 s**, and preparation **6.322 s**. Remaining wall time includes orchestration and worker shutdown. OCR and embeddings together occupied approximately **91.5%** of wall time. The first eight-photo group took **190.042 s**, or **23.755 s/photo** as a throughput average; that is not each photo's delivery latency. Results and timing totals are retained in `test_artifacts/qwen08/pipeline/`. Different OCR/model/runtime changes separate this run from historical 2B evidence, so the totals are not a controlled model-only speed comparison.

The original 2B-era corpus and its recovery retries also finished **20/20**, including all six stages, normalized vectors, timestamps and cache replay. That run and retries span decoder/OCR fixes, so their aggregate times are retained as execution evidence rather than a controlled speed comparison. `test_artifacts/corpus20/report.html` includes full results and quality notes for all twenty files.

Earlier downloaded model files occupy approximately **5.1 GiB**, excluding Python environments, llama.cpp runtimes and the separate Ollama model store. The table below preserves earlier 2B and per-stage measurements; it does not describe the active caption configuration.

Hardware: NVIDIA GeForce RTX 3050 Laptop GPU, 4,096 MiB VRAM; 16 logical CPU cores. Face recognition, OCR and embeddings ran on CPU. Qwen and Whisper ran on CUDA, sequentially.

| Model | Actual check | Result | Elapsed time |
| --- | --- | --- | --- |
| antelopev2 SCRFD / ArcFace | Public astronaut portrait, brightness variant, blank image | One face, 512-dimensional signature; variant cosine 0.9991; zero faces on blank | 2.857 s through the stage adapter |
| Qwen3.5-2B Q4_K_M + F16 projector | One portrait and six timestamped copies; thinking disabled | Structured captions returned; six-frame range 0–2.5 s | 11.495 s including server startup and both requests |
| EmbeddingGemma 2 | Image and caption vectors on CPU float32 | 768 dimensions, L2 normalized; matching query ranks above unrelated query | 19.179 s through the stage adapter |
| PP-OCRv5 detector + English / Devanagari recognizers | Rendered English and Hindi images | Recognized `GALLERY TEST 2026` and `भारत में आपका स्वागत है`; overlapping recognizer outputs deduplicated | 50.545 s including both recognizers |
| faster-whisper large-v3-turbo | JFK speech WAV and three seconds of silence, CUDA int8/float16 and VAD | Correct recognizable speech with timestamps; zero utterances for silence | 19.065 s including separate model loads |

GPU memory samples reported **3,711 MiB** peak during Qwen and **2,661 MiB** during Whisper. These are total GPU usage, including other applications, sampled once per second. They do not measure isolated model memory or guarantee that every input will fit. Qwen used 24 GPU layers, one slot and a 4,096-token context. The six-copy request used 1,643 prompt tokens, with no truncation in the server log.

Embedding retrieval checks used `SearchQuery`, without a prefix on image inputs. The astronaut query scored 0.91455 against its matching caption and 0.59802 against an unrelated soup caption. Against the portrait image, the astronaut query scored 0.74465 and the soup query 0.51267. Image/text vector norms were both 1.0. This verifies a small retrieval fixture; it does not establish Android query parity or general retrieval accuracy.

The earlier complete real photo pipeline passed in **55.668 seconds**, including backend-managed 2B Qwen startup and shutdown, faces, OCR, embeddings and image-appropriate speech handling. A second pass reused all six stages. Reconnect planning returned no missing stages and `needs_upload: false`. After stage grouping, the Ollama adapter and thinking benchmark checks, the backend regression suite passed **46 tests**, with one existing dependency deprecation warning. See [backend validation](BACKEND.md) for transport and buffering coverage.

The rebuilt Windows executable passed `--check` and a separate server startup/transport smoke test. Its HTTPS health endpoint reported protocol 3 / schema 2, its authenticated dashboard API reported six ready engines and a 2 GiB buffer, and its HTML contained no manual model installation controls. The test rejected an incorrect TLS fingerprint, verified upload/revocation, and exercised reference-client import/acknowledgment using cached synthetic stages. The source dashboard was also checked in the browser with all six engines ready and no console errors. `test_artifacts/verified-executable.json` retains the evidence. These executable checks do not repeat the entire inference pipeline inside the packaged server.

## Retained evidence

`test_artifacts/verified-{faces,captions,embedding,ocr,speech}.json` contains inference output, timings and GPU samples. `verified-pipeline.json` records the complete pipeline and cache result. `model-smoke-faces.json` includes the blank/self-match checks; `model-smoke-embeddings.json` includes retrieval scores. Stage requests, responses and logs remain in `verify-*/`. Download manifests include source URLs, pinned revisions, byte counts and SHA-256 values.

| Asset | Pinned upstream revision |
| --- | --- |
| antelopev2 | `immich-app/antelopev2@51ca7e153bccebdbae224779e23c9c243e2fec85` |
| Qwen weights / projector | `unsloth/Qwen3.5-2B-GGUF@f6d5376be1edb4d416d56da11e5397a961aca8ae` |
| EmbeddingGemma 2 | `google/embeddinggemma-2@f9972ac22e696a105c482202646979e33e4b5a1e` |
| Whisper turbo | `dropbox-dash/faster-whisper-large-v3-turbo@0a363e9161cbc7ed1431c9597a8ceaf0c4f78fcf` |
| PP-OCRv5 detector | `PaddlePaddle/PP-OCRv5_server_det@ca867c897ecbca8873081573a802ad70d499cb94` |
| English recognizer | `PaddlePaddle/en_PP-OCRv5_mobile_rec@267c36e24c331595590fe7bd72bde2436fd286f2` |
| Devanagari recognizer | `PaddlePaddle/devanagari_PP-OCRv5_mobile_rec@99dcce6d196bd4aaf268c7a5c72c3cc9f3ea4932` |
| llama.cpp Windows CPU / CUDA runtime | `b13043`, CUDA 12.4 build |

## Limits of this validation

These checks execute real inference but are not an accuracy benchmark. Repeated still frames verify Qwen's multi-image input and timestamped output; they do not validate motion understanding or brief-action recall. Hindi/Hinglish speech, a large face identity dataset, long clips, diverse documents, physical Android sync and Android offline search parity remain untested. Face weights remain external to the executable under their upstream license.

The setup fixes discovered here were a separate Paddle environment, Torchvision for EmbeddingGemma's processor, explicit float32 CPU inference, the Whisper `requests` dependency, and Windows CUDA DLL discovery through both PATH and Python DLL directories. The active Ollama model is explicitly unloaded between GPU stages; the older managed llama.cpp mode terminates its owned server.
