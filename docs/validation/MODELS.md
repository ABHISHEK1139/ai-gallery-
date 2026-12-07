# Local model validation

Active production stack:
- **Faces**: `immich-app/antelopev2@51ca7e153bccebdbae224779e23c9c243e2fec85` (SCRFD + ArcFace 512D, private on PC)
- **Captions**: Ollama `qwen3.5:0.8b` Q8_0 (thinking off, structured JSON, 160 max tokens)
- **Embeddings**: `google/embeddinggemma-2@f9972ac22e696a105c482202646979e33e4b5a1e` (full **768D**, L2-normalized, `title: none | text: ` document prefix, `task: search result | query: ` query prefix)
- **OCR**: `PP-OCRv5_server_det` + `en_PP-OCRv5_mobile_rec` + `devanagari_PP-OCRv5_mobile_rec`
- **Speech**: `faster-whisper-large-v3-turbo` (`0a363e9161cbc7ed1431c9597a8ceaf0c4f78fcf`) with Silero VAD
