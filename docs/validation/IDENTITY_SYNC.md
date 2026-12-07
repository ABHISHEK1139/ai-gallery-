# Identity startup, merge, undo and split validation

Protocol 3 / schema 2 with `identity_state_v1` and `observation_identity_v1`. Reference target: **15 distinct photos per person** (never blocks processing when fewer exist). Covers version-locked paginated startup inventory, 409 restart on mid-scan mutation, metadata-only rename/merge/undo, per-observation split/reassignment in conflicted PC groups, atomic merge-cycle rejection, and omission of raw face signatures.
