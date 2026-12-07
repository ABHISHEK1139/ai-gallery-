# PC backend handoff to Android

The PC performs inference. Android owns originals, person names/corrections, durable import and offline search. This is the shared contract for protocol **3**, result schema **2**, and full **768D L2-normalized EmbeddingGemma 2** vectors.

Start with the [API handoff index](README.md). [IDENTITY_SYNC.md](IDENTITY_SYNC.md) specifies startup reconciliation, **15 reference photos per person**, per-observation names, merge/undo and split rules.

## Connection and ownership

Discover `_aigallery._tcp.local.` or enter the PC address. Sync uses HTTPS on port 8765. Pair through the localhost developer dashboard, then exchange the short-lived PIN at `POST /pair/exchange-pin` with `{"pin":"123456"}`. Retain the returned `pc_id`, `member_id`, `token`, versions and `tls_sha256`. Pin the PC certificate. Subsequent sync requests require `Authorization: Bearer <token>`.

The handshake's `library_id` equals the paired `member_id`. Reuse that pairing for reconnects; adding a different phone profile creates a separate library. PC People IDs are scoped by library and are distinct from Android person UUIDs. Batch IDs must be unique; another pairing cannot resume or read an existing batch.

## Batch sequence

| Method and path | Request / behavior |
| --- | --- |
| `GET /health` | Public liveness, protocol/schema versions and `processing_location: pc_only`. |
| `POST /sync/handshake` | `{"batch_id":"batch-unique","device_id":"phone-id","protocol_version":3}`. Returns capabilities, library ID, state, and upload offsets for same-owner resume. Explicit incompatible protocol returns 409. |
| `POST /sync/plan` | `{"media_items":[{"file_hash":"<64 lowercase hex>","media_type":"image","input_kind":"original"}]}`. Returns `items` with `missing_stages` and `needs_upload`. Successful stages are reused only for matching provenance. |
| `GET /sync/buffer` | Shared disk-buffer capacity, received/reserved/available bytes, batch-size advice and retry interval. Requires the paired bearer token; returns no other phone's identifiers. |
| `GET /sync/identity-state` | Authenticated startup inventory. `entity=people\|decisions\|observations`, `limit=1..500`, `after_id`, optional `expected_version`. Returns `items`, `identity_version`, `next_after_id`; changed snapshot returns 409. Never exports signatures. |
| `GET /sync/people` | Current cluster summaries with up to three annotated preview observations per cluster. |
| `POST /sync/identity-decisions` | Full revisioned `people_edits` and `decisions`; returns `applied` statuses/stored revisions and current People summaries. Names and assignments persist without an image upload. |
| `POST /sync/revoke-items` | `{"file_hashes":[...],"batch_id":"..."}` (`batch_id` is optional). Excludes the hashes and known source segments across this paired library and any active batches immediately, even when no upload batch is currently open (e.g. external deletions). |
| `POST /sync/upload-drafts` | Binary chunk body with headers documented below. Only missing inputs require upload. |
| `POST /sync/upload-edits` | Batch-scoped pages of `people_edits`, `note_edits`, and `correction_edits`. Use `batch_id`, zero-based `page_index`, and `page_total`. Replacing a paginated snapshot starts again at page 0. |
| `POST /sync/trigger-upgrade` | `{"batch_id":"batch-unique","media_items":[...]}`. The explicit manifest is authoritative. Missing stages require verified uploads; fully cached entries require no upload. Queues one job and applies staged edits. |
| `GET /sync/status?batch_id=...` | State, overall `progress`, live `current_stage`, `completed_items`, `total_items`, truthful `stage_progress` (`prepare`, `faces`, `captions`, `ocr`, `speech`, `embedding`), error, queue depth. Jobs from all phones execute serially. |
| `GET /sync/batch-state?batch_id=...` | Resume state and per-file offsets. |
| `GET /sync/pull-delta?batch_id=...` | Returns canonical JSON when ready, with `X-Delta-Sha256` over the exact response bytes. A ready batch can contain partial media results; inspect per-stage states. |
| `POST /sync/ack` | `{"batch_id":"batch-unique","delta_sha256":"<digest>"}` after verified durable phone import. Returns `cleaned` or `cleanup_pending`. Retrying an acknowledgment with the same digest is idempotent. |

The phone may upload while another phone's job runs. Batch states are `uploading`, `queued`, `processing`, `ready`, `failed`, `cleanup_pending`, and `acked`. Persist the batch ID and offsets across reconnects. Do not equate transport completion with inference completion or temporary-file cleanup.

### Request bounds and edit pages

Send JSON objects with `Content-Type: application/json`. JSON requests are limited to **4 MiB**; handshake has a smaller **16 KiB** limit. Batch IDs use 4–64 ASCII letters, digits, `_` or `-`; generate a unique ID and persist it before handshake. Send original and segment hashes as full lowercase SHA-256 hex strings. Read hard file/batch/chunk/count limits from the handshake rather than compiling fixed values into Android. The current maximum manifest/file count is 2,000 and plan requests allow at most 20,000 items, subject to the JSON byte limit too.

For startup identity synchronization, prefer `/sync/identity-decisions`: it applies snapshots immediately and returns per-entity receipts. Person/decision IDs are nonempty strings up to 128 characters; display names are at most 200 characters. Revisions are nonnegative JSON integers, never booleans or wall-clock strings. URL-encode IDs used as query values.

For batch-scoped edits, `/sync/upload-edits` accepts:

```json
{"batch_id":"phone_a91f0c","page_index":0,"page_total":1,
 "people_edits":[{"person_uuid":"person-alice","display_name":"Alice","edit_revision":1}],
 "correction_edits":[],"note_edits":[]}
```

`correction_edits` contains the same decision snapshots described in [IDENTITY_SYNC.md](IDENTITY_SYNC.md). Notes are revisioned, file-keyed full snapshots (`file_hash`, `note_revision` and phone note fields); keep their durable contents and search on Android. `page_total` must be 1–10,000 and `page_index` is zero-based.

Upload headers: `X-Batch-Id`, `X-File-Hash`, `X-Input-Kind` (`original`, `proxy_720p` or negotiated `original_segment`), **`X-Byte-Offset`**, `X-Total-Bytes`, and `X-Payload-Sha256`, with `Content-Type: application/octet-stream`. Segments additionally require `X-Source-File-Hash`. Offset defaults to zero; always send it explicitly for resumed chunks. Chunks are at most 4 MiB. `X-Payload-Sha256` is the SHA-256 of the **whole transferred file**, not an individual chunk. For an original it must equal the original file hash. For a segment both hashes identify the transferred part; `X-Source-File-Hash` identifies the original. For a proxy the file hash continues to identify the original; the payload hash verifies transferred bytes.

## Upload ahead while processing

The PC defaults to **2 GiB** of shared temporary media storage. Set `AI_GALLERY_UPLOAD_BUFFER_GIB=1` before starting to use 1 GiB. The first chunk reserves the whole file's declared size atomically across every phone. Subsequent chunks of that reserved file can finish when available capacity is zero. A new file that cannot fit returns `429`, `Retry-After: 2`, and `detail.code: upload_buffer_full`; no bytes of that request are written. `413` with `batch_exceeds_buffer` means seal the completed batch and defer its next file. A file larger than capacity returns `413 file_exceeds_buffer`, `retryable: false` and the maximum file size. `507` with `disk_space_low` means the PC needs free space.

Run independent coroutines/tasks on the phone: upload-ahead, status polling, and durable result import/acknowledgment. Partition available media into photos then videos and send homogeneous batches. Start a small first batch immediately (up to 8 photos or 1 video), then continue with up to 64 photos (256 MiB) or 8 videos (1 GiB) while draining ready deltas and sending `/sync/ack` concurrently.

## Results and People

Every media result contains `file_hash`, `stages`, `stage_results`, `provenance`, `errors`, `reused_stages`, `ai_upgraded`, and `all_required_stages_ok`. Stages are `prepare`, `faces`, `captions`, `ocr`, `speech`, and `embedding`. Stage states include `done`, `failed`, and `missing_engine`; completed empty results are valid. Import successful stages independently. Preserve phone-authored content separately from generated output.

The delta envelope has `batch_id`, `schema_version: 2`, `protocol_version: 3`, `embedding_profile`, `embedding_dimensions: 768`, `embedding_normalization: "l2"`, `available_models`, `items`, `people_updates`, and `result_contract: "pc-stages-v1"`.

- `stage_results.captions.captions[]`: `{text, start_sec, end_sec, shot_id, has_readable_text}`
- `stage_results.ocr.ocr[]`: `{text, start_sec, end_sec, bbox_norm}`
- `stage_results.speech`: `{utterances: [{transcript, start_sec, end_sec, language}], transcript_status}`
- `stage_results.faces.observations[]` / `item.faces[]`: full per-item face observations with `observation_id`, `pc_person_id`, `bbox_norm`, `timestamp_sec`, `quality`, `person_uuid`, `identity_status`, `identity_basis`
- `item.appearance_intervals[]`: `{pc_person_id, shot_id, track_id, start_sec, end_sec, boundary_precision}`
- `stage_results.embedding`: `{model: "google/embeddinggemma-2", revision: "f9972ac22e696a105c482202646979e33e4b5a1e", dimensions: 768, normalization: "l2", vectors: [{kind: "visual"|"caption"|"speech", start_sec, end_sec, vector: float[768]}]}`
- `people_updates[]`: cluster summaries (`identity_scope: "cluster_summary"`) with up to 3 quality-ranked preview observations. Always read full per-item observations from `item.faces` / `stage_results.faces.observations` or `/sync/identity-state?entity=observations`.

## Errors, retries and delivery

Errors use FastAPI's `{"detail": ...}` envelope (`400`, `401`, `403`, `404`, `409`, `413`, `422`, `429`, `500`, `507`). Persist the exact `X-Delta-Sha256`, verify SHA-256 over raw HTTP response bytes before JSON parsing, commit successful stages atomically in Room, and send `POST /sync/ack` with the exact digest. Retry `cleanup_pending` cleanly.

## Revocation

`POST /sync/revoke-items` accepts `{"file_hashes": [...], "batch_id": "<optional>"}`. When `batch_id` is omitted or not currently open, the PC still revokes all supplied hashes (and any known video segments) across the authenticated library and every open batch for that library, deleting derived tasks, observations, and FTS entries immediately.
