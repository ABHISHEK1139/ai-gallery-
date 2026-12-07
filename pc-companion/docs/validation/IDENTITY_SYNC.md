# Identity startup, merge, undo and split validation

The phone contract remains protocol 3 / schema 2, with additive `identity_state_v1` and `observation_identity_v1` capabilities. The configured reference selection target is **15 distinct photos per person**. Selection and Android database/outbox implementation remain phone work; the backend does not demand fifteen uploads to start processing.

`python -m pytest -q --junitxml=test_artifacts/identity-sync-regression.xml` passed **72 tests**, with one Starlette/AnyIO deprecation warning. Identity checks cover:

- Stable separate PC groups linked to the same canonical phone person, then restored to different people by clearing the alias at a newer revision, across a database reopen.
- Two confirmed phone people inside one PC group: individual assignments remain intact while the cluster summary and unreviewed faces remain unresolved.
- Face-location decisions sent before detection, followed by observation-ID discovery and a metadata-only rename.
- Atomic merge-cycle rejection, conflicting revision rollback, idempotent receipts and stale revision reporting. Edit transactions acquire the write lock before comparing revisions.
- Scoped, authenticated, versioned startup pagination; a changed observation inventory invalidates an older page version. No face signatures appear in the returned inventory.
- Rejected canonical aliases, undo tombstones, deleted aliases and invalid flag/location rejection.

`python -m scripts.verify_executable` passed against the rebuilt Windows executable using pinned HTTPS and disposable state. It verifies the advertised target of 15, real identity endpoint reads/writes, observation assignment, canonical merge, undo, rename, version conflict and omission of signatures. Its face vectors and inference stages are synthetic transport fixtures. This does not measure recognition accuracy or prove physical Android interoperability.

Automatic physical reclustering after a split is not implemented. The phone sends the chosen per-face corrections, keeps them authoritative and reviews unresolved group members. A metadata-only merge/split does not require another photo transfer when its authorized observations remain indexed. Current names/assignments are read from the identity inventory; already-ready batch deliveries remain historical snapshots.

See [the API handoff](../api/README.md) and [identity rules and examples](../api/IDENTITY_SYNC.md).
