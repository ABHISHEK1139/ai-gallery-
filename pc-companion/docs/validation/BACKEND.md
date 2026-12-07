# Backend integration validation

On this Windows PC, `python -m pytest -q` passes **53 tests** with one Starlette/AnyIO deprecation warning. Tests run against isolated temporary state and simulated phones. The buffer tests use a small byte budget to exercise exact admission/release boundaries without writing gigabytes of fixture data.

The suite covers:

- concurrent paired phones competing for shared reservations, with one rejected before overbooking;
- a partial upload reserving its entire declared file and finishing within that reservation;
- uploading/queuing a later batch while an earlier batch is blocked inside inference;
- capacity remaining charged through ready delivery and a failed cleanup, then releasing after verified acknowledgment cleanup;
- restoration of reservations after ledger reload and reset of stale upload-thread counts;
- recovery from a final-chunk fsync followed by a crash before metadata commit;
- checksum failure and oversized-file rejection;
- locked revoked originals remaining charged across restart until the reaper verifies deletion;
- removal of a paired phone revoking its token immediately while locked originals retain capacity reservations;
- stage cache/provenance, partial recovery, People identities, timestamped outputs, authorization, receipts and library isolation from the earlier backend suite.
- stage-major multi-file execution, partial retry, current authorization and completion callbacks;
- reuse of one actual serving subprocess across two photo-preparation requests, followed by verified process exit;
- Ollama vision requests with thinking disabled, pinned-digest validation, structured output and model unload.
- thinking benchmark stream parsing, time to first answer, incomplete output detection and summary generation.
- conservative OCR gate coverage and missing-value fallbacks;
- embedding modality batching, exact-frame reuse, 256D re-normalization and original timestamp retention;
- simulated CUDA out-of-memory batch shrinking without dropped vectors;
- successful separate commits and per-file retries after a combined embedding failure;
- acceleration settings validation and dimension-specific handshake profiles.

`python -m scripts.verify_executable` starts the rebuilt executable on isolated ports with disposable state. It verifies the dashboard and protocol 3/schema 2 HTTPS service, six configured engines, the 2,147,483,648-byte buffer, absence of manual model installation controls, rejection of an incorrect certificate pin, authenticated upload and revocation, and the reference client's durable delta save/acknowledgment. Its delivery fixture uses synthetic cached stage records to test transport independently of model inference. Evidence is retained in `test_artifacts/verified-executable.json` and `executable-startup.log`.

The live source dashboard has been checked in the in-app browser with six ready engines and the new capacity display, with no console errors. `docs/api/generated/` contains exported phone and PC OpenAPI inventories; JSON body semantics and the phone's scheduling/import responsibilities are described in the [protocol guide](../api/PROTOCOL.md).

All ten downloaded videos have also been checked through real media preparation for ordered original-timeline timestamps. Four AVI clips use FFmpeg's best-effort presentation timestamps after OpenCV reports a backward timestamp. Per-clip decoding evidence is in `test_artifacts/corpus20/verified-video-decode.json`. Model inference evidence is recorded separately from the simulated network checks.

These checks establish backend behavior on this PC. The Android developer still needs to implement or verify concurrent upload/import, transactional result import and offline query parity on a physical phone. Buffering limits media staged on disk and reduces transfer-related gaps; it cannot guarantee uninterrupted inference when the phone or Wi-Fi cannot supply enough work.

The configured caption model is now `qwen3.5:0.8b`. Its separate real caption benchmark completed all ten images and ten videos; native runtime counters and outputs are retained in `test_artifacts/qwen08/captions/`. Manual quality notes include both matches and hallucinations. `scripts.benchmark_grouped_pipeline --mode pipeline` runs all six stages with independent checkpoints in a separate store; `--verify-results` checks vector shape/normalization, boxes, original video timestamps and reuse of all six stages. These are execution and recovery checks, not a labeled model-accuracy benchmark.

The grouped full pipeline and saved-output verification both passed **20/20**. The measured run took **1,850.234 seconds**, with OCR and embeddings accounting for approximately **91.5%** of wall time. Every file reused all six stages on replay. Evidence is retained in `test_artifacts/qwen08/pipeline/summary.json`, per-file `validation` fields and `stage-timing.json`. The rebuilt executable separately passed HTTPS transport verification and its packaged `--check` diagnostics.

The newer CUDA/BF16 embedding and OCR-gating measurements are recorded in [acceleration validation](ACCELERATION.md). The first complete eight-photo group in the experimental 256D run took **67.054 seconds**, including startup. Historical CPU evidence above is retained separately. The active configuration has since returned to full **768D** vectors as requested; the handshake declares 768D and the original embedding profile.

The complete accelerated run passed **20/20 in 789.952 seconds** with structural validation and all-six-stage cache replay. It used the experimental 256D setting captured in its own `settings.json`. Every one of the earlier 43 OCR regions retained matching text and an overlapping box at its original timestamp. The active 768D executable separately passed transport validation with the original embedding profile, six ready engines and verified buffer release. This is execution and prediction-consistency evidence, not general accuracy or physical-phone acceptance.

Full **768D** embeddings were then regenerated for **20/20 files in 111.001 seconds**, reusing all upstream checkpoints. Each result passed normalized-vector, box and original-timestamp validation and reused all six stages on replay. This elapsed time measures the embedding upgrade and frame recreation, not a fresh full pipeline. Evidence is retained in `test_artifacts/accelerated-pipeline-768/summary.json`, per-file validation fields and `report.html`.
