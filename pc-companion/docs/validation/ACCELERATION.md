# OCR, embeddings and thinking measurements

Measured December 7, 2026 on the RTX 3050 Laptop GPU (4 GiB), Windows, 16 logical CPU cores. The original downloaded ten-image/ten-video corpus is unchanged. All timing evidence is retained under `test_artifacts/`; these are local execution measurements, with manual visual review where stated, rather than a labeled gallery-accuracy benchmark.

## Batched CUDA embeddings

The old first eight-photo group spent **79.220 s** on CPU embeddings, including model/worker loading and individual image/text encode calls. The new adapter batches the same eight images and eight unchanged captions on CUDA:

| Pass | Time | Vectors |
| --- | ---: | ---: |
| Cold worker and model, 256D | 16.357 s | 16 |
| Warm model, 256D | 3.611 s | 16 |
| Warm model, 768D | 3.599 s | 16 |

The warm target of 2–4 seconds was met. Cold startup remains material, so a one-file job cannot be described by the warm batch number. Groups reuse the model, and worker exit releases it before the next GPU stage. Tensor batches default to eight and shrink after CUDA OOM; the combined group retains independent per-file checkpoints and retries files separately after a batch error.

The CUDA environment is `.embedding-gpu-venv`, containing Torch **2.11.0+cu128**, Torchvision **0.26.0+cu128** and compatible setuptools, with the main `.venv` dependencies shared through a `.pth` file. The main CPU Torch environment is preserved. Recreate it with `scripts/setup_embedding_gpu.ps1`. `scripts.configure_local_runtime` only selects it after successful real GPU evidence at the pinned model revision.

EmbeddingGemma 2 supports the suggested modular loading. The old adapter already passed `audio_config: None`, retaining the **440M** text/vision parameters. CUDA now uses **BF16**; FP16 is unsuitable according to the installed model card. The measured peak allocated CUDA memory was **1,517,884,416 bytes**, and sampled total GPU usage peaked at **2,809 MiB**, including other applications and allocator overhead. The quantized-size estimate is not the runtime footprint of this BF16 configuration.

Every output was finite and L2-normalized. The minimum cosine between new 768D CUDA outputs and the corresponding old CPU outputs was **0.999917**. The minimum cosine between 256D output and normalized truncation of the same 768D output was **0.999998**. This checks implementation consistency; it does not establish that truncation preserves every search ranking.

The experimental 256D output reduces float32 vector payload from 3,072 to 1,024 bytes, excluding envelope/index overhead. It reduces vector storage and comparison work; encoding time was essentially unchanged. **The user selected full 768D vectors after this benchmark; 768D is the active configuration and default.** Android queries must use the same model, query prefix, dimensions and normalization, and the phone must partition or migrate experimental indexes. Full vectors must be regenerated from the model if only truncated vectors exist. The handshake now advertises 768D and the original profile. Evidence for both measured sizes remains in `test_artifacts/acceleration/embedding-1796631655436962500/` and `verified-embedding-gpu.json`.

## Preserving quality while improving throughput

Output-preserving optimizations include exact-byte reuse, reuse of loaded workers, removal of unused encoders, transfer/inference overlap and checkpoint replay with matching provenance. Changing model precision or execution backends requires comparing outputs because rounding can affect thresholds. Caption-gated OCR can miss text and MRL truncation can change retrieval rankings; the measurements above do not establish zero quality loss for either.

For conservative text coverage and full vector dimensions, configure `ocr_text_gate: "off"` and `embedding_dimensions: 768` while retaining CUDA batching. The measured warm 768D encode time was essentially identical to 256D. Further candidates are retaining CPU workers between groups, preparing upcoming files while the GPU is occupied, extending exact-frame reuse across files, and tuning CPU threads/crop batch sizes with unchanged models, input resolution and thresholds. These candidates need implementation and measurement before quoting speed gains. Reduced resolution, fewer video samples, approximate frame reuse and weaker detectors are accuracy tradeoffs and have not been introduced by this acceleration work.

## OCR gating and CPU optimization

The adapter already reused the detector and language recognizers across the group, detected once per frame, and skipped recognizers when no polygons existed. It uses `TextDetection` and `TextRecognition` directly; document orientation, unwarping and text-line orientation modules were absent before this change.

Qwen 0.8B now emits `has_readable_text` for each photo or temporal window. With `ocr_text_gate: "caption"`, only an explicit negative covering a frame skips OCR. Missing/unrecognized values, unavailable captions, uncovered times or overlapping positive windows run the detector. Skip decisions are recorded as skipped frames. The gate intentionally asks the model to return true when unsure; it is a heuristic with possible false negatives.

Across the twenty files, **57/155 frames (36.8%)** were skipped. All **43 previously recognized regions** remained in selected frames. This baseline is not text ground truth: previously missed text remains outside the check. Four of the first eight photos skipped OCR. That initial gated pass, before enabling MKL-DNN, took **66.393 s**, compared with the earlier **93.585 s** OCR total. It did not meet the 2–5 second target; startup and CPU detector/recognizer work remain significant, and the gate returned some unnecessary positives. These separate laptop runs are not a controlled microbenchmark.

An isolated CPU **MKL-DNN** check then returned the expected English `GALLERY TEST 2026` and Hindi `भारत में आपका स्वागत है`. It measured **16.100 s** including first-call startup and **3.077 s** for the next fixture. The verified local setup now enables it; the combined corpus run measures its effect alongside gating. Set `ocr_text_gate: "off"` to run detection on every sampled frame, or `ocr_mkldnn: false` for the previous CPU backend. Both settings participate in OCR provenance, and enabled gating also fingerprints its caption dependency.

Evidence: `test_artifacts/acceleration/gating-1796631459858083500/` and `acceleration/ocr-mkldnn/`. The corpus percentage must not be presented as a typical family-library skip rate.

## Combined photo group

The first eight photos completed all six stages with the new configuration in **67.054 seconds**, versus **190.042 seconds** in the prior CPU-embedding run. This is **2.83×** the throughput, or **8.382 s/photo** as a group average including startup. Individual delivery still waits for its stage dependencies and enclosing batch.

| Stage | Earlier group | Accelerated group |
| --- | ---: | ---: |
| OCR | 93.585 s | 29.773 s |
| Embeddings | 79.220 s | 17.710 s |
| Qwen captions | 10.098 s | 12.073 s |
| Faces | 3.530 s | 3.324 s |
| Preparation | 0.546 s | 0.527 s |
| Speech handling | 0.348 s | 0.334 s |

Stage totals exclude worker shutdown and other orchestration. Embedding times are cold model passes, with shared batch time apportioned across files. Qwen's prompt now asks for text presence as well as a description, and OCR uses both gating and MKL-DNN, so this measures the combined configuration rather than isolated causal contributions. The warm embedding target is met; the 2–5 second OCR target and a 2–4 second full pipeline are not established.

## Full accelerated corpus run (experimental 256D)

The combined configuration completed all **20/20 files in 789.952 s (13 min 10 s)**, versus the earlier **1,850.234 s (30 min 50 s)**: **2.34× throughput**, or **57.3% less wall time**. Every file passed structural validation and reused all six checkpoints on replay. This run started with the experimental 256D setting; it does not measure the full pipeline at the subsequently selected 768D setting.

| Stage | Earlier CPU-embedding run | Accelerated run |
| --- | ---: | ---: |
| Embeddings | 984.208 s | 109.590 s |
| OCR | 708.962 s | 341.370 s |
| Faces | 57.287 s | 207.936 s |
| Captions | 61.650 s | 82.901 s |
| Speech | 22.202 s | 26.647 s |
| Preparation | 6.322 s | 8.361 s |

Stages include cold worker/model loading and shared embedding batch-time shares. The face stage was slower in the accelerated run; these laptop runs span different execution conditions and are not controlled per-stage microbenchmarks. The aggregate speedup must not be assigned solely to vector truncation: the warm 256D/768D encoding check showed essentially the same time.

All **155 sampled frame timestamps** matched the previous run. OCR skipped **57 frames**, returned **43 regions**, and retained a matching box (IoU at least 0.7 at the same timestamp) with identical recognized text for every one of the **43 baseline regions**. This compares two sets of predictions rather than labeled text ground truth. There were **210 normalized vectors**. Evidence: `test_artifacts/accelerated-pipeline/{summary,acceleration-summary}.json` and each file's validation. Reproduce the retained-output comparison with `python -m scripts.summarize_acceleration`.

`python -m scripts.reembed_corpus` retains that evidence and regenerates full 768D vectors in `test_artifacts/accelerated-pipeline-768/`, reusing upstream checkpoints and validating six-stage cache replay. Its elapsed time measures re-embedding and frame recreation rather than a fresh full pipeline.

The 768D regeneration completed **20/20 in 111.001 s**, including frame recreation, embedding worker/model startup, structural checks and six-stage cache replay. All upstream checkpoints were reused and every file returned full normalized 768D vectors. The first eight-photo group took **16.815 s** for that upgrade. This is not a fresh full-pipeline measurement. The live source backend and rebuilt executable both advertise **768D** with the original embedding profile; CUDA batching remains enabled and the runtime configurator preserves the selected dimension across restarts.

## Thinking on versus off

Four photos and two six-frame video windows were tested twice per mode, reversing mode order on the second repetition. Both modes used the same inputs, prompt, structured JSON schema, temperature zero, seed 42, context 4,096 and output budget 1,024. Model warm-up was recorded separately. This output budget is deliberately larger than the production 160-token caption limit. Shared image/prompt caching can affect prefill; both orders were included. The installed 0.8B and 2B tags are Q8_0 builds with their digests recorded.

| Model | Thinking | Completed | Mean request time | Mean time to first answer | Mean photo time | Mean video-window time |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 0.8B | Off | 12/12 | 0.694 s | 0.209 s | 0.713 s | 0.658 s |
| 0.8B | On | 12/12 | 3.707 s | 3.215 s | 3.601 s | 3.918 s |
| 2B | Off | 12/12 | 2.331 s | 0.501 s | 2.275 s | 2.443 s |
| 2B | On | 12/12 | 9.513 s | 7.524 s | 5.576 s | 17.385 s |

Thinking slowed the mixed request average by approximately **5.3×** for 0.8B and **4.1×** for 2B. Generated tokens/second stayed similar within each model; thinking generated more tokens before final answer text appeared. Warm-up took **5.751 s** for 0.8B and **8.735 s** for 2B, including approximately **4.703 s** and **6.722 s** of native model loading respectively. A local chat that keeps a model loaded and streams output has different perceived latency from cold whole-gallery processing.

Manual comparison found mixed quality changes. Thinking helped 0.8B recognize that a printed page contained image-processing text, but still misdescribed its presentation. It removed an invented microphone from one street clip while retaining an incorrect pickup-truck label. With 2B it removed an invented skateboard but added a speculative phone interaction; on the bus photo, thinking invented lettering. The later blurred bird window that previously produced a giraffe caption was not in this six-frame comparison. No general accuracy improvement is established. The active production default remains **0.8B with thinking off**.

Final answers, previews, native counters and manual findings are in `test_artifacts/thinking-comparison/1796630907649938600/report.html`. Reasoning text was not retained; counts verify that the toggle took effect.
