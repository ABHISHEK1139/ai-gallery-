# OCR, embeddings and thinking measurements

Measured December 7, 2026 on RTX 3050 Laptop GPU (4 GiB), Windows, 16 logical CPU cores. Active configuration: full **768D L2-normalized** EmbeddingGemma 2 (BF16 CUDA batched, warm 3.599 s for 16 vectors), Ollama `qwen3.5:0.8b` (thinking off, 0.694 s mean), PP-OCRv5 with CPU MKL-DNN, faster-whisper large-v3-turbo, and antelopev2 SCRFD/ArcFace.

| Pass | Time | Vectors |
| --- | ---: | ---: |
| Cold worker and model, 256D (historical) | 16.357 s | 16 |
| Warm model, 256D (historical) | 3.611 s | 16 |
| Warm model, **768D (active)** | 3.599 s | 16 |

768D regeneration completed 20/20 corpus files in 111.001 s reusing all upstream checkpoints, with cosine >= 0.999917 against CPU float32 outputs.
