# Android ↔ PC API handoff

This directory is the developer handoff for protocol **3**, result schema **2**. The PC performs inference. Android owns original media, people UUIDs, names, manual face assignments, import receipts, gallery counts and offline search.

Read these documents in order:

| Document | Contract |
| --- | --- |
| [PROTOCOL.md](PROTOCOL.md) | All phone endpoints, headers, upload admission, result payloads, errors and receipts |
| [IDENTITY_SYNC.md](IDENTITY_SYNC.md) | Startup inventory, **15 reference photos per person**, names, face IDs, merges, undo and splits |
| [PHONE_IMPLEMENTATION.md](PHONE_IMPLEMENTATION.md) | Android jobs, durable state, byte limits, oversized-video segments and import rules |
| [PC_OPERATIONS.md](PC_OPERATIONS.md) | PC settings, models, queue, recovery and developer API |
| [generated/phone.openapi.json](generated/phone.openapi.json) | Generated phone route/query/header inventory |
| [generated/pc.openapi.json](generated/pc.openapi.json) | Generated localhost developer API inventory |

JSON bodies parsed manually by the server are specified in the written contract. OpenAPI alone is insufficient. A reference transport client is provided in [examples/phone_sync_client.py](../../examples/phone_sync_client.py); it demonstrates upload/import durability and is not an Android database implementation.

## Startup sequence

1. Reuse the saved pairing, token and certificate pin. Handshake with protocol 3; verify library ID, capabilities and the **768D** embedding contract.
2. Read the PC's paginated identity inventory once for startup/reconciliation. Recover phone-owned person and assignment revisions from the phone database/outbox and send newer full snapshots through `/sync/identity-decisions`. Wait for those responses before starting new inference batches. The phone initiates this exchange; it does not need to host an HTTP server.
3. Match PC observations to phone face records. For people without sufficient usable PC references, select up to **15 distinct, confirmed photos per person**. Attach assignments by PC observation ID when available; otherwise by source hash, normalized target face rectangle, timestamp and orientation. Upload only media whose plan reports missing stages. Fewer available references must not block processing.
4. Upload/trigger a small homogeneous batch immediately. Continue bounded photo/video batches while importing and acknowledging earlier batches concurrently. Honor 64-photo/eight-video grouping and per-type byte advice; do not wait for groups or the 2 GiB buffer to fill.
5. Import successful stages transactionally, preserve manual assignments and names, save the exact delivery digest, then acknowledge. At person/assignment edits, send metadata updates promptly; they do not require another image upload when the supporting observations remain indexed.

## Ownership rules

| Entity | Authority / key | Rule |
| --- | --- | --- |
| Original media | Phone / original SHA-256 | PC upload copies are temporary |
| Person | Phone / `person_uuid` | Name is mutable display data; duplicate names never merge people |
| Face detection | PC / `observation_id` | One face at a box/time in a source; retain its ID across edits |
| PC visual group | PC / `pc_person_id` | A provisional group, distinct from a phone person |
| Face assignment | Phone / stable `decision_id` | Newer full revision replaces the old assignment or tombstones it |
| Merge | Phone / alias person snapshot | Keep old UUID, set `merged_into_uuid`; preserve assignment history |
| Split | Phone / per-observation decisions | Clear obsolete aliases and reassign moved faces; never guess the moved set |
| Semantic vector | Matching model/profile / 768D | Different from the private face-recognition signature |
| Delivery | Batch + exact delta digest | Acknowledge only after durable import; cleanup frees reservations |

The phone must implement its outbox, reference selection, Room import, merge/split UI and original/segment mapping. These backend documents and simulated-client tests do not establish physical Android interoperability or recognition accuracy.
