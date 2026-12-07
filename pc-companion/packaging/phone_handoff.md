# AI Gallery phone API handoff

Start with [docs/api/README.md](docs/api/README.md), then read the protocol, identity, and Android implementation guides linked there.

This bundle contains the written API/rules, generated phone and localhost OpenAPI inventories, validation notes, and the reference transport client. It contains no pairing credentials, original media, model weights or Android app implementation.

The protocol is **3**, result schema **2**, active semantic vectors **768D**, and initial reference selection target **15 clear, varied photos per person** when available. Full person snapshots and face-assignment revisions belong to the phone. Existing PC observations support metadata-only rename, merge, undo and split corrections.

The reference client is transport example code. Normal transfers use Python's standard library. Its automatic oversized-video path requires the complete backend checkout and its configured media environment (`scripts.split_video`); that splitter/runtime is not bundled here. Android must implement its own durable import, identity reconciliation, reference selection and segmentation.

The latest backend suite passed 72 tests. The rebuilt executable passed HTTPS startup inventory, merge/undo/rename and transport checks with synthetic fixtures. Physical Android acceptance and recognition accuracy require separate validation. See [identity validation](docs/validation/IDENTITY_SYNC.md).
