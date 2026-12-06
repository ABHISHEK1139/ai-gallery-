# AI Gallery — Bug Audit Report v3 (re-audit after code update)

- **Repository:** `ABHISHEK1139/ai-gallery-` — https://github.com/ABHISHEK1139/ai-gallery-
- **Visibility:** Public. Default branch `main`.
- **Current HEAD:** `b35a85f286be477129f346c45ad2827ace834cd3` — `feat: add legacy bucket ID and model revision tracking`, 6 Dec 2026 15:55 IST, author ABHISHEK KUMAR.
- **Previous audit (v2):** 6 Dec 2026, HEAD `6e8f427d8e2aa6cddcbe9936ada3188ce7c00a9b`, report at `~/workspace/ai-gallery-audit-v2/BUG-REPORT-v2.md` (87 open: 2 Critical, 8 High, 30 Medium, 47 Low).
- **First audit (v1):** 6 Dec 2026, HEAD `16b1e0caef9e11d8f3623fce9c4b72efdb0dafaa`, report at `~/workspace/ai-gallery-audit/BUG-REPORT.md` (106 findings).
- **Audit date (v3):** 6 Dec 2026. Fresh clone at `~/workspace/ai-gallery-audit-v3/` (98 files).
- **Method:** Read-only static review of source code. No code was executed, built, tested, or modified. No fixes, commits, pushes, PRs, or deployments were made (analysis only).
- **Line numbers** are approximate (±~10 lines). Verify by searching for the quoted excerpt.
- **Scope detail files:** `scope-data.md`, `scope-ai.md`, `scope-sync.md` in `~/workspace/ai-gallery-audit-v3/` (full entries, verdict tables, and evidence for each scope).

## What changed since v2

Exactly **1 new commit** since v2 (6 commits → 7 commits):

| Commit | Date | Message |
|---|---|---|
| `b35a85f` | 6 Dec 2026 15:55 IST | feat: add legacy bucket ID and model revision tracking |

The commit changed **29 files (+3,586 / −1,071 lines)**. Headline changes from the diff:
- Model-download integrity work: streaming SHA-256, staged CPU validation before swap, verified sidecar (`.model_verified.json`), `.prev` backup/restore, 20-min overall download timeout, exact-host redirect allowlist, `MODEL_REVISION` tracking — but `PINNED_MODEL_SHA256 = ""` (empty).
- Legacy bucket IDs (`saf_<album>`) for SAF folders, with legacy-aware exclusion lookup and migration of exclusions on ingest.
- `MIGRATION_3_4` (DB version 3 → 4): sync tables re-keyed by `(device_id, pc_id, batch_id)`, `model_revision` on embeddings, segment source, `editSequence` on corrections.
- Backup/restore rewrite: typed `ParsedBackup`, epoch-based correction guard, centroid export, manual-caption restore, `CancellationException` re-thrown.
- `PcSyncClient.kt` hardening: 15-min poll deadline, strict chunk offsets, batch caps (5/member, 50 total), LAN-only DNS guard, bounded batches (250 files / 2 GiB), per-PC serialization, fail-closed album scope.
- `pc-companion/app.py` (+646/−): version-pinned packages (`==`), bounded `_read_json_body`, atomic cert writes, venv bootstrap fail-fast — and `trust_remote_code=True` on all three EmbeddingGemma 2 loads.
- `OnDeviceAnalyzer.kt` (+562/−): running-average face centroid, invalid-descriptor guard, `filesDir` face crops, decode-fail `failed_retryable`/`failed_permanent` states, offline city gazetteer for album-place inference.
- New regression tests (7, all local/Room-level) in `AuditFixesRegressionRobolectricTest.kt`.

The codebase genuinely changed — this is not a re-run on identical code.

## Important scope gap — read before relying on this report

The **app-core + config scope was NOT audited in v3 — for the third audit in a row.** It covers `MainActivity.kt`, `AiGalleryApp.kt`, `GalleryViewModel.kt`, `AndroidManifest.xml`, all Gradle files, `PreferencesRepository.kt`, `SettingsConflictGuard.kt`, `SettingsAndSyncScreens.kt`, `res/xml/file_paths.xml`, `backup_rules.xml`, `data_extraction_rules.xml`, `.github/workflows/build-pc-companion.yml`, `.env.example`, `.gitignore`, `metadata.json`, and the UI screens (`MediaViewerScreen`, `PeopleScreen`, `SearchScreen`, `PhotosScreen`, `AlbumsAndTrashScreen`). The worker assigned to this scope completed but delivered no app-core file or findings (its handoff carried the AI-scope report instead); no `scope-appcore.md` exists. Do not treat this as a complete audit of the repo.

**Consequences:**
- This report covers **3 of 4 scopes**: data layer + domain, AI/search/media/indexing, and sync + PC companion + tests.
- **9 v2-open findings (all Low) were NOT re-checked in v3** because they live in app-core files or were missed by the AI auditor: DATA-NEW-LOW-1 (ViewModel success snackbar on no-op), AI-L9 (share-preview autoplay), AI-L10 (lazy-list keys), AI-L12 (merge target), AI-NEW-L1 (SAF `maxDepth` truncation), AI-NEW-L2 (clip end not clamped), AI-NEW-L3 (model download overall timeout — note: the v3 commit added a 20-min timeout, so this one is likely fixed, but it was not verified), AI-NEW-L4 (dropped place match blocks other places), AI-NEW-L5 (video position poll loop). Their status is UNKNOWN in v3; they are carried forward as still open per v2.
- 2 v2-fixed Low items (AI-L8, AI-L11, both UI files) were also not re-verified in v3.
- No build, test, or lint run was performed. All findings are from reading code only.
- The new-findings list covers what the three scope auditors found in the changed/added code; unchanged code was only re-checked against the v2 findings, not fully re-audited from scratch.

## Summary counts

### v2-open findings re-checked in v3 (78 of 87)

| Verdict | Critical | High | Medium | Low | Total |
|---|---|---|---|---|---|
| FIXED | 0 | 2 | 15 | 11 | **28** |
| STILL PRESENT | 2 | 6 | 15 | 27 | **50** |
| NOT RE-CHECKED | 0 | 0 | 0 | 9 | **9** |
| **Total v2-open** | **2** | **8** | **30** | **47** | **87** |

### New bugs found in v3 (32)

| Severity | Count |
|---|---|
| Critical | 0 |
| High | 2 |
| Medium | 12 |
| Low | 18 |
| **Total new** | **32** |

### Total open bugs in v3 (3 audited scopes): 82

| Severity | v2 still present | New in v3 | Total open |
|---|---|---|---|
| Critical | 2 | 0 | **2** |
| High | 6 | 2 | **8** |
| Medium | 15 | 12 | **27** |
| Low | 27 | 18 | **45** |
| **Total** | **50** | **32** | **82** |

Including the 9 not-re-checked v2 findings (all Low, status unknown, carried as open): **91 open (2 Critical, 8 High, 27 Medium, 54 Low)**.

By scope (open, audited scopes): data layer + domain = 31 (1 Critical, 3 High, 7 Medium, 20 Low); AI/search/media/indexing = 27 (1 Critical, 3 High, 10 Medium, 13 Low); sync + PC companion + tests = 24 (0 Critical, 2 High, 10 Medium, 12 Low).

### Future / latent bugs (new section in v3): 34

Data 12, AI 10, sync 12. (App-core latent bugs unknown — scope not audited.)

### Regressions: 0

No v1 finding that v2 marked FIXED has regressed in v3, across all three audited scopes. Two corrections to the v2 record (see "Regressions" section): v2's prose "Fixed in v2" list uses IDs (DATA-C4, SEC-C3, TEST-H1, TEST-H2) that do not exist in the v1 report, and v2's claim that `PcAutoSyncWorker` leaked a second Room instance was wrong — `GalleryDatabase.create()` is a process-wide singleton.

Headline: commit `b35a85f` was another genuine hardening pass — 28 more v2 bugs fixed (including both v2 Highs AI-NEW-H1 and SYNC-NEW-H1), and both remaining Criticals are now partial fixes rather than untouched. But it introduced 32 new bugs, including 2 new Highs, so the open count in the audited scopes only fell from 87 to 82 — and one of the new Highs (DATA-NEW3-H-1, a migration FK mismatch) can brick the app on upgrade for users with pending sync uploads.

## Top 5 remaining bugs

1. **[SEC-C1] Model download integrity still has no trust anchor (Critical, partial fix)** — `EmbeddingGemmaEngine.kt`. Downloads now stream a SHA-256, validate on CPU before swap, and write a verified sidecar — but `PINNED_MODEL_SHA256 = ""` (empty, so the pin check never fires), the only live anchor is a server-supplied ETag header, and `isModelReady()` trusts the sidecar JSON without ever re-hashing the file.
2. **[DATA-C3] `excludeAlbum(purgeDerivedData=true)` still irreversible (Critical, partial fix)** — `GalleryRepository.kt`. The default is now safe (`purgeDerivedData = false`), but an explicit purge still deletes segments/faces/embeddings/status and clears metadata, and `reincludeAlbum` still only flips the tier — it cannot restore purged data.
3. **[DATA-NEW3-H-1] MIGRATION_3_4 FK mismatch can brick the DB on upgrade (High, new)** — `GalleryDatabase.kt`. `sync_uploads_new` is created with a foreign key to `sync_batches(device_id, pc_id, batch_id)` while `sync_batches` is still the old 2-column-PK table at copy time, so the upload-row copy likely fails with a foreign-key mismatch under Room's FK enforcement — upgrade fails for any user with pending sync uploads. Static analysis only; needs a Room-level migration test to confirm.
4. **[SYNC-NEW3-H1] `trust_remote_code=True` on all EmbeddingGemma 2 loads (High, new)** — `pc-companion/app.py`. Loading the model executes arbitrary Python from the Hugging Face repo as the PC user, with no weight-hash check anywhere in the companion.
5. **[AI-NEW-H2] A null-centroid person can never gain a centroid (High, partial fix)** — `OnDeviceAnalyzer.kt`. The zero-descriptor guard and running-average centroid are fixed, but a person created from a crop-failed first face gets `mobileCentroidJson = null`, and the centroid update only runs on match — a null-centroid person can never match, so it fragments forever.

## Top 5 latent / future bugs

1. **[SYNC-LAT-1] PC cert expiry invalidates every pairing at once (~Dec 2027)** — the 365-day self-signed cert expires (or regenerates on corruption/reinstall); every sync fails with `CertificateMismatch`, auto-sync silently stops, and recovery is manual re-pairing per device. No warning or rotation path exists.
2. **[AI-LAT-1] No model-upgrade path** — when Google ships a new EmbeddingGemma revision, the hardcoded `MODEL_REVISION` rejects the installed model, vector search silently drops to FTS-only, and the user must manually re-download ~485 MB.
3. **[DATA-LAT-5] No migration safety net** — `exportSchema = false`, no fallback, no Room-level migration tests, so a bad migration (see DATA-NEW3-H-1, a live candidate) bricks the app on upgrade with user data locked inside.
4. **[SYNC-LAT-7] Exact model-revision coupling** — the next `MODEL_REVISION` bump invalidates the whole library's vectors at once and forces a full re-upload + re-embed, with no migration path.
5. **[AI-LAT-5] WorkManager 10-minute limit + full-table scans never finish large galleries** — each run reloads the whole pending queue and does a full-table scan per photo; the next run restarts from the top with no checkpoint, so indexing never converges on large libraries.

---

# Verdict tables — all 87 v2-open findings re-checked (78 re-checked, 9 not re-checked)

## Data layer + domain (26 v2-open; 25 re-checked)

| ID | Sev | Verdict | Evidence (current code) |
|---|---|---|---|
| DATA-C3 | Critical | STILL PRESENT (partial) | `excludeAlbum` default now `purgeDerivedData = false`; explicit purge still deletes derived data; `reincludeAlbum` only flips tier |
| DATA-H1 | High | STILL PRESENT | `sessionToken` plaintext in `PairedPcEntity` (`Entities.kt` ~L310) |
| DATA-H2 | High | STILL PRESENT | `faceDescriptorJson` plaintext (`Entities.kt` ~L181) |
| DATA-M6 | Medium | STILL PRESENT (partial) | Centroid now exported/restored; `coverFaceId` still never exported or restored |
| DATA-M11 | Medium | FIXED | `replaceForMedia` now opens its own transaction when not already in one |
| DATA-M14 | Medium | STILL PRESENT | `RelationshipRules.kt` byte-identical to v2 (generic aliases) |
| DATA-NEW-MED-1 | Medium | FIXED | `CancellationException` re-thrown first in `undoEdit`, `previewRestore`, `applyRestore` |
| DATA-NEW-MED-2 | Medium | FIXED | Merge now migrates ref crops before deleting the source person |
| DATA-L1 | Low | STILL PRESENT | `coverFaceId` still has no FK |
| DATA-L2 | Low | STILL PRESENT (partial) | Album cover now ordered; person-cover subquery still has no `ORDER BY` |
| DATA-L3 | Low | STILL PRESENT | Still `exportSchema = false`; `isFts5Supported` defaults `true` |
| DATA-L5 | Low | STILL PRESENT | Album-year still fabricates `YYYY-01-01` |
| DATA-L7 | Low | STILL PRESENT (partial) | Solar boundary quirks still undocumented |
| DATA-NEW-LOW-1 | Low | NOT RE-CHECKED | ViewModel issue — app-core scope, not audited |
| DATA-NEW-LOW-2 | Low | FIXED | Correction guard now compares parsed epoch millis; missing `updated_at` → epoch 0; duplicates/status/rejections validated |
| DATA-NEW-LOW-3 | Low | FIXED | Restore now preserves status (`applied`/`reverted`/`superseded`) |
| DATA-NEW-LOW-4 | Low | STILL PRESENT (partial) | `"reverted"` no longer dead (undo writes tombstones); `"ignore"` still treated exactly like `"unassign"` |
| DATA-NEW-LOW-5 | Low | STILL PRESENT | `isValidCalendarDate` still rejects pre-1990 dates |
| DATA-NEW-LOW-6 | Low | STILL PRESENT | Luminance classifier still unguarded against `Config.HARDWARE` bitmaps |
| DATA-NEW-LOW-7 | Low | STILL PRESENT | `findSimilarTaggedOriginal` still full-table scan + N+1, unordered pick |
| DATA-NEW-LOW-8 | Low | STILL PRESENT | FTS5→FTS4 downgrade still substring-based, never re-probes |
| DATA-NEW-LOW-9 | Low | STILL PRESENT | `upsertEmbeddingRaw` still public, bypasses normalisation |
| DATA-NEW-LOW-10 | Low | FIXED | `insertPerson` on UUID conflict now preserves existing centroid/cover when incoming are null |
| DATA-NEW-LOW-11 | Low | FIXED | Merge now migrates `person_rejections` to the target UUID |
| DATA-NEW-LOW-12 | Low | FIXED | Ref-crop prune now only when the source face row is gone, not on transient ineligibility |
| DATA-NEW-LOW-13 | Low | STILL PRESENT | Failure still signalled only by `0L` / `""` sentinels |

## AI / search / media / indexing (33 v2-open; 25 re-checked)

| ID | Sev | Verdict | Evidence (current code) |
|---|---|---|---|
| SEC-C1 | Critical | STILL PRESENT (partial) | Streaming SHA-256 + staged validation + sidecar exist, but `PINNED_MODEL_SHA256 = ""`; ETag is the only live anchor; `isModelReady()` never re-hashes |
| AI-H4 | High | STILL PRESENT | Descriptor still hand-crafted 72-d gradient+geometry, threshold 0.93; not a learned embedding |
| AI-H8 | High | STILL PRESENT | Cleanup still deletes **any** file in `shared_clips` (idx ≥ 4 or > 24 h) |
| AI-M1 | Medium | FIXED | All embed entry points now wrapped in `withTimeoutOrNull` (15 s) |
| AI-M4 | Medium | FIXED | `ingestSingleUri` decode→analyse now `try/finally` recycle |
| AI-M5 | Medium | STILL PRESENT | Burst/nearby-place still full-table scans per item; unordered `firstOrNull` |
| AI-M6 | Medium | STILL PRESENT | `remainingPending` still `(imported - analyzed)` over the whole queue |
| AI-M8 | Medium | STILL PRESENT (partial) | Vector search now paginated/revision-filtered/Top-K bounded — fixed; FTS caps 150/80 still applied before the active-media filter |
| AI-M10 | Medium | STILL PRESENT (partial) | Conflicting media-type hints now cancel to null — fixed; fuzzy matching still unbounded Levenshtein |
| AI-M11 | Medium | FIXED | `persistTreePermission()` now catches `Exception` |
| AI-M13 | Medium | STILL PRESENT | Second Room instance per run still never closed |
| AI-NEW-H1 | High | FIXED | Redirect allowlist now exact hosts; initial URLs narrowed to pinned paths |
| AI-NEW-H2 | High | STILL PRESENT (partial) | Zero-descriptor guard + running-average centroid added; null-centroid persons can never gain one |
| AI-NEW-M1 | Medium | FIXED | Ref crops now written to `filesDir/face_crops/` |
| AI-NEW-M2 | Medium | STILL PRESENT (partial) | Decode-fail poison loop fixed (`failed_retryable` → `failed_permanent`); per-URI/per-item failures still swallowed silently |
| AI-NEW-M3 | Medium | FIXED | Lookalike threshold raised 0.85 → 0.93, max-similarity pick, valid-descriptor guard |
| AI-NEW-M4 | Medium | FIXED | Album place now only from offline gazetteer whole-word match |
| AI-NEW-M5 | Medium | FIXED | Pause check now an `AtomicBoolean` fed by a preferences Flow collector |
| AI-L1 | Low | FIXED | `closeActiveEngineLocked()` now logs close failures |
| AI-L2 | Low | STILL PRESENT | `awaitResult()` still has no `invokeOnCancellation` |
| AI-L3 | Low | STILL PRESENT | `parseUtcIsoToEpochSec()` still one exact format only |
| AI-L4 | Low | STILL PRESENT | Substring text matching; un-normalised weights; unjustified 0.45 cutoff |
| AI-L5 | Low | STILL PRESENT | Screenshot token still never consumed |
| AI-L6 | Low | STILL PRESENT (partial) | Traversal errors/depth now recorded; list still unbounded; dot-prefixed files still skipped |
| AI-L7 | Low | STILL PRESENT | Export still runs on `Dispatchers.Main` |
| AI-L8 | Low | NOT RE-CHECKED | UI file (MediaViewerScreen) — app-core scope, not audited (was FIXED in v2, not re-verified) |
| AI-L9 | Low | NOT RE-CHECKED | UI file (MediaViewerScreen) — app-core scope, not audited |
| AI-L10 | Low | NOT RE-CHECKED | UI screens — app-core scope, not audited |
| AI-L11 | Low | NOT RE-CHECKED | UI file (voice feedback) — app-core scope, not audited (was FIXED in v2, not re-verified) |
| AI-L12 | Low | NOT RE-CHECKED | UI file (PeopleScreen) — app-core scope, not audited |
| AI-NEW-L1 | Low | NOT RE-CHECKED | SAF `maxDepth` truncation — not re-checked by the AI auditor in v3 |
| AI-NEW-L2 | Low | NOT RE-CHECKED | Clip end not clamped — not re-checked by the AI auditor in v3 |
| AI-NEW-L3 | Low | NOT RE-CHECKED | Model download overall timeout — v3 commit added a 20-min timeout, but not verified; not re-checked |
| AI-NEW-L4 | Low | NOT RE-CHECKED | Dropped place match blocks other places — not re-checked by the AI auditor in v3 |
| AI-NEW-L5 | Low | NOT RE-CHECKED | Video position poll loop — UI file, not re-checked |

## Sync + PC companion + tests (28 v2-open; 28 re-checked)

| ID | Sev | Verdict | Evidence (current code) |
|---|---|---|---|
| SYNC-H4 | High | STILL PRESENT (partial) | Packages now `==`-pinned, still **no hashes** |
| SYNC-M1 | Medium | STILL PRESENT | Still `0.0.0.0` bind + mDNS; no allowlist |
| SYNC-M9 | Medium | FIXED | Delta commit now `opt*` throughout, items capped 5,000, vectors 1–1024 dims, `embedding_dims`/model/revision validated |
| SYNC-M12 | Medium | STILL PRESENT (partial) | `.sh` fixed (version + output checks); `.bat` still has no Python-version check |
| SYNC-M13 | Medium | STILL PRESENT (partial) | Requirements now `==`-pinned; still no hashes / lockfile |
| SYNC-NEW-H1 | High | FIXED | Poll loop now has a 15-min deadline |
| SYNC-NEW-M1 | Medium | STILL PRESENT | `latest_edits.json` still written and never read; delta still hardcodes `"people_updates": []` |
| SYNC-NEW-M2 | Medium | FIXED | Upload now rejects `x_byte_offset != current_size` with 409; `truncate()` removed |
| SYNC-NEW-M3 | Medium | FIXED | Batch caps 5/member, 50 total, 429 when exceeded |
| SYNC-NEW-M4 | Medium | FIXED | Same fix as SYNC-M9 (dims/model/revision validation, caps) |
| SYNC-NEW-M5 | Medium | FIXED | `lanOnlyDns` filters resolved addresses to LAN-only; mDNS `tls_sha256` validated |
| SYNC-NEW-M6 | Medium | STILL PRESENT (partial) | Per-PC 10-min timeout fixed; `IncompatibleVersion`/`CertificateMismatch` still swallowed silently. (v2 DB-leak sub-claim retracted: `GalleryDatabase.create()` is a singleton.) |
| SYNC-NEW-L1 | Low | FIXED | Pre-loop `failed`/`error` check returns the server's error message |
| SYNC-NEW-L2 | Low | FIXED | Probe socket now unconnected + `connect(..., 6000)` after LAN-resolution check |
| SYNC-NEW-L3 | Low | STILL PRESENT | Generator fallback paths byte-identical to v2 |
| SYNC-NEW-L4 | Low | STILL PRESENT | Dashboard `GET /` still unauthenticated; token still in page meta |
| SYNC-NEW-L5 | Low | FIXED | Atomic cert/key writes + corrupt backup as `.corrupt.<ts>` + regeneration |
| SYNC-NEW-L6 | Low | FIXED | Venv creation inside `try`; failure exits with a clear message; post-install import recheck |
| SYNC-NEW-L7 | Low | STILL PRESENT (partial) | Silent full-size fallback fixed; transcode still on `Dispatchers.Main` |
| SYNC-NEW-L8 | Low | FIXED | Bounded `_read_json_body` on all endpoints; no bare `request.json()` remains |
| SYNC-NEW-L9 | Low | STILL PRESENT | SAS still `SHA-256("{cert_sha256}:{pin}")` truncated to 8 hex chars |
| SYNC-L2 | Low | STILL PRESENT (partial) | CSP still `'unsafe-inline'`; no CSP meta; "Copy QR Payload" still copies the full token |
| SYNC-L3 | Low | STILL PRESENT | Still no code signing (`codesign_identity=None`) |
| TEST-M3 | Medium | STILL PRESENT (partial) | Generator tests still substring-only; no AST parse, no diff vs canonical files |
| TEST-M4 | Medium | STILL PRESENT (partial) | New tests all local/Room-level; still no MockWebServer / network / pinning / PIN-exchange / poll-failure test |
| TEST-L1 | Low | STILL PRESENT | `ExampleUnitTest` still only `assertEquals(4, 2 + 2)` |
| TEST-L2 | Low | STILL PRESENT | `ExampleInstrumentedTest` still a package-name tautology |
| TEST-L5 | Low | STILL PRESENT | Hardcoded crop-path assertion still present; all Robolectric classes still `@Config(sdk = [36])` only |

---

# Remaining bugs — full entries

## Critical (2)

### SEC-C1 — Model download: integrity check is now real but has no trust anchor and readiness never re-hashes (partial fix)
- **File:** `app/src/main/java/com/example/ai/EmbeddingGemmaEngine.kt` (~L83–130, ~L160–330, ~L640–700)
- **Category:** Security
- **Fixed in v3:** streaming SHA-256 digest during download; staged CPU `EmbeddingEngine.initialize()` validation of the `.part` file before swap; atomic swap with a `.prev` backup and restore on failure; `isModelReady()` now requires a `.model_verified.json` sidecar with `verified=true`, matching `modelId`/`modelRevision`, exact `sizeBytes`, and a well-formed SHA-256; redirect hosts narrowed to an exact set; 20-min overall download timeout.
- **Remaining:** (1) `const val PINNED_MODEL_SHA256 = ""` — the pinned hash is **empty**, so the `requiredPin` check never fires. The only live integrity anchor is the server-supplied `X-Linked-Etag` / `ETag` header, unauthenticated metadata from the same server serving the bytes. (2) `isModelReady()` trusts the sidecar without re-hashing: it checks `recordedSize == len && isValidSha256Hex(recordedSha)` — format only. A bit-flip, truncation to the same length, or tampering that preserves length (sidecar sits in the same directory) still reports ready, and the file is fed to LiteRT-LM. (3) Initial-URL prefixes still include broad-ish GCS paths (`https://storage.googleapis.com/litert-models/embeddinggemma-2/`, `https://storage.googleapis.com/ai-edge/embeddinggemma-2` — the second has no trailing slash, so it is a prefix match), though far narrower than v2.
- **Fix:** pin the real release SHA-256 in `PINNED_MODEL_SHA256` (and fail closed if it is blank in a release build); re-hash the model file (streaming, cached result) in `isModelReady()` instead of trusting the sidecar, or at least re-verify on engine init; store the sidecar with an HMAC or keep it in a separate protected location.

### DATA-C3 — `excludeAlbum(purgeDerivedData=true)` still irreversible; `reincludeAlbum` cannot restore purged data (partial fix)
- **File:** `app/src/main/java/com/example/data/GalleryRepository.kt` (~L227–321)
- **Category:** Correctness
- **Fixed in v3:** the default flipped to `purgeDerivedData: Boolean = false`, and the docstring now says "Reversible by default … explicit purge still wipes derived rows". With the default path the v2 "new facet" (previously-`pc_hd` items forced back to `pending_pc_sync`) no longer triggers.
- **Remaining:** the purge branch itself is unchanged: `dao.deleteSegmentsForMedia / deleteFacesForMedia / deleteEmbeddingsForMedia / deleteProcessingStatusForMedia` + metadata clearing (~L258–290). `reincludeAlbum` still only does `item.copy(indexTier = "pending_pc_sync", updatedAt = now)` + FTS rebuild (~L302–321). Any caller passing `purgeDerivedData = true` still destroys data irreversibly, and re-inclusion still cannot restore it.
- **Fix:** keep the safe default; make explicit purge show an irreversible-loss warning, or snapshot purged rows before deleting, or retain them until PC re-sync confirms.

## High (8)

### DATA-H1 — PC session token stored in plaintext in Room
- **File:** `app/src/main/java/com/example/data/db/Entities.kt` (~L310) · **Category:** Security
- **Evidence:** `@ColumnInfo(name="session_token") val sessionToken: String` in `PairedPcEntity` — unchanged; no SQLCipher/EncryptedFile anywhere in scope.
- **Fix:** store the token in EncryptedSharedPreferences / Keystore; keep only a non-sensitive identifier in Room.

### DATA-H2 — Biometric face descriptors stored in plaintext
- **File:** `app/src/main/java/com/example/data/db/Entities.kt` (~L181) · **Category:** Security
- **Evidence:** `@ColumnInfo(name="face_descriptor_json") val faceDescriptorJson: String? = null` — unchanged.
- **Fix:** encrypt at rest (SQLCipher or field-level Keystore encryption) or keep descriptors PC-side only.

### AI-H4 — Face "descriptor" is still not a face embedding (partial fix)
- **File:** `app/src/main/java/com/example/ai/OnDeviceAnalyzer.kt` (~L1275–1345, ~L1115–1150) · **Category:** Correctness
- **Evidence:** unchanged from v2 — 72-d luminance-gradient map (64 dims) + 8 landmark-geometry ratios, threshold 0.93 with a 0.04 runner-up margin. Still a hand-crafted heuristic, not a learned discriminative embedding; similar-looking people can still exceed 0.93, and the gradient map is lighting/pose-sensitive. No validation that 0.93 separates identities on real data.
- **Fix:** use a real on-device face-recognition embedding model; until then, require a larger margin, log/measure false-merge rate, and never auto-merge on a single low-quality frame.

### AI-H8 — Export cleanup can still delete in-flight / already-shared clips
- **File:** `app/src/main/java/com/example/media/MediaClipExporter.kt` (~L88–98) · **Category:** Reliability
- **Evidence:** unchanged from v2 (only voice strings changed in this file in v3): cleanup deletes **any** file in `shared_clips`, not just `moment_*.mp4` (`if (idx >= 4 || file.lastModified() < cutoff) file.delete()`). With ≥5 concurrent exports the 5th-oldest in-progress file is deleted mid-write; a clip older than 24 h is deleted even if its `contentUri` was already handed out via a share `Intent`.
- **Fix:** only delete files matching `moment_*.mp4`, only when not currently referenced by an in-flight export or an outstanding share; track active exports in a set.

### AI-NEW-H2 — Person centroid: write-once fixed, but a null centroid can never be repaired (partial fix)
- **File:** `app/src/main/java/com/example/ai/OnDeviceAnalyzer.kt` (~L963–985, ~L1028–1045, ~L1073–1115) · **Category:** Correctness
- **Fixed in v3:** `computeCompactFaceDescriptor` now returns `FloatArray(0)` (not an all-zero 72-d vector) when the crop fails; `isValidFaceDescriptor()` rejects empty/non-finite/all-near-zero vectors; new persons store a null centroid, never a zero vector; `findBestMatchingPerson` skips invalid centroids; `updatePersonCentroidRunningAverage()` recomputes the centroid as the L2-normalised mean of all the person's valid stored face descriptors after each match.
- **Remaining:** a person created from a crop-failed first face gets `mobileCentroidJson = null`, and the centroid update only runs when `matchedPerson != null` — but a null-centroid person can never match (the matcher `continue`s on an invalid centroid), so its centroid is **never** repaired. Every later valid face of that person creates yet another new person instead of joining it. The fragmentation mechanism survives, now via a null centroid instead of a zero vector.
- **Fix:** when a face is assigned to a person whose centroid is null/invalid, seed the centroid from that face's valid descriptor (or recompute from all its faces) instead of only updating on match; backfill null centroids opportunistically during analysis.

### SYNC-H4 — Auto `pip install` of unpinned packages, no hash verification (partial fix)
- **File:** `pc-companion/app.py` (~L55–63 `CORE_PACKAGES`, ~L94–95 bootstrap, ~L602 installer) · **Category:** Security (supply chain)
- **Evidence:** versions are now pinned — `CORE_PACKAGES = ["fastapi==0.115.6", "uvicorn[standard]==0.34.0", "cryptography==44.0.0", "pillow==11.0.0", "numpy==2.1.3", "zeroconf==0.136.2", "qrcode==8.0"]` and installer specs likewise — but there is still **no `--require-hashes` and no hash anywhere**. The first-run bootstrap still auto-installs with no user confirmation.
- **Fix:** `pip-compile --generate-hashes`, install with `--require-hashes` in both paths, and require explicit confirmation naming exact versions before any install.

### DATA-NEW3-H-1 — MIGRATION_3_4 `sync_uploads` table rebuild references the wrong parent table; upgrade likely fails for any user with pending sync uploads (new)
- **File:** `app/src/main/java/com/example/data/db/GalleryDatabase.kt` (~L107–160, `MIGRATION_3_4`) · **Category:** Correctness
- **Evidence:** `sync_uploads_new` is created with `FOREIGN KEY(device_id, pc_id, batch_id) REFERENCES sync_batches(device_id, pc_id, batch_id)` — but at creation/copy time `sync_batches` is still the **old v3 table**, whose primary key is only `(device_id, batch_id)` (no `pc_id` column). The migration then does `INSERT INTO sync_uploads_new (…) SELECT … FROM sync_uploads`. With foreign-key enforcement on (Room enables FK constraints, and migrations run after `onConfigure`), that INSERT must fail with `foreign key mismatch - 'sync_uploads_new' referencing 'sync_batches'`, because the parent has no unique index on `(device_id, pc_id, batch_id)`. The migration then aborts, Room cannot open the database, and the app is unusable after the upgrade for every user with ≥1 row in `sync_uploads`. (Users with zero upload rows migrate fine, which is why this can slip through testing.)
- **Why it was not caught:** the in-repo migration test seeds a `sync_batches` row but **no `sync_uploads` rows at all**, so the FK-sensitive copy copies zero rows; and it calls `MIGRATION_3_4.migrate(sdb)` directly on a raw `FrameworkSQLiteOpenHelper` DB, not through Room, so production FK-enforcement conditions are not reproduced.
- **Verification status:** static analysis only — no build/test run was permitted. Confirm with a Room-level migration test (seed a v3 DB with ≥1 `sync_uploads` row via `MigrationTestHelper` or `Room.databaseBuilder`, then open as v4) before release. If FK is somehow off during migration, this downgrades to Low (latent schema smell only).
- **Fix:** create `sync_uploads_new` **after** the `sync_batches` rename (so its FK references the new 3-column PK), or drop the FK during the copy and re-add it afterwards, or copy `sync_uploads` via a temp table without the FK; and extend the migration test to seed upload rows and run through Room.

### SYNC-NEW3-H1 — `trust_remote_code=True` when loading EmbeddingGemma 2 from Hugging Face (new)
- **File:** `pc-companion/app.py` (~L620 installer warmup, ~L904 `_get_embed_model`, ~L988 + ~L1038 external AI worker script) · **Category:** Security (supply chain / RCE)
- **Evidence:** all three model-load sites now pass `trust_remote_code=True` to `SentenceTransformer("google/embeddinggemma-2", ...)` — the warmup string, the in-process loader, and the frozen-build external worker script (twice, image + transcript paths). In v2 the warmup loaded `sentence-transformers/paraphrase-multilingual-mpnet-base-v2` with **no** `trust_remote_code`. With it set, loading the model executes arbitrary Python from the model repository (custom code in the repo) as the PC user — a compromised or hijacked `google/embeddinggemma-2` repo (or a cache-poisoned `MODELS_DIR`) is remote code execution, with no hash/integrity check on the downloaded weights anywhere in the companion. The phone side is unaffected (Android loads its own LiteRT model).
- **Fix:** remove `trust_remote_code=True` (use a pinned `sentence-transformers` revision that natively supports the model, or vendor the model code after review); pin + hash-verify the downloaded model files before loading.

## Medium (27) — compact entries

| ID | File | Evidence (v3 code) | Fix |
|---|---|---|---|
| DATA-M6 | `BackupRestoreManager.kt` | Centroid now exported/restored; `coverFaceId` still never exported or restored | Export/restore cover face by face UUID, mirroring the centroid fix |
| DATA-M14 | `domain/RelationshipRules.kt` | Unchanged: generic aliases (`son→boy`, `pet→dog/cat`, `me→i`, `boat→river`, `book→diary`) indexed into FTS | Drop generic aliases from FTS indexing; align `STOP_WORDS` |
| AI-M5 | `ai/OnDeviceAnalyzer.kt` | Burst/nearby-place still full-table scans per item; unordered `firstOrNull`; pending queue loaded whole | Indexed lookup (pHash range / time window); `ORDER BY`; page the queue |
| AI-M6 | `ai/OnDeviceAnalyzer.kt` | `remainingPending = (imported - analyzed)` unchanged; `analyzed` counts the whole queue, not this batch | Compute remaining from a fresh `COUNT(*)` after the batch |
| AI-M8 | `search/HybridRanker.kt` | Vector search fixed (paginated, revision-filtered, Top-K bounded); FTS caps 150/80 still applied before the active-media filter | Page FTS results or filter to active media before the limit |
| AI-M10 | `search/QueryParser.kt` | Conflicting media-type hints now cancel to null — fixed; fuzzy matching still unbounded Levenshtein ×2 per token over all candidates + 2-token combos | Cap tokens/candidates; short-circuit on a distance threshold |
| AI-M13 | `sync/LocalIndexWorker.kt` | Second Room instance per run still never closed; `finally` closes only analyzer/engine | Reuse the app singleton DB, or `db.close()` in `finally` |
| AI-NEW-M2 | `ai/OnDeviceAnalyzer.kt` | Decode-fail poison loop fixed; per-URI/per-item failures still swallowed silently, no log/count/surfaced error | Log each failure, count in `IngestionSummary`, surface a summary |
| SYNC-M1 | `pc-companion/app.py` | Still `0.0.0.0` bind + mDNS; no allowlist (mitigated: Bearer + leaf-pin required) | Bind LAN interface only; per-IP rate limiting on `/sync/*` 401s |
| SYNC-M12 | `pc-companion/build_windows.bat` | `.sh` fixed (version + output checks); `.bat` still has no Python-version check | Add `python --version` ≥ 3.10 check to the `.bat` |
| SYNC-M13 | `pc-companion/requirements*.txt` | Now `==`-pinned; still no hashes / lockfile; `CORE_PACKAGES` duplicates pins by hand | Hashed lockfile (`pip-compile --generate-hashes`); generate pins from one source |
| SYNC-NEW-M1 | `pc-companion/app.py`, `sync/PcSyncClient.kt` | `latest_edits.json` still written and never read; delta still hardcodes `"people_updates": []` — false sync success for renames/corrections | Implement the consumer, or stop sending the edits payload |
| SYNC-NEW-M6 | `sync/PcAutoSyncWorker.kt` | Per-PC 10-min timeout fixed; `IncompatibleVersion`/`CertificateMismatch` still swallowed silently | Surface incompatible/cert-blocked states (notification / banner) |
| TEST-M3 | `AiGalleryUnitTest.kt`, `AuditFixesRegressionRobolectricTest.kt` | Generator tests still substring-only; no AST parse, no diff vs canonical files; stale packaged assets invisible | AST test + fail if generated output diverges from canonical files |
| TEST-M4 | `AuditFixesRegressionRobolectricTest.kt` | New tests all local/Room-level; still no MockWebServer / network / pinning / PIN-exchange / poll-failure test | MockWebServer test for handshake→upload→status→pull→ack incl. 404/poll-failure |
| DATA-NEW3-M-1 | `data/db/GalleryDatabase.kt` | `MIGRATION_3_4` deletes ALL embeddings for `pc_hd` items, including valid locally-produced ones, then demotes them to `mobile_draft` for a full PC rebuild | Restrict DELETE to actually-suspect vectors (revision/producer filter) |
| DATA-NEW3-M-2 | `data/db/GalleryDatabase.kt` | Migration backfills every surviving embedding with the current model revision, laundering stale/incompatible vectors as current | Backfill `unknown`/`legacy`; only stamp current revision on post-migration vectors; assert dims |
| DATA-NEW3-M-3 | `data/db/GalleryDao.kt`, `data/GalleryRepository.kt` | Legacy-bucket exclusion ignored by `reincludeAlbum`, `removeExcludedAlbum`, `isAlbumExcluded` (exact-bucket only); orphaned legacy rows keep albums excluded with no UI indication, or let sync re-add excluded albums | Delete by `(bucket_id OR legacyBucketId)`; route `isAlbumExcluded` through the legacy-aware lookup, or migrate legacy rows once in the migration |
| DATA-NEW3-M-4 | `data/GalleryRepository.kt`, `BackupRestoreManager.kt` | `editSequence` is wall-clock-derived, process-local, non-persistent (`AtomicLong(System.currentTimeMillis() * 1000L)`), but used as cross-device ordering; clock jumps / cross-device restores can resurrect stale corrections or discard newer ones | Hybrid logical clock (persist last-issued sequence); order restores by `updatedAt` instant with `editSequence` as same-device tie-break only |
| DATA-NEW3-M-5 | `data/BackupRestoreManager.kt` | Restore drops manual spoken captions for not-yet-imported media (only counted in `waitingHashes`, then forgotten); restoring before re-importing photos loses them permanently | Persist pending manual captions and apply on later ingest, like corrections |
| AI-NEW3-M1 | `media/SafFolderScanner.kt`, `data/db/GalleryDao.kt` | `deriveLegacyBucketId` sanitises names to `saf_<name>`, so "My Photos"/"my_photos"/"My-Photos" (and two "Camera" folders in different trees) collide; a legacy match auto-creates a new exclusion row, so excluding one folder can exclude an unrelated one | Match legacy IDs only when album name *and* tree authority agree; never auto-create an exclusion row from a legacy hit without confirmation |
| AI-NEW3-M2 | `ai/OnDeviceAnalyzer.kt` | Face re-runs delete ref crops *before* re-detection; a missed face loses its crop permanently (no regeneration — the face row is gone too) | Delete stale crops only after re-detection confirms the face is gone, or retain crops for faces present in the previous run |
| AI-NEW3-M3 | `ai/EmbeddingGemmaEngine.kt` | Sidecar write failure after the swap orphans the `.prev` backup and forces a full re-download (~485 MB) even though a valid model was on disk | Write the sidecar before deleting the backup; restore the backup if anything after the swap fails |
| AI-NEW3-M4 | `ai/OnDeviceAnalyzer.kt`, `data/db/GalleryDao.kt` | `pc_partial`/`pc_hd` items are re-analysed on every worker run forever — the v3 pending-query rewrite dropped the `index_tier != 'pc_hd'` guard, but neither the analyzer nor the PC ever writes a `visual` status for pc-tier items, so the queue never converges | Write a `visual` done/skipped status for pc-tier items, or re-add a tier guard for items whose local faces are done |
| SYNC-NEW3-M1 | `sync/PcSyncClient.kt` | `pc_partial` items are re-uploaded in full on every sync, with no backoff or failure cap (multi-GB video included); auto-sync every 2 h re-uploads until the engine is fixed | Retry processing on the already-uploaded file where possible; cap re-upload retries (e.g. 3) with backoff |
| SYNC-NEW3-M2 | `sync/PcSyncClient.kt` | Batch partitioning trusts stale/zero `sizeBytes` from the DB, never re-stats the file; the byte cap and oversized skip can silently not fire, and the server then 413s mid-upload, aborting the whole batch | Stat the real file size before partitioning; treat `sizeBytes <= 0` as unknown (own single-item batch); skip oversized per-file at stream time |
| SYNC-NEW3-M3 | `sync/PcSyncClient.kt` | No overall sync deadline for manual syncs; the 15-min poll deadline is per batch and wall-clock-based, so N batches can poll N × 15 min; auto-sync's 10-min timeout is shorter than the poll deadline, so the poll deadline never fires there | One overall deadline per `syncWithPairedPc` run (e.g. 30 min) measured with `elapsedRealtime()` |

## Low (45) — compact entries

| ID | File | Evidence (v3 code) | Fix |
|---|---|---|---|
| DATA-L1 | `data/db/Entities.kt` | `coverFaceId` still has no FK | Add `ForeignKey(..., onDelete=SET_NULL)` + migration |
| DATA-L2 | `data/db/GalleryDao.kt` | Album cover now ordered; person-cover subquery still has no `ORDER BY` | Order person-cover selection explicitly |
| DATA-L3 | `data/db/GalleryDatabase.kt` | Still `exportSchema = false`; `isFts5Supported` defaults `true` | Export schema; initialise flag lazily from the actual table |
| DATA-L5 | `domain/SolarCalculator.kt` | Album-year still fabricates `YYYY-01-01` | Keep a year-only precision marker; don't populate `captureDateOnly` from a year alone |
| DATA-L7 | `domain/SolarCalculator.kt` | Solar boundaries (exactly `0.0` → `twilight`, `6.0` → `golden_hour`) still undocumented | Document the convention |
| DATA-NEW-LOW-4 | `data/GalleryRepository.kt` | `"reverted"` no longer dead; `"ignore"` still treated exactly like `"unassign"` | Give `"ignore"` distinct handling or remove it from the allowed set |
| DATA-NEW-LOW-5 | `domain/SolarCalculator.kt` | `isValidCalendarDate` still rejects pre-1990 dates while OCR regexes accept 1900s | Widen the floor (e.g. 1900) or document it |
| DATA-NEW-LOW-6 | `domain/SolarCalculator.kt` | Luminance classifier still unguarded against `Config.HARDWARE` bitmaps | try/catch returning `unknown`, or copy to a software config first |
| DATA-NEW-LOW-7 | `data/GalleryRepository.kt` | `findSimilarTaggedOriginal` still full-table scan + N+1, unordered pick | Indexed lookup; `ORDER BY` for determinism |
| DATA-NEW-LOW-8 | `data/db/FtsIndexManager.kt` | FTS5→FTS4 downgrade still substring-based, never re-probes | Downgrade only on proven FTS5-absence; re-probe on next open |
| DATA-NEW-LOW-9 | `data/db/GalleryDao.kt` | `upsertEmbeddingRaw` still public, bypasses normalisation | Make it private/internal, or normalise inside the `@Insert` path |
| DATA-NEW-LOW-13 | `data/GalleryRepository.kt` | Failure still signalled only by `0L` / `""` sentinels | Return `String?` / `Long?` or a sealed `EditResult` |
| AI-L2 | `ai/OnDeviceAnalyzer.kt` | `awaitResult()` still has no `invokeOnCancellation` | Add the cancellation handler |
| AI-L3 | `ai/OnDeviceAnalyzer.kt` | `parseUtcIsoToEpochSec()` still one exact format only | Parse with `java.time.Instant.parse` + lenient fallbacks |
| AI-L4 | `search/HybridRanker.kt` | Substring matching; un-normalised weights; unjustified 0.45 cutoff | Token-boundary matching; document/normalise weights and cutoff |
| AI-L5 | `search/QueryParser.kt` | Screenshot token still never consumed | Consume the token (or document dual behaviour as intentional) |
| AI-L6 | `media/SafFolderScanner.kt` | Errors/depth now recorded; list still unbounded; dot-prefixed files still skipped | Cap/stream results; only skip known system directories |
| AI-L7 | `media/MediaClipExporter.kt` | Export still runs on `Dispatchers.Main` | Run on `Default`/`IO`; only callbacks on Main |
| SYNC-NEW-L3 | `sync/PcCompanionScriptGenerator.kt` | Generator fallback paths byte-identical to v2 (append-after-`main()`, CWD-dependent repo fallback) | Fail loudly if the placeholder is absent; remove the repo-relative fallback |
| SYNC-NEW-L4 | `pc-companion/app.py` | Dashboard `GET /` still unauthenticated; token still in page meta | Serve the token-bearing page only after first-boot local confirmation, or accept the trust boundary explicitly |
| SYNC-NEW-L7 | `sync/PcSyncClient.kt` | Silent full-size fallback fixed; transcode still on `Dispatchers.Main` | Run the Transformer off the main thread |
| SYNC-NEW-L9 | `sync/PcSyncClient.kt`, `pc-companion/app.py` | SAS still `SHA-256("{cert_sha256}:{pin}")` truncated to 8 hex chars — offline PIN brute-force in the 10-min window | Derive SAS from a high-entropy per-pairing nonce instead of the PIN |
| SYNC-L2 | `pc-companion/app.py`, `pc-companion/dashboard.html` | CSP still `'unsafe-inline'`; no CSP meta; "Copy QR Payload" still copies the full token | Externalise inline script/style; copy only a short pairing code |
| SYNC-L3 | `pc-companion/ai_gallery_pc.spec` | Still no code signing (`codesign_identity=None`) | Add code signing for Windows/macOS builds (or document unsigned builds) |
| TEST-L1 | `test/ExampleUnitTest.kt` | Still only `assertEquals(4, 2 + 2)` | Delete it |
| TEST-L2 | `androidTest/ExampleInstrumentedTest.kt` | Still a package-name tautology | Replace with a real instrumented test or delete it |
| TEST-L5 | `test/UserExperienceRegressionRobolectricTest.kt` | Hardcoded crop-path assertion still present; all Robolectric classes still `@Config(sdk = [36])` only | Assert on the rendered avatar node; parameterise Robolectric SDKs |
| DATA-NEW3-L-1 | `data/BackupRestoreManager.kt` | A `reverted` tombstone beats a strictly-newer `applied` correction from another device; cross-device edits can never converge past an undo | Let a strictly-newer `applied` correction supersede a tombstone (or require explicit confirmation) |
| DATA-NEW3-L-2 | `data/BackupRestoreManager.kt` | `parseUtcIsoToEpochMillis` accepts only `Z`-suffixed ISO-8601; a valid offset timestamp fails the whole restore | Parse with `java.time.Instant.parse` with the patterns as fallback |
| DATA-NEW3-L-3 | `data/GalleryRepository.kt` | `excludeAlbum(purge=false)` deletes FTS rows but never marks the tier `excluded`; no self-healing FTS rebuild | Set a non-destructive hidden marker; add an FTS-consistency repair pass at startup |
| DATA-NEW3-L-4 | `data/GalleryRepository.kt` | `excludeAlbum` cancels receiving batches for ALL paired PCs, not just the affected one | Cancel only batches whose scope includes the excluded album |
| DATA-NEW3-L-5 | `data/db/GalleryDao.kt` | `insertFace` still a verbatim full-overwrite on UUID conflict (person half fixed; face half not touched) | Merge field-by-field on conflict, mirroring the `insertPerson` fix |
| DATA-NEW3-L-6 | `data/db/GalleryDao.kt` | `getItemsNeedingLocalAnalysis` now re-queues `pc_hd` items for local analysis (duplicate work; local results may compete with PC HD results) | Gate re-queue on a genuine local-face gap; confirm local stage never overwrites PC HD output |
| DATA-NEW3-L-7 | `data/BackupRestoreManager.kt` | Manual-caption restore has no time-range validation and a narrow dedup window (re-exported caption shifted > 0.25 s inserts a duplicate) | Validate `startSec >= 0`, `endSec > startSec`; dedup on overlapping range + transcript |
| DATA-NEW3-L-8 | `data/BackupRestoreManager.kt` | `FORMAT_VERSION` still 1 despite a new backup contract (v2 clients silently resurrect undone assignments) | Bump `FORMAT_VERSION` to 2; reject or explicitly downgrade v3 backups on older clients |
| AI-NEW3-L1 | `ai/EmbeddingGemmaEngine.kt` | Staged model validation has no timeout and holds `engineMutex` | Wrap staged validation in its own timeout (2–5 min); don't hold the mutex longer than the swap |
| AI-NEW3-L2 | `ai/EmbeddingGemmaEngine.kt` | A download timeout is misreported as "paused" (`TimeoutCancellationException` caught as `CancellationException`) | Catch `TimeoutCancellationException` separately; report "timed out" |
| AI-NEW3-L3 | `ai/OnDeviceAnalyzer.kt` | Existing `cacheDir` face crops orphaned by the `filesDir` move; no migration | On first run after upgrade, move existing crops and update stored paths (or re-derive) |
| AI-NEW3-L4 | `ai/EmbeddingGemmaEngine.kt` | ETag integrity gate depends on ambiguous header semantics (a 64-hex ETag that isn't the content hash fails every download; no ETag means no anchor) | Only enforce the documented `X-Linked-Etag` from Hugging Face; treat plain `ETag` as advisory |
| AI-NEW3-L5 | `search/HybridRanker.kt`, `data/db/GalleryDao.kt` | Vector paging by `OFFSET` can skip/duplicate embeddings under concurrent backfill | Page by keyset (`WHERE me.id > :lastSeenId`) |
| AI-NEW3-L6 | `sync/LocalIndexWorker.kt` | Pause observer uses a detached scope; DataStore errors freeze the flag silently; initial `first()` unguarded | Use the worker's scope; log DataStore errors and re-read; wrap initial `first()` in try/catch |
| AI-NEW3-L7 | `ai/OnDeviceAnalyzer.kt` | Centroid recompute is O(all faces) per matched face (O(n²) descriptor parses on a burst) and churns `updatedAt` on every match | Maintain the centroid incrementally (running sum + count); only bump `updatedAt` on material moves |
| SYNC-NEW3-L1 | `sync/PcSyncClient.kt`, `sync/PcAutoSyncWorker.kt` | Per-pair mutexes never evicted; blocking I/O under the mutex blunts the worker timeout | Evict uncontended mutexes; cancel OkHttp calls on coroutine cancellation |
| SYNC-NEW3-L2 | `pc-companion/app.py` | Revoked-file shredding does not adjust batch byte accounting (deleted bytes still counted toward the quota) | Subtract each revoked file's `bytes_received` from `total_batch_bytes` |
| SYNC-NEW3-L3 | `pc-companion/app.py` | 4 MiB trigger-body cap can permanently wedge a batch after its uploads already completed (identical trigger retried forever until the 24 h TTL) | Raise/waive the cap for the trigger endpoint (or page the edits payload); add a batch-abandon path |

### Not re-checked in v3 (9, all Low — carried as open per v2)

DATA-NEW-LOW-1 (ViewModel emits success snackbar on a no-op), AI-L9 (share-preview player still autoplays), AI-L10 (lazy-list keys still use non-unique `mobileUri`), AI-L12 (merge target still arbitrary first-selected), AI-NEW-L1 (SAF `maxDepth = 5` silently truncates deep trees), AI-NEW-L2 (clip end not clamped to source duration), AI-NEW-L3 (model download overall timeout — v3 added a 20-min timeout, unverified), AI-NEW-L4 (a dropped place match blocks all other place matches in the same query), AI-NEW-L5 (video position poll loop never sleeps longer than 650 ms, even in the background).

---

# Future / latent bugs

Latent bugs are defects that do not trigger today but can surface later — as the library, the app, or the ecosystem grows. They are grouped by scope. Severity is judged by the impact if triggered, likelihood by how probable the trigger is.

## Data layer — 12 latent bugs

### DATA-LAT-1 — Unpaginated reads will OOM or stall as the library grows (Medium likelihood, High impact)
- **Trigger:** `getAllMediaItems`, the backup whole-DB snapshot, and `getAllEligibleEmbeddings` all load the entire table (or every eligible embedding) into memory in one call. Today the user has a small library; at 10k+ photos, or 10k × 512-d vectors, the reads become multi-hundred-MB or multi-second stalls — and the PC delta path would balloon to a single multi-hundred-MB body.
- **Fix:** paginate every whole-table read with keyset paging; cap delta payloads and page vectors by dimension; stream backup snapshots instead of loading them whole.

### DATA-LAT-2 — `updatedAt` wall-clock tie-breaking will silently discard genuine edits (Low likelihood, Medium impact)
- **Trigger:** `applyRestore` dedups on `updatedAt`: a newer `applied` correction is rejected when `updatedAt <= lastAppliedAt`, and a duplicate `updatedAt` (same millisecond on two devices) is discarded as a duplicate. Cross-device clock skew and same-millisecond edits are rare today, but a single dropped assignment looks like a sync bug.
- **Fix:** compare on a strictly-monotonic logical sequence (hybrid logical clock) rather than wall-clock time, or at least `>=` with a tie-break on a stable origin id.

### DATA-LAT-3 — `saf_<album>` legacy-ID scheme will break on non-ASCII names, collisions, or a rename (Medium likelihood, Medium impact)
- **Trigger:** legacy IDs are derived from the user-visible name with a non-unique mapping; a renamed folder, two folders that sanitise to the same string, or a non-ASCII name (Turkish/Devanagari — the user's locale) can create a collision or a wrong match, and two "Camera" folders in different trees already collide today (see AI-NEW3-M1). The v3 commit made exclusions depend on this scheme.
- **Fix:** derive legacy IDs from the tree authority + path, not the display name; never auto-create an exclusion row from a legacy hit.

### DATA-LAT-4 — Forgotten-copy vectors stay searchable with no retention story (Medium likelihood, Medium impact)
- **Trigger:** `pc_hd` items are re-indexed locally when they return to `mobile_draft`, so a forgotten / unlinked PC copy's vectors can persist in the local index. As the library grows and copies are forgotten, stale vectors accumulate, waste memory, and return results for photos the user thought were gone.
- **Fix:** tag vectors with their provenance (`mobile` vs `pc_hd`) and delete/expire vectors for forgotten copies; add a provenance-aware cleanup pass.

### DATA-LAT-5 — No migration safety net: a bad migration bricks the app on upgrade (High likelihood, High impact)
- **Trigger:** `exportSchema = false`, no fallback, no Room-level migration tests. A single bad migration (see DATA-NEW3-H-1, a live candidate) bricks the app on upgrade with user data locked inside the database. The v3 migration test seeds no `sync_uploads` rows and bypasses Room, so it cannot catch FK failures.
- **Fix:** `exportSchema = true` + Room `MigrationTestHelper` tests with realistic seed data (including `sync_uploads` rows) run through Room, not raw SQLite; keep a pre-migration backup or a destructive-fallback path behind an explicit user prompt.

### DATA-LAT-6 — `updatedAt = now` inside the same transaction creates non-monotonic restore order (Low likelihood, Low impact)
- **Trigger:** `applyRestore` writes `updatedAt = now` per row inside one transaction; rows restored in the same millisecond share a timestamp, and a later restore in the same transaction can be treated as a duplicate. Rare today, more likely as restore volume grows.
- **Fix:** use a monotonic sequence within the transaction, or a single transaction timestamp + row counter.

### DATA-LAT-7 — Clock skew between phone and PC breaks sync ordering (Medium likelihood, Medium impact)
- **Trigger:** sync ordering and `updatedAt` comparisons assume the phone and PC clocks agree. A PC clock off by minutes (common after a dead CMOS battery or a timezone change) makes newer PC edits look older than phone edits, so they are discarded or never applied.
- **Fix:** order by a logical sequence / vector clock, or at least detect and warn on large clock skew at pairing time.

### DATA-LAT-8 — No storage-quota / low-disk handling for embeddings, crops, and clips (Medium likelihood, Medium impact)
- **Trigger:** embeddings, face crops, and exported clips grow unboundedly with the library; there is no quota, no low-disk check, and no eviction. On a full device, writes fail mid-transaction (partial state) or the app crashes on export.
- **Fix:** check free space before large writes; cap crop/clip retention; surface a low-disk warning; make writes fail cleanly with a user-facing error.

### DATA-LAT-9 — `coverFaceId` / person-cover references will dangle after merges and deletes (Medium likelihood, Low impact)
- **Trigger:** `coverFaceId` has no FK (DATA-L1) and the person-cover subquery has no `ORDER BY` (DATA-L2). As merges and deletes accumulate, covers point at deleted faces or pick arbitrary ones, and the UI shows a wrong or blank cover.
- **Fix:** FK with `onDelete=SET_NULL` + explicit ordering, as in DATA-L1/DATA-L2.

### DATA-LAT-10 — Backup format has no forward-compat story for new fields (Medium likelihood, Medium impact)
- **Trigger:** `FORMAT_VERSION` is still 1 despite a new backup contract (DATA-NEW3-L-8). As fields are added (model revision, edit sequences, centroids), older clients silently resurrect undone assignments or drop data they don't understand.
- **Fix:** bump `FORMAT_VERSION` on contract changes; reject or explicitly downgrade newer backups on older clients.

### DATA-LAT-11 — `isFts5Supported` default-true assumption will silently degrade search on older devices (Low likelihood, Medium impact)
- **Trigger:** the flag defaults `true` and is only corrected by a probe; on a device where FTS5 is absent (older Android / custom ROM), the first search silently falls back to FTS4 substring matching with no indication.
- **Fix:** initialise lazily from the actual table, and surface the degraded-search state in settings.

### DATA-LAT-12 — No retention / expiry for `person_rejections` and ref crops (Low likelihood, Low impact)
- **Trigger:** rejections and reference crops accumulate forever as people are merged and re-identified. Over years of use this is unbounded growth in the DB and `face_crops/` directory.
- **Fix:** prune rejections/crops for deleted or long-merged persons; cap ref-crop retention per person.

## AI / search / media / indexing — 10 latent bugs

### AI-LAT-1 — No model-upgrade path: a new EmbeddingGemma revision silently drops vector search to FTS-only (High likelihood, High impact)
- **Trigger:** when Google ships a new EmbeddingGemma revision, the hardcoded `MODEL_REVISION` rejects the installed model (or the user installs a newer one and the app refuses it). Vector search silently falls back to FTS-only, and the only recovery is a manual ~485 MB re-download. No in-app upgrade flow, no migration, no notice to the user.
- **Fix:** an in-app model-upgrade flow (download new revision, re-embed in the background, keep the old index live until the new one is ready); warn the user when the installed model is stale.

### AI-LAT-2 — Hardcoded model revision + exact-match coupling will break on any model change (Medium likelihood, High impact)
- **Trigger:** the app, the PC companion, and the stored embeddings all key on an exact `MODEL_REVISION` string. Any bump — even a patch revision with identical dimensions — invalidates every stored vector and forces a full re-embed. There is no compatibility matrix (dimension + revision family) and no graceful degradation.
- **Fix:** version vectors by (model family, dimension) and accept compatible revisions; only invalidate on genuine incompatibility.

### AI-LAT-3 — No model-file staleness / integrity re-check after install (Medium likelihood, Medium impact)
- **Trigger:** `isModelReady()` trusts the sidecar JSON and never re-hashes (see SEC-C1). A bit-flip, a partial write from a crashed update, or storage corruption goes undetected until the engine fails at runtime — or silently produces garbage embeddings.
- **Fix:** re-hash the model file on engine init (streaming, cached result) and re-verify after any crash/restart.

### AI-LAT-4 — Face-matching threshold is unvalidated on real data (Medium likelihood, High impact)
- **Trigger:** the 0.93 threshold (and 0.04 margin) for the hand-crafted 72-d descriptor was never validated against a real identity-labelled set (see AI-H4). As the library grows and more lookalikes appear, false merges accumulate silently — and merges are destructive (the source person is deleted).
- **Fix:** measure false-merge/false-split rates on a labelled set before relying on auto-merge; require a larger margin for auto-merge and keep a manual-review queue for borderline matches.

### AI-LAT-5 — WorkManager 10-minute limit + full-table scans will never finish large galleries (High likelihood, High impact)
- **Trigger:** each `LocalIndexWorker` run reloads the whole pending queue and does a full-table scan per photo; the next run restarts from the top with **no checkpoint**. On a large gallery the 10-minute WorkManager window expires before the queue drains, so indexing never converges — the same photos are re-scanned every run while the tail never gets indexed.
- **Fix:** checkpoint progress (persist the last processed item id), page the queue, and avoid per-photo full-table scans (indexed lookups).

### AI-LAT-6 — Per-photo full-table scans will make search slow as the library grows (High likelihood, Medium impact)
- **Trigger:** burst/nearby-place grouping, `findSimilarTaggedOriginal`, and several other paths do full-table scans per item (see AI-M5, DATA-NEW-LOW-7). At 10k+ photos these become seconds-per-photo, and the UI stalls during indexing.
- **Fix:** indexed lookups (pHash range, time window, tag index) and batched queries.

### AI-LAT-7 — No handling for very large files (videos, panoramas, RAW) (Medium likelihood, Medium impact)
- **Trigger:** large videos and high-res images are decoded/embedded in full; there is no size cap, no downscale-before-embed, and no streaming. A 4K video or a 100 MP panorama can OOM the worker or exceed the WorkManager window.
- **Fix:** downscale to a bounded resolution before embedding; cap clip/export duration and resolution; stream large files instead of loading them whole.

### AI-LAT-8 — Locale / timezone handling will mislabel dates and places (Medium likelihood, Low impact)
- **Trigger:** `parseUtcIsoToEpochSec()` accepts one exact format (AI-L3); album-year fabrication (`YYYY-01-01`, DATA-L5) and the offline gazetteer are locale-naive. Unusual locales, non-Gregorian calendars, or timezone changes can misplace photos in time and in place.
- **Fix:** lenient ISO-8601 parsing with timezone awareness; keep year-only precision as a marker instead of fabricating a date; document the gazetteer's locale limits.

### AI-LAT-9 — New Android versions / permission revokes will break SAF and background work (Medium likelihood, Medium impact)
- **Trigger:** the app depends on SAF tree permissions (which the user can revoke), background WorkManager runs (which new Android versions restrict further), and `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` (which can be revoked at any time). There is no re-request flow, no graceful degradation when a tree permission is lost, and no handling for Android's evolving background-execution limits.
- **Fix:** detect revoked tree permissions and re-prompt; degrade gracefully (mark affected albums unavailable instead of crashing); test against each new Android release's background-work policy.

### AI-LAT-10 — Empty albums / empty galleries hit untested paths (Low likelihood, Low impact)
- **Trigger:** several paths assume at least one photo, one face, or one embedding (e.g. centroid recompute divides by the face count, search assumes a non-empty index). An empty album or a fresh install with no photos can hit division-by-zero, empty-list, or null-centroid paths that are never exercised in tests.
- **Fix:** guard empty inputs explicitly; add empty-gallery / empty-album test cases.

## Sync + PC companion — 12 latent bugs

### SYNC-LAT-1 — PC cert expiry invalidates every pairing at once, with no warning or rotation (High likelihood, High impact)
- **Trigger:** the PC companion generates a self-signed certificate with a **365-day** validity. Around **Dec 2027** (one year after the first pairing) — or sooner if the cert is regenerated on corruption/reinstall — every sync fails with `CertificateMismatch`, auto-sync silently stops, and recovery is manual re-pairing per device. There is no expiry warning, no rotation path, and no way to rotate without re-pairing.
- **Fix:** warn the user 30/7/1 days before expiry; implement cert rotation (new cert signed by the old one, or a re-pair flow that preserves the pairing); surface the expiry date in the dashboard.

### SYNC-LAT-2 — PIN / SAS brute-force window and no rate limiting (Medium likelihood, Medium impact)
- **Trigger:** the SAS is `SHA-256("{cert_sha256}:{pin}")` truncated to 8 hex chars (SYNC-NEW-L9), and there is no per-IP rate limiting on `/sync/*` 401s (SYNC-M1). A device on the same LAN can brute-force the 6-digit PIN offline within the 10-minute window.
- **Fix:** derive the SAS from a high-entropy per-pairing nonce; rate-limit failed auth attempts per IP.

### SYNC-LAT-3 — No overall sync deadline; a stuck sync can run forever (Medium likelihood, Medium impact)
- **Trigger:** the 15-min poll deadline is per batch and wall-clock-based; manual syncs have no overall deadline (SYNC-NEW3-M3). With many batches, a manual sync can poll for hours, holding the per-pair mutex and draining battery.
- **Fix:** one overall deadline per sync run (e.g. 30 min) measured with `elapsedRealtime()`.

### SYNC-LAT-4 — Pull-delta and batch RAM will grow with the library (High likelihood, Medium impact)
- **Trigger:** the pull delta is loaded whole into memory on the phone (5,000-item cap added in v3, but the cap is per batch and the whole delta is still held in RAM); the PC holds the entire batch in memory too. At 10k+ photos the delta becomes tens of MB in RAM on both sides.
- **Fix:** stream deltas; page the pull; cap in-memory batch size on the PC.

### SYNC-LAT-5 — Dependency / API deprecation: pinned packages will go stale (High likelihood, Low impact)
- **Trigger:** the companion pins `fastapi==0.115.6`, `uvicorn==0.34.0`, `cryptography==44.0.0`, etc. with no update cadence and no lockfile. Over time these accumulate known CVEs, and a future Python version can break an unmaintained pin. The `.bat` has no Python-version check (SYNC-M12).
- **Fix:** a scheduled dependency-update cadence (e.g. monthly `pip-compile` refresh + CVE scan); pin a supported Python range and check it in both launch scripts.

### SYNC-LAT-6 — mDNS / LAN-only assumptions break on new networks (Medium likelihood, Medium impact)
- **Trigger:** pairing and discovery assume a flat LAN with mDNS and a single subnet. VPNs, guest networks, IPv6-only networks, and AP isolation (common on campus/hotel Wi-Fi) break discovery, and the LAN-only DNS guard can reject legitimate addresses on unusual subnets.
- **Fix:** a manual IP entry fallback for pairing; document the network requirements; test on AP-isolated and IPv6-only networks.

### SYNC-LAT-7 — Exact model-revision coupling invalidates the whole library on the next bump (High likelihood, High impact)
- **Trigger:** the PC and the phone both key stored vectors on an exact `MODEL_REVISION`. The next revision bump invalidates every stored vector at once and forces a full re-upload + re-embed of the entire library, with no migration path and no way to keep the old index live during the transition.
- **Fix:** version vectors by (model family, dimension); accept compatible revisions; re-embed incrementally in the background while the old index stays live.

### SYNC-LAT-8 — Race: concurrent syncs from two PCs / phone + PC edits (Medium likelihood, Medium impact)
- **Trigger:** per-PC serialisation was added in v3, but cross-device edits (phone renames a person while the PC pushes a correction for the same person) still race; `editSequence` is wall-clock-derived and process-local (DATA-NEW3-M-4), so ordering is unreliable and a stale correction can win.
- **Fix:** a hybrid logical clock (persisted last-issued sequence) for ordering; last-writer-wins with a stable origin id, or explicit conflict surfacing.

### SYNC-LAT-9 — Slow / flaky networks: chunked uploads resume, but triggers and acks can wedge a batch (Medium likelihood, Medium impact)
- **Trigger:** chunk offsets are now strictly validated (v3), but the 4 MiB trigger-body cap can permanently wedge a batch after its uploads completed (SYNC-NEW3-L3), and revoked-file shredding doesn't adjust batch byte accounting (SYNC-NEW3-L2). On a slow/flaky network these wedges are more likely and harder to diagnose.
- **Fix:** waive/raise the trigger cap; adjust byte accounting on revocation; add a batch-abandon path and a sync-health diagnostic.

### SYNC-LAT-10 — Token / session lifetime: no refresh or expiry handling (Medium likelihood, Medium impact)
- **Trigger:** the PC session token is stored in plaintext in Room (DATA-H1) with no documented lifetime, refresh, or revocation path. A token that never expires is a long-lived credential; a token that expires silently breaks sync with no re-auth flow.
- **Fix:** define a token lifetime + refresh flow; store the token encrypted; surface a re-pair prompt on auth failure instead of silent failure.

### SYNC-LAT-11 — No handling for PC companion restarts / reinstalls mid-sync (Medium likelihood, Medium impact)
- **Trigger:** if the PC companion restarts or is reinstalled during a sync, the in-memory batch state is lost; the phone's strict chunk-offset validation then rejects the resumed upload (offset mismatch) and the batch must be restarted from scratch. There is no durable batch journal on the PC.
- **Fix:** persist batch state (offsets, received bytes) to disk; resume from the journal after a restart.

### SYNC-LAT-12 — Dashboard / QR token exposure on a shared screen (Low likelihood, Medium impact)
- **Trigger:** the dashboard `GET /` is unauthenticated and the token sits in page meta (SYNC-NEW-L4); "Copy QR Payload" copies the full token (SYNC-L2). On a shared screen, a screenshot, or a shoulder-surf, the pairing token leaks.
- **Fix:** serve the token-bearing page only after first-boot local confirmation; copy only a short pairing code; auto-expire the dashboard token.

---

# Fixed in v3 (28)

**High (2):** AI-NEW-H1 (model download redirect allowlist), SYNC-NEW-H1 (poll loop 15-min deadline).
**Medium (15):** DATA-M11 (transaction handling), DATA-NEW-MED-1 (CancellationException), DATA-NEW-MED-2 (merge ref-crop migration), AI-M1 (embed timeout), AI-M4 (bitmap recycle), AI-M11 (SAF permission catch), AI-NEW-M1 (ref crops to filesDir), AI-NEW-M3 (lookalike threshold), AI-NEW-M4 (album place gazetteer), AI-NEW-M5 (pause AtomicBoolean), SYNC-M9 (delta validation), SYNC-NEW-M2 (chunk offset), SYNC-NEW-M3 (batch caps), SYNC-NEW-M4 (delta validation), SYNC-NEW-M5 (LAN-only DNS).
**Low (11):** DATA-NEW-LOW-2 (correction guard epoch), DATA-NEW-LOW-3 (restore status), DATA-NEW-LOW-10 (insertPerson centroid preservation), DATA-NEW-LOW-11 (merge rejections), DATA-NEW-LOW-12 (ref-crop prune), AI-L1 (engine close logging), SYNC-NEW-L1 (pre-loop error), SYNC-NEW-L2 (probe socket), SYNC-NEW-L5 (atomic cert writes), SYNC-NEW-L6 (venv fail-fast), SYNC-NEW-L8 (bounded JSON body).

No Critical was fully fixed in v3; both remaining Criticals are partial fixes.

# Regressions

**0 regressions** across all three audited scopes — no v1 finding that v2 marked FIXED has come back in v3.

Two corrections to the v2 record (found while re-checking):
1. v2's prose "Fixed in v2" summary lists finding IDs that do not exist in the v1 report (DATA-C4, SEC-C3, TEST-H1, TEST-H2). The v2 verdict tables are authoritative; the prose list is not. The data auditor confirmed DATA-C4 and SEC-C3 never existed in v1; the sync auditor confirmed TEST-H1/TEST-H2 never existed in v1.
2. v2's claim that `PcAutoSyncWorker` leaked a second Room instance was wrong — `GalleryDatabase.create()` is a process-wide singleton, so there was no leak there. (The related `LocalIndexWorker` second-instance issue, AI-M13, is real and still present.)

# Limitations

- Static review only. No build, test, or lint run was performed; no code was executed. Findings that depend on runtime behaviour (notably DATA-NEW3-H-1, the migration FK mismatch) are flagged as needing a Room-level migration test to confirm.
- The app-core + config scope was not audited (third audit running). See "Important scope gap" above.
- Line numbers are approximate (±~10). Verify by searching for the quoted code.
- Unchanged code was only re-checked against the v2 findings, not fully re-audited from scratch; new findings come from the changed/added code and from the latent-bug pass.
- The v3 commit's own test additions (7 new tests, all local/Room-level) were read but not run.

# End of report
