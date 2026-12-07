# Phone implementation guide

Use [PROTOCOL.md](PROTOCOL.md) as the shared wire contract. Sync is protocol 3 and results use schema 2. The phone owns originals, consent, user labels, correction history, durable imports and offline search. The PC sends derived analysis only. This guide describes required Android work; it does not modify the separate Android app.

Implement the startup/person workflow in [IDENTITY_SYNC.md](IDENTITY_SYNC.md): read the paginated PC inventory, push current full phone snapshots and confirmed face assignments, and select up to **15 varied reference photos per person** when usable PC references are missing. Keep stable per-face assignment IDs and revision history so merges can be undone and faces can move to another person without resending existing media. Cluster summaries are suggestions; explicit observation-level phone corrections take priority.

## Pair and remember the connection

1. Read the PC's QR code or trusted dashboard fingerprint. Discover `_aigallery._tcp.local.` or use an entered LAN address and HTTPS port 8765. Discovery itself is not a trust decision.
2. Pin SHA-256 of the PC certificate's DER bytes **before** sending a PIN or token. A changed certificate requires an explicit trusted re-pair. Do not disable certificate verification without verifying that pin.
3. Call `POST /pair/exchange-pin` with `{"pin":"123456"}`. Save the returned PC ID, member ID, token and certificate fingerprint in protected app storage. PINs expire after ten minutes and are consumed once.
4. Reuse this pairing and persist `batch_id` locally before uploading. Do not create a new profile on every Wi-Fi reconnect.

The current dashboard QR payload contains `pc_id`, `pc_name`, `host`, `port`, `tls_sha256` and a bearer `token`; it authorizes direct connection after the trusted scan. Treat the QR as a credential and do not log or share it. The PIN flow is the alternative shown above. The QR does not contain the PIN or `library_id`; the first handshake returns the library ID. Obtain the trusted certificate fingerprint from the QR or dashboard before sending the PIN.

## Keep the PC supplied with work

Implement independent coroutines/jobs for sending, status monitoring and importing. Use a bounded durable list of pending batch IDs and unsent files. Separate the available media list into photo and video queues; send homogeneous batches, photos first. Negotiate `media_groups_v1` and follow `media_scheduling.image_group_items` (default 64) and `video_group_items` (default eight), together with the per-type byte advice. Start with a small batch (up to eight available photos or one video); subsequent groups can be larger to reduce model loads. These are maximums, never fill targets. Continue uploading while current inference runs. The PC partitions mixed legacy batches too, but independent batches are not coalesced.

```text
uploader:
  load unfinished batch IDs and any committed local receipts
  handshake each interrupted uploading batch; trust server offsets
  plan authorized media in pages (at most 20,000 items and 4 MiB JSON)
  for each small batch:
    handshake with protocol 3; save batch ID
    for each item whose plan says needs_upload:
      send sequential chunks <= max_chunk_bytes using X-Byte-Offset
      on first-chunk 429/413 batch_exceeds_buffer with completed files:
        persist deferred suffix; trigger completed prefix; retry suffix in a new batch
      on first-file buffer 429, pause uploader only; leave importer running
      on timeout, fetch batch-state before retrying
    trigger-upgrade with exactly this batch's media_items
    start uploading the next batch immediately

collector, running concurrently:
  poll pending batches about once per second while connected
  on ready: pull raw delta, hash bytes, validate versions
  in one Room transaction: import successful stage revisions and save receipt
  ack exact digest; retry cleanup_pending / lost replies
  remove local pending batch only after cleaned=true
```

When a new file does not fit the current batch, trigger that already complete batch before creating another one. Use capacity snapshots for scheduling but handle `429` even after an apparently successful capacity check. Never start dozens of partial files concurrently: complete one file before starting another. A first-chunk reservation guarantees its remaining chunks can finish within the disk budget. Keep fewer than 16 open batches for this pairing. With small photos, reaching the batch-slot limit before 1 GiB is normal; the buffer is a maximum, not a minimum to wait for.

For example, with 1.95 GiB already reserved, a 100 MiB next photo stays on the phone until capacity is released. Do not upload a partial photo to use the final few MiB. Persist the deferred file before sealing the current manifest. Continue importing/acknowledging batches to release capacity; otherwise uploading can wait forever for its own batch to free space.

## Videos larger than the whole buffer

`413 file_exceeds_buffer` has `retryable: false`. A 4 GiB original cannot fit a 2 GiB reservation even with 4 MiB network chunks. Negotiate `video_segments_v1`, keep the original on Android, and create independently decodable stream-copy segments targeting `oversized_media.segment_target_bytes` (normally 256 MiB). No re-encoding is performed. Verify primary A/V packet order and decoded video frames against the source before admitting the parts; open-GOP or unsupported container cases must fail explicitly or offer a user-selected proxy. A single GOP that exceeds the budget cannot be split arbitrarily without damage. The phone needs temporary space for the parts; it may reclaim acknowledged parts once their durable import/receipt is saved. The PC stages only admitted parts, and never reconstructs the entire original.

Persist a segment manifest with the original SHA-256, each part SHA-256, zero-based index/count, original source start/end times and separate audio start time. Times must come from presentation timestamps. Use `input_kind: original_segment` and `X-Source-File-Hash` on upload. Send the full segment metadata in both plan and trigger requests as documented in [PROTOCOL.md](PROTOCOL.md). A segment hash identifies a transport/checkpoint unit; it must not create another visible gallery item.

Map returned `source_file_hash` to the original MediaStore item. Store stages with their segment hash and provenance so retries replace the correct part. Returned times are **already on the original timeline**; do not add offsets again. Namespace shot/track IDs by segment. Mark the source fully processed only when all expected parts have every required stage imported. Acknowledge each batch independently so the next parts can fit. On reconnect resume parts/receipts independently. On exclusion stop all outstanding parts and revoke the original hash; the PC expands revocation to known uploaded and indexed parts across the library. Physical Android segmentation and semantic output parity at boundaries still require acceptance testing; equal encoded packets/pixels do not guarantee identical captions or speech context.

## Concrete requests

```http
POST /sync/handshake
Authorization: Bearer <paired-token>
Content-Type: application/json

{"batch_id":"phone_a91f0c","device_id":"stable-install-id","protocol_version":3}
```

```http
POST /sync/upload-drafts
Authorization: Bearer <paired-token>
Content-Type: application/octet-stream
X-Batch-Id: phone_a91f0c
X-File-Hash: <sha256-of-original>
X-Payload-Sha256: <sha256-of-whole-uploaded-file>
X-Input-Kind: original
X-Byte-Offset: 4194304
X-Total-Bytes: 6500000

<next binary bytes>
```

```json
{
  "batch_id": "phone_a91f0c",
  "media_items": [
    {"file_hash":"<sha256-of-original>","media_type":"video","input_kind":"original"}
  ]
}
```

The final JSON above goes to `/sync/trigger-upgrade`. A cached item remains in the manifest even though it required no upload. The manifest is authoritative; uploaded files omitted from it are discarded. A trigger retry for a queued/processing/ready batch does not queue duplicate work.

## Import and display

Key media by original hash and library. Keep each stage's state/provenance independently so an OCR failure cannot erase successful face or caption data. Keep generated fields separate from user-authored labels and notes. An empty completed stage is a valid result. Use `all_required_stages_ok` for complete-upgrade badges; transport success alone cannot enable that badge.

Keep PC People IDs and phone person UUIDs distinct. Confirm an observation link through `/sync/identity-decisions`, with monotonically increasing revisions and unique decision IDs. Renames, merges and ignored states come from current phone person records. Do not name somebody from a caption, duplicate display name or proximity to an action. Keep sampled appearance intervals and uncertain actor fields honest in the UI.

Video boxes use display-oriented normalized coordinates; all times refer to the original video. Proxies must preserve timing and record their transform. Offline semantic search requires the identical embedding model revision, query prompt, dimensions and normalization; measure query/vector parity on Android before enabling it.

## Reconnect, revoke and validate

On network loss keep originals, pending IDs, byte offsets and receipts. Re-handshake to recover PC state. A `404` after TTL expiry requires a new batch and a fresh plan. Excluding media sends `/sync/revoke-items` for that paired library and immediately removes it from future upload plans. Revocation can invalidate an already downloaded delta; re-pull when acknowledgment reports a changed digest.

Use [../../examples/phone_sync_client.py](../../examples/phone_sync_client.py) to exercise the transport from a PC. It pins certificates, resumes offsets, sends homogeneous batches, seals a completed prefix under backpressure, persists deferred work, uploads ahead, saves raw deltas durably, and acknowledges concurrently. When run in the backend media environment, it automatically calls the verified stream-copy splitter for oversized videos. Its JSON files demonstrate transport durability; Android must replace that save operation with its own transactional database import and source/segment stage tracking. Its `completed` list means durably imported/acknowledged, not necessarily successful completion of all inference stages. It is not a substitute for physical-phone acceptance.

For throughput, send a small first batch immediately, then homogeneous multi-file batches within the advertised group and byte limits. On the configured 2 GiB buffer the advice is 256 MiB for photos and 1 GiB for videos; a single file may exceed that advice if it fits the hard file/batch limit. The PC reuses loaded models across files in each stage pass. It starts whatever is available and never waits to fill the group or buffer. Byte limits and complete-file reservations always govern admission.

From the backend root, exchange a PIN with `python -m examples.phone_sync_client --url https://192.168.1.10:8765 --tls-sha256 <trusted-fingerprint> --pin <pin>`. Keep the resulting `phone-sync-state/pairing.json` private. Set `PHONE_SYNC_TOKEN` from that file, then run the same command without `--pin`, adding media paths at the end. Use the media-enabled interpreter for oversized video splitting. Reuse the same state directory to resume from persisted pending IDs, deferred work and server offsets; files need not be listed again. Transport errors stop the example; rerun it to resume.

Acceptance should cover Wi-Fi loss mid-chunk, lost trigger/ack replies, app/PC restart, two isolated phones, a full buffer while results await acknowledgment, the last photo crossing capacity, a >2 GiB source, a non-fitting single GOP, source/segment mapping and source-level revocation, locked cleanup files, a silent video, partial stage failure, revocation during inference and offline search after PC disconnection.
