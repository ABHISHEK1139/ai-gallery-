# AI Gallery — Phone ↔ Home PC Sync & People Identity API Specification (v2.1)

This document is the authoritative contract and rulebook between the **Android AI Gallery app** (owner of originals, canonical People identities, names, aliases, merges, splits, manual locks, and privacy rules) and the **Home PC Companion** (local LAN AI worker running face recognition, scene understanding, OCR, speech transcription, and multimodal embeddings).

---

## 1. Core Ownership & Security Rules

1. **Single Source of Truth**:
   - **Phone owns**: Original photos/videos, canonical `person_uuid`, `display_name`, `relationship`, `is_self`, `aliases`, `edit_revision`, `manual_lock` face corrections, `person_merge_events`, `person_split_events`, `person_rejections` (`cannot_merge_pairs`), Memory Notes, protected manual video captions, and album exclusion permissions.
   - **PC owns**: Derived face embeddings, temporary/local cluster IDs (`pc_person_id`), multi-prototype person centroids, scene descriptions, OCR text, speech utterances, multimodal embeddings (`google/embeddinggemma-2`), and per-stage processing history.
2. **LAN-Only Transport & Pinning**:
   - Every endpoint runs strictly over local-network HTTPS (RFC1918, link-local, IPv6 ULA, `localhost`, `.local`, or single-label LAN host). Public internet hosts and non-LAN DNS resolutions are rejected.
   - Every request after pairing MUST pin the PC's exact leaf X.509 certificate SHA-256 fingerprint (`tls_sha256`). Any fingerprint change halts sync until the user explicitly re-pairs.
   - Every `/sync/*` request MUST include `Authorization: Bearer <device_token>` (obtained via QR code or SAS-verified `POST /pair/exchange-pin`).
   - Every `/sync/pull-delta` response MUST include `X-Delta-Sha256: <64-hex-sha256>` matching the raw UTF-8 response bytes; otherwise the phone aborts commit safely.
3. **Strict Privacy Boundary (Excluded Albums)**:
   - Photos/videos whose only active copy resides in an excluded (or unselected) album MUST NEVER be uploaded, MUST NEVER be included in a person's 15 reference face samples, and MUST NEVER have their Memory Notes or face corrections sent to the PC.
   - When an album is excluded after prior sync, the phone sends `POST /sync/revoke-items` with all newly unauthorized `file_hash`es and marks the album `"cleaned"` once acknowledged.
4. **Conflict Precedence (Phone Always Wins)**:
   - A face with `manual_lock = true` or `review_state = "rejected"` on the phone MUST NEVER be overwritten or re-suggested by any PC delta.
   - A `PersonEntity` with a higher `edit_revision` on the phone MUST NEVER be reverted by the PC.
   - Two `person_uuid`s listed in `person_rejections` (`cannot_merge_pairs`) MUST NEVER be auto-merged by the PC.
   - User-authored video captions (`source = "manual"` or `"legacy_unknown"`) MUST NEVER be deleted when the PC imports speech utterances (`source = "pc_machine"`).

---

## 2. Complete Sync Lifecycle & Endpoint Sequence

```text
Phone (Android)                                           Home PC Companion (LAN HTTPS)
───────────────                                           ─────────────────────────────
  │  0. (First time only) POST /pair/exchange-pin   ───►  Verify 6-digit PIN & SAS cert
  │                                                 ◄───  { pc_id, pc_name, token }
  │
  │  1. POST /sync/handshake                        ───►  Validate protocol v2.1 & models
  │     { device_id, batch_id, protocol_version,          Inspect PC people & cluster DB
  │       embedding_model, embedding_revision }     ◄───  { protocol_version, available_models,
  │                                                         max_file_bytes, max_refs_per_person: 15,
  │                                                         pc_people_inventory: { ... },
  │                                                         needs_people_bootstrap: bool }
  │
  │  2. (If excluded albums pending cleanup)
  │     POST /sync/revoke-items                     ───►  Purge revoked hashes & derived data
  │                                                 ◄───  { revoked_count, cleaned: true }
  │
  │  3. Single Startup Query on Phone DB +
  │     POST /sync/upload-edits (<= 256 KiB/page)   ───►  Apply People directory, pc_person_links,
  │     { sync_mode: "full_bootstrap"|"incremental",       merge_events, split_events,
  │       people_directory, pc_person_links,               face_corrections, person_rejections,
  │       person_reference_faces (<= 15/person),           note_edits. Check which ref file_hashes
  │       merge_events, split_events,                      PC already has face embeddings for.
  │       correction_edits, person_rejections }     ◄───  { accepted: true,
  │                                                         missing_ref_file_hashes: [...] }
  │
  │  4. POST /sync/upload-drafts (512 KiB chunks)   ───►  Store ONLY:
  │     Headers: X-Batch-Id, X-File-Hash,                  (a) missing_ref_file_hashes (new PC only)
  │              X-Byte-Offset, X-Total-Bytes,             (b) new/pending/failed media items
  │              X-Payload-Sha256, X-Input-Kind     ◄───  { bytes_received, complete }
  │
  │  5. POST /sync/trigger-upgrade                  ───►  Queue 4-stage AI pipeline:
  │     { batch_id, media_items, ref_file_hashes,          1) Rebuild centroids for merges/splits
  │       recheck_unlocked_cluster_ids }                   2) Re-check unlocked faces on split groups
  │                                                        3) Run People, Scenes, Text, Subtitles
  │                                                 ◄───  { accepted: true, state: "processing" }
  │
  │  6. GET /sync/status?batch_id=... (poll)        ───►  Report live 4-stage fractions
  │                                                 ◄───  { state, progress, stage_progress: {
  │                                                           people, scenes, text, subtitles } }
  │
  │  7. GET /sync/pull-delta?batch_id=...           ───►  Return signed delta JSON
  │                                                 ◄───  Header: X-Delta-Sha256: <sha256>
  │                                                       { items: [...], people_updates: [...] }
  │
  │  8. Phone commits atomically in 1 Room Tx,
  │     rebuilds FTS, bumps libraryRevision,
  │     then POST /sync/ack                         ───►  Delete temporary batch staging files
  │                                                 ◄───  { cleaned: true }
```

---

## 3. Endpoint-by-Endpoint API Reference

### 3.1 `POST /pair/exchange-pin`
Exchanges a short-lived one-time 6-digit PIN over a SAS-verified pinned TLS connection for a revocable bearer token.
- **Request**: `{ "pin": "482913", "device_id": "and-a1b2c3d4" }`
- **Response `200 OK`**: `{ "pc_id": "pc_9f8e7d6c", "pc_name": "Living Room PC", "token": "<high-entropy-token>" }`
- **Errors**: `401` invalid/expired PIN, `429` rate-limited (5-minute lockout).

### 3.2 `POST /sync/handshake`
Negotiates protocol compatibility, model revisions, limits, and the **PC's current People inventory** so the phone knows whether to run a `full_bootstrap` or an `incremental` People sync.
- **Request**:
  ```json
  {
    "device_id": "and-a1b2c3d4",
    "batch_id": "batch_9b3c1a2e4f50",
    "protocol_version": 2,
    "schema_version": 2,
    "embedding_profile": "embeddinggemma-2-740m-v1",
    "embedding_model": "google/embeddinggemma-2",
    "embedding_revision": "embeddinggemma-2-multimodal-v1",
    "phone_people_count": 42,
    "phone_max_edit_sequence": 128
  }
  ```
- **Response `200 OK`**:
  ```json
  {
    "protocol_version": 2,
    "schema_version": 2,
    "state": "uploading",
    "max_file_bytes": 2147483648,
    "max_refs_per_person": 15,
    "available_models": {
      "people": true,
      "scenes": true,
      "ocr": true,
      "speech": true,
      "embeddings": true
    },
    "needs_people_bootstrap": false,
    "pc_people_inventory": {
      "known_person_revisions": {
        "uuid-mom": 4,
        "uuid-sister": 2
      },
      "known_pc_person_ids": ["pc_p_01", "pc_p_02", "pc_p_05"],
      "last_applied_edit_sequence": 120
    },
    "file_offsets": {}
  }
  ```

### 3.3 `POST /sync/upload-edits` (Startup People Bootstrap, Merges, Splits & Incremental Edits)
Called **once at the start of every sync** before media uploads, chunked into bounded pages (`<= 256 KiB` per page).
- **Phone Query Rule (One-Shot Startup Snapshot)**:
  - The phone queries its Room DB once in bulk (zero per-item loops) to collect:
    1. `people_directory`: All People when `needs_people_bootstrap == true` (or when `pc_people_inventory` is missing a `person_uuid` / has a lower `edit_revision`), OR only `sync_pending == true` people on routine incremental syncs.
    2. `pc_person_links`: Confirmed, rejected, and hidden `(pc_person_id -> person_uuid)` links for this `pc_id`.
    3. `person_reference_faces`: Up to **`max_refs_per_person` (15)** diverse, authorized reference face observations per named person.
    4. `merge_events`: All un-reverted `person_merge_events` with `edit_sequence > pc.last_synced_edit_seq`.
    5. `split_events`: All un-reverted `person_split_events` with `edit_sequence > pc.last_synced_edit_seq`.
    6. `correction_edits`: All `face_corrections` with `edit_sequence > pc.last_synced_edit_seq` scoped strictly to authorized `file_hash`es.
    7. `person_rejections`: All canonical `(person_a_uuid, person_b_uuid)` cannot-merge pairs.
    8. `note_edits`: Memory Notes scoped strictly to authorized `file_hash`es.
- **Request**:
  ```json
  {
    "batch_id": "batch_9b3c1a2e4f50",
    "sync_mode": "full_bootstrap",
    "page_index": 0,
    "page_total": 1,
    "max_refs_per_person": 15,
    "people_edits": [
      {
        "person_uuid": "uuid-mom",
        "edit_revision": 5,
        "display_name": "Mummy",
        "relationship": "mom",
        "is_self": false,
        "aliases_json": "[\"Mummy\",\"Mom\",\"Maa\"]",
        "is_ignored": false,
        "updated_at": "2026-12-07T08:00:00Z"
      }
    ],
    "pc_person_links": [
      {
        "pc_person_id": "pc_p_01",
        "person_uuid": "uuid-mom",
        "link_state": "confirmed",
        "link_revision": 3
      },
      {
        "pc_person_id": "pc_p_02",
        "person_uuid": "uuid-mom",
        "link_state": "confirmed",
        "link_revision": 2
      }
    ],
    "person_reference_faces": [
      {
        "person_uuid": "uuid-mom",
        "references": [
          {
            "file_hash": "sha256_photo_a",
            "segment_time_sec": 0.0,
            "bbox_norm": [0.22, 0.14, 0.56, 0.52],
            "quality_score": 0.96,
            "source_pc_person_id": "pc_p_01",
            "manual_lock": true
          },
          {
            "file_hash": "sha256_photo_b",
            "segment_time_sec": 0.0,
            "bbox_norm": [0.31, 0.18, 0.61, 0.55],
            "quality_score": 0.91,
            "source_pc_person_id": "pc_p_02",
            "manual_lock": false
          }
        ]
      }
    ],
    "merge_events": [
      {
        "merge_event_uuid": "merge-101",
        "target_person_uuid": "uuid-mom",
        "absorbed_person_uuids": ["uuid-mom-dup"],
        "absorbed_pc_person_ids": ["pc_p_01", "pc_p_02"],
        "edit_sequence": 124,
        "created_at": "2026-12-07T07:55:00Z"
      }
    ],
    "split_events": [
      {
        "split_event_uuid": "split-202",
        "source_person_uuid": "uuid-rahul",
        "source_pc_person_id": "pc_p_05",
        "new_person_uuid": "uuid-kabir",
        "moved_faces": [
          {
            "file_hash": "sha256_photo_x",
            "segment_time_sec": 0.0,
            "bbox_norm": [0.15, 0.20, 0.42, 0.58]
          }
        ],
        "recheck_unlocked_faces": true,
        "edit_sequence": 128,
        "created_at": "2026-12-07T07:59:00Z"
      }
    ],
    "correction_edits": [
      {
        "correction_uuid": "corr-301",
        "file_hash": "sha256_photo_x",
        "segment_time_sec": 0.0,
        "bbox_norm_json": "[0.15,0.2,0.42,0.58]",
        "person_uuid": "uuid-kabir",
        "pc_person_id": "pc_p_05",
        "action": "assign",
        "status": "applied",
        "edit_sequence": 128,
        "updated_at": "2026-12-07T07:59:00Z"
      }
    ],
    "person_rejections": [
      { "person_a_uuid": "uuid-kabir", "person_b_uuid": "uuid-rahul" }
    ],
    "note_edits": []
  }
  ```
- **Response `200 OK`**:
  ```json
  {
    "accepted": true,
    "missing_ref_file_hashes": [],
    "clusters_queued_for_recheck": ["pc_p_05"]
  }
  ```
  - **Same PC**: `missing_ref_file_hashes` is empty (`[]`) because the PC already holds face embeddings for `sha256_photo_a` and `sha256_photo_b`. Zero reference photos are re-uploaded!
  - **New / Reset PC**: `missing_ref_file_hashes` lists only the reference hashes the new PC has never seen (up to 15 per person). The phone uploads those hashes in Step 3.4 so the new PC builds high-accuracy multi-prototype centroids before running recognition on new photos.

### 3.4 `POST /sync/upload-drafts`
Resumable `512 KiB` chunk upload for:
1. New/pending/failed media items from `pc_task_history`, AND
2. Any `missing_ref_file_hashes` explicitly requested by the PC in `/sync/upload-edits`.
- **Required Headers**:
  - `X-Batch-Id`, `X-File-Hash` (original SHA-256), `X-Byte-Offset`, `X-Total-Bytes`, `X-Payload-Sha256`, `X-Input-Kind` (`"original" | "proxy_720p"`), optional `X-Upload-Role` (`"media" | "person_reference"`).
- **Mid-Transfer Authorization Rule**: Before every `512 KiB` chunk, the phone re-checks live album exclusion and pairing status. If revoked mid-transfer, the phone immediately stops uploading and calls `POST /sync/revoke-items`.

### 3.5 `POST /sync/revoke-items`
Immediately deletes temporary uploads and derived index records on the PC for excluded albums.
- **Request**: `{ "batch_id": "revoke_...", "file_hashes": ["sha256_1", "sha256_2"] }`
- **Response `200 OK`**: `{ "revoked_count": 2, "cleaned": true }`

### 3.6 `POST /sync/trigger-upgrade`
Starts PC processing for the uploaded batch plus any pending merge/split centroid rebuilds.
- **Request**:
  ```json
  {
    "batch_id": "batch_9b3c1a2e4f50",
    "video_upload_mode": "proxy_720p",
    "edits_preuploaded": true,
    "reference_only_hashes": [],
    "media_items": [
      {
        "file_hash": "sha256_new_1",
        "media_type": "image",
        "input_kind": "original",
        "display_name": "IMG_20261207.jpg",
        "album": "Camera"
      }
    ]
  }
  ```

### 3.7 `GET /sync/status?batch_id=<id>`
Returns live overall and 4-stage PC analysis progress.
- **Response `200 OK`**:
  ```json
  {
    "state": "processing",
    "progress": 0.62,
    "stage_progress": {
      "people": 0.85,
      "scenes": 0.60,
      "text": 0.55,
      "subtitles": 0.40
    }
  }
  ```
- **Disconnect Rule**: If the phone disconnects after transfer completes while `state == "processing"`, the phone surfaces: *"Your PC is processing the received items. Reconnect to collect results."* On reconnect, `/sync/handshake` resumes the same `batch_id` directly into polling/downloading.

### 3.8 `GET /sync/pull-delta?batch_id=<id>`
Downloads verified AI results with mandatory `X-Delta-Sha256` response header.
- **Response `200 OK`**:
  ```json
  {
    "items": [
      {
        "file_hash": "sha256_new_1",
        "input_kind": "original",
        "scene_description": "Two sisters riding a red bicycle along a park path",
        "visual_labels": "bicycle, park, outdoor, red",
        "ocr_text": "",
        "mood_tags": "joyful, sunny",
        "embedding_model": "google/embeddinggemma-2",
        "embedding_revision": "embeddinggemma-2-multimodal-v1",
        "embedding_dims": 256,
        "embedding_b64": "...",
        "stages": {
          "people": "done",
          "scenes": "done",
          "text": "done",
          "embeddings": "done"
        },
        "video_moments": [
          {
            "moment_type": "speech_utterance",
            "start_sec": 45.2,
            "end_sec": 48.0,
            "transcript": "Happy birthday!"
          }
        ]
      }
    ],
    "people_updates": [
      {
        "pc_person_id": "pc_p_01",
        "person_uuid": "uuid-mom",
        "observations": [
          {
            "file_hash": "sha256_new_1",
            "bbox_norm": [0.20, 0.15, 0.45, 0.50],
            "start_sec": 0.0,
            "end_sec": 0.0,
            "confidence": 0.91,
            "quality_score": 0.88,
            "uncertain": false
          }
        ]
      },
      {
        "pc_person_id": "pc_p_0099",
        "person_uuid": null,
        "observations": [
          {
            "file_hash": "sha256_new_2",
            "bbox_norm": [0.30, 0.18, 0.60, 0.62],
            "start_sec": 0.0,
            "end_sec": 0.0,
            "confidence": 0.84,
            "quality_score": 0.82,
            "uncertain": false
          }
        ]
      }
    ]
  }
  ```

### 3.9 `POST /sync/ack`
Confirms atomic phone commit so the PC deletes temporary staged files while retaining its long-term derived People & task index.
- **Request**: `{ "batch_id": "batch_9b3c1a2e4f50", "delta_sha256": "<64-hex>" }`
- **Response `200 OK`**: `{ "cleaned": true }`

---

## 4. Detailed People Identity & Edge-Case Rules

### Rule A — Up to 15 Stratified Reference Faces Per Person
When preparing `person_reference_faces`, the phone selects **up to 15 authorized faces** per non-ignored named person using deterministic stratification:
1. **Authorization filter**: Exclude any face whose media item is `"excluded"` or has zero active non-excluded copies, and exclude any face with `review_state == "rejected"` or `"uncertain"`.
2. **Stratified round-robin across source clusters**: Group eligible faces by `(pc_id, pc_person_id)` (or `"manual"` if no PC cluster). Within each cluster, sort by `manual_lock DESC`, `quality_score DESC`, then `capture_date` spread.
3. **Round-robin pick up to 15**: Take 1 best face from each distinct cluster in turn until reaching 15 (or exhausting faces), avoiding near-duplicate timestamps from the same burst/video second.
- **Why this matters**: If a person was formed by merging `pc_p_01` (indoor) + `pc_p_02` (sunglasses outdoors), the 15 references automatically include high-quality faces from **both** clusters!

### Rule B — New Pictures & Person Naming
- **Known person (high confidence)**: PC matches against multi-prototype centroids built from the person's confirmed faces/references and returns `person_uuid` + `uncertain: false`. Phone links the face directly to that person without prompting the user.
- **Known person (borderline confidence)**: PC returns `suggested_person_uuid` + `uncertain: true`. Phone places the face in **Review uncertain matches**; user's Approve locks (`manual_lock = true`), Reject marks `review_state = "rejected"` so PC never re-suggests it.
- **Unknown person**: PC creates a cluster `pc_person_id` with `person_uuid = null` and sends up to 6 diverse sample observations. Phone creates `PcPersonLinkEntity(link_state = "unnamed")` and shows it in **Needs a name**.
- **Rename stability**: Renaming `"Mom"` → `"Mummy"` keeps the exact same `person_uuid` and bumps `edit_revision`. The PC updates its label without re-clustering or asking the user to re-name.

### Rule C — Merging 2 PC Clusters Into 1 Person on Phone
Suppose PC created `pc_p_01` and `pc_p_02` for the same person and the user merges them on the phone into `uuid-mom`:
1. **Phone DB updates atomically**:
   - Reassigns all faces from source person(s) to target person.
   - Redirects ALL `pc_person_links` (`pc_p_01 -> uuid-mom` AND `pc_p_02 -> uuid-mom`).
   - Inserts a `person_merge_events` record with `target_person_uuid = "uuid-mom"`, `absorbed_person_uuids`, `absorbed_pc_person_ids = ["pc_p_01", "pc_p_02"]`, and monotonic `edit_sequence`.
   - Saves a full Undo snapshot in `person_edit_log`.
2. **Syncing to the SAME PC**:
   - Phone sends `merge_events` + updated `pc_person_links` in `/sync/upload-edits`.
   - Because that PC already has face embeddings stored for both `pc_p_01` and `pc_p_02`, it returns `missing_ref_file_hashes: []` — **NO photos are re-uploaded**!
   - PC merges both embedding pools under `uuid-mom`, builds an expanded multi-prototype centroid, and permanently aliases `pc_p_02 -> uuid-mom`.
3. **Syncing to a NEW / SECOND PC**:
   - New PC responds `needs_people_bootstrap: true` and lists unseen hashes in `missing_ref_file_hashes`.
   - Phone's stratified 15-reference selector supplies diverse samples drawn from **both** `pc_p_01` and `pc_p_02`, so the new PC immediately recognizes both looks!

### Rule D — Splitting / Moving Faces Out of a Mixed Person on Phone
Suppose PC (or an earlier accidental merge) grouped Person A and Person B together under `pc_p_05` / `uuid-rahul`, and later on the phone the user moves misassigned faces to `uuid-kabir` or taps **"These are different people"**:
1. **Phone DB updates atomically**:
   - Marks every moved/reassigned/rejected face `manual_lock = true` and records ordered `face_corrections` (`file_hash`, `segment_time_sec`, `bbox_norm`, `action = "assign" | "unassign" | "reject"`, `person_uuid`).
   - Inserts a canonical `person_rejections` record (`cannot_merge_pair(uuid-kabir, uuid-rahul)`).
   - Inserts a `person_split_events` record (`source_person_uuid`, `source_pc_person_id`, `new_person_uuid`, `moved_faces_json`, `recheck_unlocked_faces = true`, `edit_sequence`).
   - Immediately updates the 15-reference pools on the phone (removing moved faces from `uuid-rahul` and adding them to `uuid-kabir`).
2. **PC Reconciliation**:
   - PC locks every face in `correction_edits` / `moved_faces` as immutable ground truth.
   - PC **rebuilds clean centroids** for `uuid-rahul` (excluding moved/rejected faces) and `uuid-kabir` (from moved + confirmed faces).
   - Because `recheck_unlocked_faces = true`, PC **re-evaluates all remaining unlocked (`manual_lock = false`) faces** from `pc_p_05` / `uuid-rahul` against the clean centroids:
     - Clear matches to `uuid-rahul` remain `uuid-rahul`.
     - Clear matches to `uuid-kabir` move to `uuid-kabir`.
     - Borderline faces return with `uncertain: true` for quick confirmation in **Review uncertain matches**.
   - PC permanently enforces `person_rejections` so the two people are never auto-merged again.
3. **Undo Reversibility**:
   - If the user taps **Undo** on a merge or split before or after sync, the phone marks the event `reverted = true` with a higher `edit_sequence` so the PC cleanly respects the reversal on the next sync.
