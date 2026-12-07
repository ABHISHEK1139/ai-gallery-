# PC backend handoff to Android

The PC performs inference. Android owns originals, person names/corrections, durable import and offline search. This is the PC contract for protocol **3**, result schema **2**. Physical-phone integration is a separate acceptance step; the backend tests use a simulated phone.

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
| `POST /sync/revoke-items` | `{"batch_id":"...","file_hashes":[...]}`. Excludes the hashes and known source segments across this paired library. |
| `POST /sync/upload-drafts` | Binary chunk body with headers documented below. Only missing inputs require upload. |
| `POST /sync/upload-edits` | Batch-scoped pages of `people_edits`, `note_edits`, and `correction_edits`. Use `batch_id`, zero-based `page_index`, and `page_total`. Replacing a paginated snapshot starts again at page 0. |
| `POST /sync/trigger-upgrade` | `{"batch_id":"batch-unique","media_items":[...]}`. The explicit manifest is authoritative. Missing stages require verified uploads; fully cached entries require no upload. Queues one job and applies staged edits. |
| `GET /sync/status?batch_id=...` | State, progress, error, queue depth. Jobs from all phones execute serially. |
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

`correction_edits` contains the same decision snapshots described in [IDENTITY_SYNC.md](IDENTITY_SYNC.md). Notes are revisioned, file-keyed full snapshots (`file_hash`, `note_revision` and phone note fields); keep their durable contents and search on Android. `page_total` must be 1–10,000 and `page_index` is zero-based. These collections are lists of objects. Send every page successfully before trigger; the server does not treat `page_total` as an atomic all-pages commit barrier. Sending page zero clears the earlier staged pages, so if its reply is lost and you resend page zero, resend the later pages too. Staging alone does not update the identity inventory: edits take effect at trigger. If trigger reports an edit-validation failure, repair and restage all pages before retrying. Prefer the immediate identity endpoint for names needed before reference inference.

Interrupted uploading/abandoned batches normally expire after 24 hours of inactivity; ready unacknowledged batches use a 72-hour expiry. Keep originals and local receipts. A missing expired batch requires a new ID and plan; do not assume a reservation or cached result survives expiry.

Upload headers: `X-Batch-Id`, `X-File-Hash`, `X-Input-Kind` (`original`, `proxy_720p` or negotiated `original_segment`), **`X-Byte-Offset`**, `X-Total-Bytes`, and `X-Payload-Sha256`, with `Content-Type: application/octet-stream`. Segments additionally require `X-Source-File-Hash`. Offset defaults to zero; always send it explicitly for resumed chunks. Chunks are at most 4 MiB. `X-Payload-Sha256` is the SHA-256 of the **whole transferred file**, not an individual chunk. For an original it must equal the original file hash. For a segment both hashes identify the transferred part; `X-Source-File-Hash` identifies the original. For a proxy the file hash continues to identify the original; the payload hash verifies transferred bytes. Preserve the source timeline and display coordinate transform in media metadata. Unexpected offsets/conflicting hashes are rejected; consult the saved upload offsets before resending. Sending offset zero intentionally replaces an existing partial upload.

## Upload ahead while processing

The PC defaults to **2 GiB** of shared temporary media storage. Set `AI_GALLERY_UPLOAD_BUFFER_GIB=1` before starting to use 1 GiB. This is a disk allocation limit, not preallocated RAM, VRAM or a delay before processing. Model weights, derived results, model environments and inference scratch are outside this media buffer. Keep extra disk space for them.

The first chunk reserves the whole file's declared size atomically across every phone. Subsequent chunks of that reserved file can finish when available capacity is zero. A new file that cannot fit returns `429`, `Retry-After: 2`, and `detail.code: upload_buffer_full`; no bytes of that request are written. `413` with `batch_exceeds_buffer` means seal the completed batch and defer its next file. A file larger than capacity returns `413 file_exceeds_buffer`, `retryable: false` and the maximum file size: use verified lossless segments or an explicitly selected proxy. Retrying unchanged network chunks cannot make it fit. `507` with `disk_space_low` means the PC needs free space. Capacity remains reserved through processing and result delivery until acknowledgment and verified cleanup. Locked cleanup files keep their reservations.

Run three independent activities on the phone: upload, queue/status monitoring, and durable result import/acknowledgment. Partition the available list into photos then videos and send homogeneous batches. Start a small first batch immediately (the reference uses at most eight photos or one video). The `media_groups_v1` capability advertises `media_scheduling` with photo/video group sizes, order and byte advice. Defaults are 64 photos and eight videos; the byte advice is up to 256 MiB per photo batch and 1 GiB per video batch on a 2 GiB buffer. These are upper bounds, not fill targets. Queue each available completed batch immediately and keep uploading later batches while earlier ones process. If the first chunk of a later file is rejected while this batch already has completed files, persist the deferred suffix and trigger only the completed prefix; waiting to finish the entire planned batch can deadlock. If the first file cannot fit available capacity, pause only uploading and continue importing/acknowledging ready results. Waiting for the whole gallery to upload before triggering or acknowledging work creates a deadlock.

On the PC, mixed batches are stably partitioned into photos then videos. Models load once per stage per bounded group; embedding tensor batches remain eight locally. Return ordering still follows the input list. `scope: within_batch` means independently queued batches are not coalesced across members or deliveries. Existing explicit `stage_group_items` is a compatibility fallback; `image_group_items` and `video_group_items` override it. No group-fill timer delays available work.

`upload_buffer` is returned by handshake and upload responses; `GET /sync/buffer` refreshes it. It includes `capacity_bytes`, `received_bytes`, `reserved_bytes`, `available_bytes`, `prefetch_low_bytes`, `prefetch_high_bytes`, `recommended_batch_bytes`, and `retry_after_seconds`. At most 16 open batches per phone and 50 globally are allowed; an acknowledgment frees an open-batch slot. Values are snapshots; simultaneous phones may consume capacity before the next upload. Only upload admission is authoritative. Processing remains serial; buffering reduces idle time when transfer can keep up but cannot guarantee zero idle time on a slow or disconnected network.

```mermaid
sequenceDiagram
    participant Phone
    participant PC as PC HTTPS API
    participant Worker as Serial inference worker
    Phone->>PC: Upload and trigger small batch A
    PC->>Worker: Process A immediately
    par Upload ahead
        Phone->>PC: Upload and trigger B, C within buffer
    and Drain results
        Worker->>PC: Save A result and mark ready
        Phone->>PC: Pull A, verify hash, commit to phone database
        Phone->>PC: Acknowledge A digest
        PC-->>Phone: Cleanup verified; buffer capacity released
    end
    PC->>Worker: Process queued B
```

## Results and People

### Oversized original videos

Negotiate `video_segments_v1` before sending segments. Keep the original on the phone. Stream-copy primary video/audio tracks into independently decodable parts, each no larger than the file/batch limits; use the handshake's `oversized_media.segment_target_bytes` (256 MiB on a 2 GiB buffer). Verify the complete ordered encoded packets and decoded video frames against the original before upload. The PC never reassembles the full file. A codec with open-GOP dependencies, an indivisible GOP larger than capacity, or unsupported remuxing must fail explicitly or use a separately approved proxy; do not silently transcode.

Each part has its own `file_hash` and `input_kind: original_segment`. Plan and trigger with an explicit manifest:

```json
{"file_hash":"<sha256-of-part>","media_type":"video","input_kind":"original_segment",
 "video_segment":{"source_file_hash":"<sha256-of-original>","index":0,"count":4,
 "source_start_sec":0.0,"source_end_sec":120.0,"source_audio_start_sec":0.0}}
```

Indices are zero-based. Source start/end times come from original presentation timestamps; audio may start slightly before the first video frame. Do not derive offsets from segment index or assumed FPS. The upload's `X-Source-File-Hash` must match the manifest. Cached provenance includes all mapping fields. Results keep the segment `file_hash` and add `source_file_hash`, `video_segment` and `timeline: original_source`. The PC maps visual and speech times to the source before inference output is stored. Android must **not add the offset again**. Treat `prepare.duration_sec` as the segment's last sampled source time, not the full original duration; the phone owns full original metadata.

Import each part transactionally under its source hash, while keeping `(library, segment hash, stage, provenance)` as the revision key. Namespace local shot/track IDs by segment. Source-level processing is complete only after all expected parts and required stages are imported; a single acknowledged part is insufficient. Acknowledge each part's batch promptly to free capacity. Retain and retry missing/failed parts independently. Excluding a source hash revokes known segment evidence and pending uploads across the library; stop sending remaining parts. Unknown future parts must also be excluded by the phone's consent filter.

The reference splitter verifies pixels and encoded primary A/V packets, not equal model predictions. Independent boundaries can change sampling, scene detection, captions and speech context. No quality-parity claim or physical Android segmentation acceptance is established.

Every media result contains `file_hash`, `stages`, `stage_results`, `provenance`, `errors`, `reused_stages`, `ai_upgraded`, and `all_required_stages_ok`. Stages are `prepare`, `faces`, `captions`, `ocr`, `speech`, and `embedding`. Stage states include `done`, `failed`, and `missing_engine`; completed empty results are valid. Import successful stages independently. Preserve phone-authored content separately from generated output.

The delta envelope has `batch_id`, `schema_version: 2`, `protocol_version: 3`, `embedding_profile`, `available_models`, `items`, `people_updates`, and `result_contract: "pc-stages-v1"`. `items` holds the individual media results described here. A revoked item's hash is omitted. The library ID comes from the authenticated handshake and each media result; it is not a top-level delta field. Stage payloads are nested under `stage_results.<stage>`, and `provenance.<stage>` contains the model/pipeline/input/dependency signature inputs used for cache validity. There are no local scratch paths or face signature vectors in the delivered results.

`people_updates` is an array of cluster summaries (`identity_scope: cluster_summary`). Each entry has `pc_person_id`, optional `person_uuid`/`display_name`, `edit_revision`, `link_revision`, `identity_version`, `status` (`linked` or `needs_review`), `is_hidden`, `rejected_person_uuids`, `observation_count`, and up to three quality-ranked `observations`. A null phone UUID means no single unambiguous cluster-level phone-person link. Individual faces can still have explicit confirmed assignments when a group contains two people. Treat the full People endpoint as a current snapshot; an absent entry in one batch's filtered delta is not a deletion instruction.

With `observation_identity_v1`, each delivered/inventoried face observation adds `person_uuid`, `display_name`, `identity_status`, `identity_basis` (`phone_confirmed`, `pc_group_inferred`, `unresolved`), `person_edit_revision`, `decision_revision`, and `identity_version`. Explicit phone assignments take priority over group inference. A conflicted group's unreviewed faces stay unresolved; physical automatic re-clustering after a split is not implemented. Use `/sync/identity-state?entity=observations` for every authorized observation, rather than treating the three previews as a full face list. Do not overwrite newer phone data with historical batch labels.

Faces use normalized display-oriented boxes (`bbox_norm`) and original `timestamp_sec`, with PC observation IDs and PC People IDs. Signatures are not exported. `appearance_intervals` are sampled presence evidence, split at cuts and gaps. Captions have time ranges, an unresolved `actor_person_uuid`, and `actor_uncertain: true`. Caption text does not establish identity or action authorship. Whisper exports utterance start/end times, language, transcript and an explicit transcript status. Visual results exist independently of speech, including silent videos.

EmbeddingGemma 2 is pinned to `f9972ac22e696a105c482202646979e33e4b5a1e`. The active setup retains full **768-dimensional image/text vectors**, with L2-normalization. The backend also supports optional 256D MRL truncation followed by L2-normalization; it is not active. Handshake fields `embedding_dimensions` and `embedding_normalization` identify the current contract; the optional 256D profile ends in `-mrl256`. Each embedding payload declares its dimensions. Documents use `title: none | text: `; query embeddings must use `SearchQuery` and the same model/preprocessing/dimensions. Partition indexes by profile/dimension; regenerate full vectors from the model if replacing experimental 256D data, because truncation cannot be reversed. Validate Android query parity before enabling cross-device semantic search.

Boxes are `[left, top, right, bottom]` in `[0,1]` after display orientation. Video times are seconds on the original playback timeline; photo times are null. Speech contains `start_sec`, `end_sec`, `transcript`, and `language`. No-audio videos return zero utterances and `transcript_status: silent`; photos return `not_applicable`. Faces export observations with `observation_id`, `pc_person_id`, `bbox_norm`, `timestamp_sec`, `track_id`, `shot_id`, and quality. Embeddings export `vectors` containing `kind`, `start_sec`, `end_sec`, and a `vector` of exactly the declared 256 or 768 dimensions, plus model, revision, dimensions and normalization. The full result also contains `appearance_intervals` and `actor_attribution: unverified`. Captions add `has_readable_text`; when OCR gating is configured, skipped frames are counted with an explicit skip reason. An empty gated OCR result means OCR was skipped, not that a detector proved no text existed.

## Errors, retries and delivery

Errors use FastAPI's `{"detail": ...}` envelope. Detail may be a string or structured object. `400` means malformed metadata; `401` means pair again or correct the token; `403` means wrong ownership or dashboard authorization; `404` means no such batch; `409` means conflicting state, offset, version or receipt; `413` means a size limit; `422` means invalid request headers or checksum failure; `429` means capacity, batch count or rate limit; `500` means batch-level failure; `507` means disk space. Read the message/code before retrying. On transport timeout or `409` offset mismatch, read batch state and resume at the PC's offset. On SHA failure start the file again at zero after checking its digest.

Persist the exact `X-Delta-Sha256` and hash the raw HTTP response bytes before JSON parsing. Import successful stages transactionally and save a local delivery receipt in the same transaction. Only then acknowledge. A partial result is deliverable and can be acknowledged; re-plan failed stages in a new batch. If the PC received an acknowledgment but its reply was lost, repeat it with the same digest. Acknowledgment is distinct from successful inference and from successful file deletion. A cleanup failure returns `cleaned: false`, `cleanup_pending: true`; retry acknowledgment and continue monitoring.

Unknown additive response fields must be ignored. Clients explicitly send `protocol_version: 3`; schema changes require validation before import. Pair exchange and health are public; all `/sync/*` requests require a token. Do not send the localhost dashboard token to the phone or use the admin API for phone sync.

`GET /sync/people` returns current `people_updates`. To confirm a name, send:

```json
{
  "people_edits": [
    {"person_uuid":"phone-person-uuid","edit_revision":1,"display_name":"Mom"}
  ],
  "decisions": [
    {"decision_id":"decision-uuid","edit_revision":1,"observation_id":"pc-observation-id","person_uuid":"phone-person-uuid","confirmed":true,"action":"link"}
  ]
}
```

Post this to `/sync/identity-decisions`. Newer full person snapshots carry renames, `merged_into_uuid`, `is_ignored`, aliases and deletion. Reject links with `action: reject`. Undo a decision with a newer snapshot for the same decision ID and `deleted: true`. Use increasing revisions; replaying an identical revision is idempotent and conflicting content at the same revision is rejected. Duplicate display names never imply identity. Name changes are resolved from current phone records rather than copied from old batch responses.

Handshake capabilities `identity_state_v1` and `observation_identity_v1` identify the startup/per-face additions. `identity_sync.reference_photos_per_person` is **15**; it is a reference-selection target, not a prerequisite for inference. Synchronize phone snapshots/assignments before new inference, then send only missing reference media. Metadata-only rename/merge/split edits do not invalidate visual checkpoints. Follow the complete [identity workflow](IDENTITY_SYNC.md) before implementing phone People synchronization.

`POST /sync/revoke-items` uses `{"batch_id":"...","file_hashes":["..."]}` to revoke authorization for those hashes across the paired library. This clears reusable derived evidence and blocks late writes. Removing a pairing through the developer dashboard revokes the entire library.

## Local developer API

The HTTP admin server binds to loopback on port 8766. Requests require `X-Dashboard-Token`; the browser receives it from its local bootstrap. `/api/settings` reads/saves pipeline settings; `/api/libraries/{member_id}` returns history and People status; `/api/local-jobs` accepts explicit local test paths without changing originals. `/api/jobs/{batch_id}/result` exports a result and `/api/jobs/{batch_id}/clear` clears local-test copies. Open `/docs` for the route list. These developer endpoints are separate from the phone sync API.
