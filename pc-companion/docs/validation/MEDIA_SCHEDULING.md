# Separate photo/video scheduling and oversized sources

The backend partitions each batch into photos then videos, preserving original return ordering, per-file checkpoints and paired-library isolation. Default group sizes are 64 photos and eight videos. Models load once per stage per group. Groups start with the files available; there is no fill timer. Tensor batches remain eight locally and embeddings remain full normalized **768D**. Independent batches retain FIFO delivery and are not coalesced. This scheduling can reduce model loads for larger photo batches, but no new full-corpus wall-time speedup has been measured.

The reference phone client now sends homogeneous batches, starts with a small available group, uploads ahead, and drains durable imports/acknowledgments concurrently. If a new file is rejected after a completed prefix, it persists the unsent suffix and triggers the prefix. Its durable waiting list survives restart without requiring the media paths again. Whole-file reservation and verified-cleanup accounting remain shared across phones.

## Verified behavior

`python -m pytest -q --junitxml=test_artifacts/media-scheduling/regression.xml` passed **64 tests**, with one existing Starlette/AnyIO deprecation warning. The suite includes:

- Stable photo-first execution for interleaved media, original result ordering, independent checkpoint recovery and revocation.
- A 64-photo group uses one set of stage passes rather than eight eight-photo passes; videos stay bounded to eight per group. This checks scheduling, not measured runtime.
- The final photo exceeding a 2 GiB planned batch remains deferred. Separate API tests enforce whole-file reservations, concurrent-phone admission and cleanup-held capacity.
- A declared file of **2 GiB + 1 byte** returns `413 file_exceeds_buffer` before body admission, without reserving bytes.
- A reference uploader encounters real API backpressure under a smaller buffer, seals its completed prefix, keeps acknowledgments running and delivers every photo without deadlock or duplicate processing.
- The reference uploader recovers an oversized source from saved unsent state, automatically splits it, delivers the parts under a smaller buffer and records the source as imported after every part is acknowledged.
- A small synthetic closed-GOP H.264/AAC fixture is split with stream copy. Complete ordered encoded primary A/V packets and decoded RGB video frames match the original, all parts fit their byte budget, and manifest reuse verifies hashes.
- Visual preparation and mocked speech timestamps map to the original source timeline; omitted parts are rejected by the decoded-frame verifier. Segment manifests bind upload source identity, and source revocation covers queued, uploading and indexed parts.

The synthetic fixture is a codec/transport test, not a replacement for the retained 10-image/10-video accuracy/execution corpus. A physical multi-gigabyte transfer and Android MediaExtractor/MediaMuxer implementation remain untested. Boundary sampling, scene/caption windows and speech context can differ despite unchanged pixels and encoded packets. Unsupported open-GOP cuts or a single GOP larger than capacity fail explicitly; an analysis proxy requires an explicit choice. The PC never reconstructs the oversized original. Phone temporary space and verification/decode time are additional costs.

The restarted source runtime reports 64/eight grouping, CUDA tensor batches of eight, 768D vectors, six ready engines, an idle queue and an empty 2 GiB buffer in `test_artifacts/verified-runtime.json`. The phone contract and required Android changes are in [PHONE_IMPLEMENTATION.md](../api/PHONE_IMPLEMENTATION.md) and [PROTOCOL.md](../api/PROTOCOL.md).

The rebuilt executable passed `python -m scripts.verify_executable`: pinned HTTPS, mismatch rejection, authorization/revocation, structured oversized-file rejection without reservations, negotiated 64/eight grouping, six cached fixture results delivered in homogeneous batches, segment-to-source mapping, durable acknowledgments and empty-buffer cleanup. This executable delivery check uses synthetic cached stages and does not run or score inference models. Evidence: `test_artifacts/verified-executable.json`.
