# Validation Reports

This directory consolidates the PC backend, model, acceleration, media scheduling, and identity sync validation reports.

- [ACCELERATION.md](ACCELERATION.md): CUDA/BF16 batched 768D EmbeddingGemma 2, OCR caption gating + MKL-DNN, and thinking-mode comparisons.
- [BACKEND.md](BACKEND.md): Buffer admission/release, resumable chunking, crash recovery, and packaged executable checks.
- [IDENTITY_SYNC.md](IDENTITY_SYNC.md): Versioned startup inventory, 15-reference target, rename/merge/undo/split atomicity.
- [MEDIA_SCHEDULING.md](MEDIA_SCHEDULING.md): 64-photo / 8-video homogeneous scheduling, backpressure prefix sealing, and lossless video segments.
- [MODELS.md](MODELS.md): Pinned upstream model revisions and real inference corpus verification.
