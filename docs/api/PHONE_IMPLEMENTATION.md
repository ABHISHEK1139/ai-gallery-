# Phone implementation guide

Use [PROTOCOL.md](PROTOCOL.md) as the shared wire contract. Sync is protocol **3**, result schema **2**, and semantic vectors are full **768D L2-normalized EmbeddingGemma 2**. The phone owns originals, consent, user labels, correction history, durable imports and offline search. The PC sends derived analysis only.

Implement the startup/person workflow in [IDENTITY_SYNC.md](IDENTITY_SYNC.md): read the paginated PC inventory, push current full phone snapshots and confirmed face assignments, and select up to **15 varied reference photos per person** when usable PC references are missing. Keep stable per-face assignment IDs and revision history so merges can be undone and faces can move to another person without resending existing media.

## Pair and remember the connection

1. Read the PC's QR code or trusted dashboard fingerprint. Discover `_aigallery._tcp.local.` or use an entered LAN address and HTTPS port 8765.
2. Pin SHA-256 of the PC certificate's DER bytes **before** sending a PIN or token. A changed certificate requires explicit trusted re-pair.
3. Call `POST /pair/exchange-pin` with `{"pin":"123456"}` (or accept direct QR token). Save `pc_id`, `member_id`, `token`, and `tls_sha256`.
4. Reuse this pairing and persist `batch_id` locally before uploading.

## Pipelined upload-ahead and result draining

Run concurrent coroutines for:
1. **Identity reconciliation**: `GET /sync/identity-state` + `POST /sync/identity-decisions` before new inference.
2. **Planning**: `POST /sync/plan` (up to 20,000 items / 4 MiB JSON) so cached PC results trigger without re-upload.
3. **Homogeneous upload-ahead**: Sort photos first, then videos. Send a small first batch (<= 8 photos or 1 video) immediately, then steady-state homogeneous batches up to negotiated `image_group_items` (64) / 256 MiB or `video_group_items` (8) / 1 GiB using 2–4 MiB chunks (`X-Byte-Offset`, `X-Total-Bytes`, `X-Payload-Sha256`). On `429 upload_buffer_full`, honor `Retry-After` while the collector continues draining ready deltas and sending `/sync/ack`.
4. **Concurrent collector**: Poll `/sync/status`, pull ready deltas (`GET /sync/pull-delta`), verify `X-Delta-Sha256` over raw bytes, commit `pc-stages-v1` outputs atomically in one Room transaction (all stage results, multi-vector 768D embeddings, full per-item face observations, `appearance_intervals`, FTS rebuild), and send `POST /sync/ack` to release PC buffer space immediately.

## External deletion and consent revocation

When MediaStore reconciliation detects externally deleted files or an album is excluded, purge local derived metadata and call `POST /sync/revoke-items` with `file_hashes` (with or without an active `batch_id`) so PC derived evidence is purged immediately.
