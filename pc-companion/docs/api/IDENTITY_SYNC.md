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

Recommended phone tables are `Person`, `FaceObservation`, `FaceAssignment`, `PersonAlias`, `IdentityOutbox`, and `DeliveryReceipt`. Preserve original phone face IDs and the mapping to PC observation IDs. Keep a membership/change history so a mistaken merge can be undone without guessing which faces belonged to each original person.

The **768D EmbeddingGemma vector is for semantic search**. Antelope face signatures are a separate model/space and remain private on the PC. This API does not accept phone face embeddings. An arbitrary Android embedding cannot seed the PC matcher, even when its vector length happens to match.

## Initial connection and reconnect

The phone initiates authenticated HTTPS requests; the PC does not call a phone HTTP server. At handshake, negotiate `identity_state_v1` and `observation_identity_v1`. `identity_sync` advertises the inventory endpoint, current version, phone ownership and `reference_photos_per_person: 15`. This is the requested reference target, not a minimum that blocks work.

At startup:

1. Load local people, aliases, assignments, tombstones and unacknowledged outbox entries from Room.
2. Query `/sync/identity-state?entity=people&limit=200`. Save `identity_version` and read subsequent pages using `after_id=<next_after_id>&expected_version=<version>` until `next_after_id` is null.
3. With the same expected version, read `entity=decisions` and `entity=observations`. Observation pages contain authorized observations and their current identity annotation, but no crops, original bytes or face signatures. They cover all observations; `/sync/people` only includes three quality-ranked examples per group.
4. A `409` with `detail.code: identity_state_changed` means the inventory changed during paging. Restart the scan. Build a temporary local reconciliation view; do not infer phone deletions from missing pages or a failed scan.
5. Compare each person's/decision's **own** stored revision. Push newer phone full snapshots in bounded `/sync/identity-decisions` requests (at most the 4 MiB JSON limit). Include aliases and deletion tombstones. If the PC has a newer revision than the phone, stop overwriting that entity and reconcile its retained snapshot/history; never reset the counter to one.
6. Inspect `applied`: entries report `applied`, `unchanged` or `stale_ignored`, with the stored revision. A conflicting payload at the same revision returns 400 and rolls back the request. Persist acknowledgments in the phone outbox. Names must be applied before new batches are triggered.
7. Plan reference/new media, upload only missing inputs, and import later results. Changes while disconnected stay in the outbox and replay idempotently at reconnect. Between full startup scans, send new edits and import new observations incrementally; an image upload does not require another full identity bootstrap.

Example inventory response:

```json
{"library_id":"member-id","entity":"people","identity_version":42,
 "items":[{"person_uuid":"person-alice","edit_revision":7,"display_name":"Alice",
           "merged_into_uuid":null,"deleted":false}],
 "next_after_id":null}
```

`entity` is `people`, `decisions` or `observations`; `limit` is 1–500 (default 200). `after_id` is the last person UUID, decision ID or observation ID, respectively. Inventory reads include person/decision tombstones and current full snapshots. They expose only the authenticated library. Observation removal/revocation changes the version. The version is a snapshot token, not a replacement for per-entity edit revisions.

## Reference photos: 15 per person

Use **15 distinct, clear, correctly assigned photos per person** for an initial reference selection when available. Prefer a mix of frontal/left/right views, lighting, expressions, glasses and useful age variation. Do not choose fifteen adjacent near-identical video frames. A photo with several people needs the intended person's face rectangle; do not assign every detected face to its reference label.

There is no retraining step and no hard requirement for fifteen photos before processing. One valid reference can work with less coverage; send all available good references if there are fewer than fifteen. This target is a product selection policy, not an accuracy guarantee or a cap on all indexed face signatures. Normal gallery processing can retain additional authorized face evidence.

Reference synchronization uses existing APIs:

- If the PC already has the observation and usable reference, send the person/assignment metadata; no photo upload is needed.
- If the phone knows `observation_id`, use it as the decision selector.
- If the PC has never seen the image, send the person's name and a confirmed assignment selected by `file_hash`, `bbox_norm`, `timestamp_sec` and `orientation`; then plan/upload that original image normally. The mapping becomes effective only when exactly one PC observation matches (IoU at least 0.7, video-time difference at most 0.25 s and matching orientation). Missing/ambiguous matches remain unresolved. Import the resulting PC observation ID and use it for future updates.
- For a photo, `timestamp_sec` is null. For video, it is an original-source playback time. Use normalized display-oriented boxes `[left,top,right,bottom]`. Do not silently crop/re-encode a reference and label its bytes as the original.
- `confirmed: true` means the assignment was confirmed on the phone, including a user-confirmed existing group. An unreviewed automatic phone prediction is not confirmation.

The phone can count distinct usable reference source photos from its confirmed assignments and PC observation inventory, select missing/diverse references up to the target, and call `/sync/plan`. The server does not currently issue an individual per-person reference-photo request or assess fifteen-image diversity. Selection/replacement is Android work. Do not resend fifteen photos on every connection. A revoked/deleted PC reference or a changed face model can require re-upload/relinking after planning.

After merging two lists, the target is **15 useful references for the combined person**, selected from the union where new references are needed; it does not require fifteen fresh uploads from each former list. Retain already indexed evidence from both. After a split into two actual people, each resulting person has its own 15-photo selection target, using its corrected memberships.

Initial assignment before the PC knows the observation ID:

```json
{
  "people_edits":[{"person_uuid":"person-alice","display_name":"Alice","edit_revision":1}],
  "decisions":[{
    "decision_id":"assign:phone-face-001","edit_revision":1,
    "file_hash":"<64-lowercase-hex-original-sha256>",
    "bbox_norm":[0.10,0.12,0.38,0.58],"timestamp_sec":null,"orientation":0,
    "person_uuid":"person-alice","confirmed":true,"action":"link"
  }]
}
```

Post to `/sync/identity-decisions`. Use a real SHA-256 in place of the placeholder. Repeat for selected reference faces in bounded pages, preserving stable decision IDs. Then use the normal media plan/upload/trigger flow.

## A new picture and a new or changed name

The PC matches new face signatures to its authorized references within the same library and face provenance. It never copies an identity from a caption. A sufficiently unambiguous visual group can inherit its one confirmed phone person as a **suggestion**; an ambiguous match creates/remains an unnamed group requiring review. There is no guaranteed automatic recognition.

If the person is already named on the phone, synchronize their UUID/name and confirmed reference assignments before sending the new media. If the person is new, the PC returns an observation/group with `needs_review`; Android creates or selects a phone person and posts the confirmed assignment. The PC retains that name-to-evidence relation for later media and restarts.

Renaming Alice to Alicia sends a newer **full** person snapshot using the same UUID:

```json
{"people_edits":[{"person_uuid":"person-alice","display_name":"Alicia","edit_revision":2,
                  "merged_into_uuid":null,"deleted":false}],"decisions":[]}
```

No photo, embedding or caption rerun is required for a name-only edit. Render names through the phone's current Person table; an older queued/delivered result must never reverse a newer local rename.

## Two PC groups are actually the same person

Keep both `pc_person_id` values and every observation ID. They can map to **one** phone `person_uuid`. Confirm at least one unambiguous supporting observation from each group against that same UUID; supply more of the fifteen varied references where evidence is missing. Existing vectors from both groups stay available. Do not choose one group's photos and delete the other's evidence.

If Android already has two person UUIDs, choose a canonical survivor and retain the other as an alias:

```json
{"people_edits":[
  {"person_uuid":"person-alice","display_name":"Alice","edit_revision":3,"merged_into_uuid":null,"deleted":false},
  {"person_uuid":"person-alias","display_name":"Alice duplicate","edit_revision":4,
   "merged_into_uuid":"person-alice","deleted":false}
],"decisions":[]}
```

Send the canonical target before or in the same request as its aliases. Merge chains are followed; cycles/self-merges are rejected atomically. An alias whose target has not arrived stays unresolved until it exists. Existing assignments to `person-alias` are preserved and resolve to `person-alice`; do not rewrite history or physically destroy PC groups. **No different/new photos from both lists are required just for a merge** if their observations already exist. New references help only when evidence is missing or needs review.

## Undo a mistaken merge of two previously separate people

Restore the alias record with a newer revision and clear `merged_into_uuid`:

```json
{"people_edits":[{"person_uuid":"person-alias","display_name":"Bob","edit_revision":5,
                  "merged_into_uuid":null,"deleted":false}],"decisions":[]}
```

Because old observation assignments were retained under their original UUIDs, they resolve separately again. If the phone previously flattened every assignment to the survivor, it must also send newer decisions moving the selected faces back. Clearing an alias cannot recover membership information that the phone discarded. No image upload is needed when the PC still has these observations.

## One PC group, or one phone person, actually contains two different people

Android creates/restores the second person UUID, chooses exactly which face observations move, and sends a newer snapshot for each affected assignment. Reuse its original `decision_id`; do not create an unrelated competing positive link for the same face.

```json
{
  "people_edits":[
    {"person_uuid":"person-alice","display_name":"Alice","edit_revision":4,"merged_into_uuid":null,"deleted":false},
    {"person_uuid":"person-bob","display_name":"Bob","edit_revision":1,"merged_into_uuid":null,"deleted":false}
  ],
  "decisions":[
    {"decision_id":"assign:phone-face-001","edit_revision":2,"observation_id":"<alice-observation-id>",
     "person_uuid":"person-alice","confirmed":true,"action":"reassign"},
    {"decision_id":"assign:phone-face-002","edit_revision":3,"observation_id":"<bob-observation-id>",
     "person_uuid":"person-bob","confirmed":true,"action":"reassign"}
  ]
}
```

Clear any obsolete merge alias that would still collapse Bob into Alice. Repeat the assignment update for **all moved observations**, in bounded requests; sending one sample is not a command to move an entire unknown subset. Android already owns that chosen membership. If a previous positive link used another decision ID, supersede that record or tombstone it with a newer revision. Two live contradictory assignment records intentionally resolve to review, not arbitrary last-write-wins across different IDs.

The PC now exposes the individual confirmed assignment even when both faces retain one provisional `pc_person_id`. The group summary becomes `person_uuid: null`, `status: needs_review`; each corrected observation still has its own Alice/Bob UUID. Unreviewed faces in that conflicted group remain unresolved. **Physical automatic reclustering of every old/future face after a split is not implemented.** Android must retain its explicit decisions, show/review unresolved faces and send further confirmed assignments. It must not force all members of that PC group back into one person.

Existing observations/signatures make these metadata-only corrections possible; resending photos is unnecessary. Re-upload only when a required observation was never processed, was revoked/expired, no longer matches the detector provenance, or needs a better usable view. Any additional reference selection should include useful photos for each resulting person, with correct per-face IDs/boxes.

## Reading identity output safely

Observation pages and delivered face observations include:

```json
{"observation_id":"<pc-observation>","pc_person_id":"<pc-group>","file_hash":"<source-or-part-hash>",
 "person_uuid":"person-bob","display_name":"Bob","identity_status":"linked",
 "identity_basis":"phone_confirmed","identity_version":48,
 "person_edit_revision":1,"decision_revision":3}
```

Geometry/time/quality fields remain present. `identity_basis` is `phone_confirmed`, `pc_group_inferred` or `unresolved`. A group-inferred link is a suggestion and must not become a manual lock automatically. An unresolved result must not erase a newer explicit phone assignment. Read `people_updates` as cluster summaries, not an instruction to assign all faces indiscriminately. Use inventory observations to obtain every face; the three group examples are only previews.

Identity metadata is resolved at read/processing time; an already-ready batch is a historical delivery. Use the current phone records/outbox as authority and refresh inventory after edits instead of trusting an old display name or inferred group link. Count person pictures on Android by distinct original source media assigned to that person; multiple frames or video parts must not inflate the photo count. Rejection, ignore/hide and deletion have different semantics.

## Reject, ignore, delete and undo

- To reject a wrong identity for an observation, post a confirmed `action: reject` decision with its own stable ID. It blocks that identity (including its current canonical alias target) for that face. It does not choose another identity automatically.
- To undo a decision, send a newer full snapshot with the same `decision_id` and `deleted: true`. Keep the tombstone/revision in the outbox and inventory.
- To ignore/hide a person, send a newer person snapshot with `is_ignored: true`. This changes display behavior; it does not revoke media consent or erase signatures.
- To delete a person record, send `deleted: true` with a newer revision. Existing evidence is not automatically relabeled as somebody else.
- To exclude media or remove consent, call `/sync/revoke-items` and remove it from future reference/upload plans. This removes the affected PC evidence and prevents late writes. Removing the pairing revokes the entire library.

All identity edits are atomic per request, library-scoped and durable across restart. Entity revisions and exact same-revision content determine idempotence. Do not use display-name equality, wall-clock timestamps or response arrival order as a substitute for stable IDs and revisions.
