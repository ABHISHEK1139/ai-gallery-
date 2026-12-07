# People, face IDs and reversible identity synchronization

Android owns person UUIDs, names and user-confirmed face membership. The PC owns detected observation IDs and provisional visual groups. They are separate namespaces, scoped to the pairing's `library_id`. Keep their mapping in the phone database; never identify a person by name text, list position or an embedding vector.

## IDs and durable phone records

| Field | Meaning | Changes on rename / merge / split? |
| --- | --- | --- |
| `person_uuid` | Stable phone person record | Keep UUID on rename; retain old UUID as an alias on merge; restore/create a distinct UUID on split |
| `pc_person_id` | PC face group under a face model/provenance | Remains a grouping key; do not replace it with a phone UUID |
| `observation_id` | PC face at a file hash, box, timestamp, orientation and face provenance | Keep as evidence; a new model/detection can create a new observation |
| `decision_id` | Stable phone assignment record, e.g. `assign:<phone-face-uuid>` | Reuse the same ID and increase its revision when moving that face |
| `edit_revision` | Nonnegative integer per person or decision | Increase for every local change, including undo and tombstones |
| `identity_version` | PC monotonic inventory version in this library | Changes when PC identity/observation state changes; used for consistent pagination |

The **768D EmbeddingGemma vector is for semantic search**. Antelope face signatures are a separate model/space and remain private on the PC. This API does not accept phone face embeddings.

## Initial connection and reconnect

1. Load local people, aliases, assignments, tombstones and unacknowledged outbox entries from Room.
2. Query `/sync/identity-state?entity=people&limit=200`. Save `identity_version` and read subsequent pages using `after_id=<next_after_id>&expected_version=<version>` until `next_after_id` is null.
3. With the same expected version, read `entity=decisions` and `entity=observations`.
4. A `409` with `detail.code: identity_state_changed` means the inventory changed during paging. Restart the scan cleanly.
5. Compare each person's/decision's own stored revision. Push newer phone full snapshots in bounded `/sync/identity-decisions` requests (within the 4 MiB JSON limit). Include aliases (`merged_into_uuid`) and deletion tombstones (`deleted: true`).
6. Inspect `applied` receipts (`applied`, `unchanged`, `stale_ignored`) and advance local synced state before starting new inference batches.

## Reference photos: 15 per person

Use up to **15 distinct, clear, correctly assigned photos per person** for an initial reference selection when usable PC observations are missing. Prefer diverse views and avoid adjacent near-identical video frames. Fewer than 15 references never blocks processing.

- If the PC already has the observation, send metadata only via `/sync/identity-decisions` using `observation_id`.
- If the PC has never seen the image, send the person snapshot + confirmed decision selected by `file_hash`, `bbox_norm`, `timestamp_sec`, and `orientation`, then plan/upload that original image normally.

## Renames, merges, undos, and splits

- **Rename**: Send a newer full person snapshot with incremented `edit_revision` and same `person_uuid`. No media re-upload needed.
- **Merge**: Keep canonical survivor `person_uuid`, set `merged_into_uuid` on the alias person at a newer revision, and preserve assignment history. No media re-upload needed when observations remain indexed.
- **Undo merge**: Send a newer person snapshot for the alias with `merged_into_uuid: null`.
- **Split / Reassign**: Create/restore target `person_uuid`, clear obsolete merge aliases, and send newer decision snapshots reusing each moved face's stable `decision_id` (`action: "reassign"`, `confirmed: true`, `observation_id`). Unreviewed faces in a conflicted PC group remain `unresolved` for user review.
- **Reject / Ignore / Delete**: Reject a specific face with `action: "reject"` + `confirmed: true`; undo any decision with `deleted: true` at a newer revision; hide with `is_ignored: true`; delete a person with `deleted: true`; revoke media consent via `/sync/revoke-items`.
