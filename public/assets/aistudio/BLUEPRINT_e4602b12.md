# AI Gallery — Complete System Blueprint

> **Goal:** A privacy-first, offline-capable **two-app system** (**App 1: Windows PC Helper** + **App 2: Android Gallery App**) that understands **moments, actions, people & relationships, GPS locations, Day/Night lighting, and spoken video dialogue**, searchable via **vague natural language, long sentences, short phrases, or voice** — returning exact **photos** and **timestamped video clips**.

---

## 0. Two Independent Applications & Strict Boundaries

This project builds **two completely separate installable apps** that never import each other's code and communicate only over local HTTP/JSON + SQLite delta bundles defined in `shared/`:

| Attribute | **App 1: AI Gallery — PC Helper (`pc_engine/`)** | **App 2: AI Gallery — Android App (`android_app/`)** |
| :--- | :--- | :--- |
| **Deliverable** | Standalone Windows Desktop / System Tray App (`.exe` / installer) | Standalone Android APK (`.apk` / `.aab`, minSdk 26, targetSdk 35) |
| **Tech Stack** | Python 3.11+ (`uv`), PyTorch/ONNX, `faster-whisper`, Ollama, FastAPI, `pystray` | Native Kotlin, Jetpack Compose, `LiteRT-LM`, `whisper.cpp` NDK JNI, `sqlite-vec`, Media3 |
| **Role** | Headless heavy-lifting AI worker + local Wi-Fi/USB sync server | User's complete photo/video library, offline search, people manager & clip sharer |
| **Standalone Capability** | Never browses PC folders; stays idle until a paired phone sends a batch | Works **100% standalone** without PC (Phone-Only mode) or paired with App 1 (Lite / Hybrid) |
| **Build & Test** | `uv run pytest` (independent of Android Studio) | `./gradlew test connectedAndroidTest` (independent of Python) |

---

## 1. Core Design Philosophy: The Two-Way Hybrid Loop

The Android phone stores every original photo and video. It enumerates its MediaStore library and opens search results through local media URIs, including timestamped video playback with the PC disconnected.

1. **PC Heavy-Lifting + Sync-to-Phone (Primary):**
   * Your Windows PC indexes your entire multi-year photo & video library at high speed using accuracy-first models (`InsightFace buffalo_l`, `faster-whisper large-v3-turbo`, `EmbeddingGemma 2` FP16/BF16, `Gemma 3n-E4B`).
   * It exports a compact, self-contained SQLite bundle (`gallery_index.db` + tiny face reference crops) to your phone over local Wi-Fi or USB.
   * **After sync, the PC's job is finished.** Your phone searches 100% offline using only lightweight query models (`EmbeddingGemma 2` Text-Only ~165–191 MB + `whisper.cpp base` ~148 MB).
2. **On-Phone Draft Mode + Auto-Upgrade on Next PC Sync (Hybrid):**
   * Brand-new photos/videos taken on your Android phone are indexed overnight while charging (`WorkManager`) using mobile LiteRT models (`EmbeddingGemma 2` LiteRT + `MobileFaceNet` + `whisper.cpp`) and marked `index_tier = 'mobile_draft'`.
   * Completed items become searchable as charging and background scheduling permit.
   * When you later connect to your PC, completed current-version stages are reused, while pending, draft or explicitly requested original-quality stages are processed and synced back cleanly without duplicates or lost people tags.

---

## 2. Target Hardware Profiles

### PC Indexer & Sync Host (Verified Local System)
* **OS:** Windows 10/11
* **CPU:** 12th Gen Intel Core i5-12500H (12 cores / 16 threads)
* **RAM:** 16 GB (15.69 GB usable)
* **GPU:** NVIDIA GeForce RTX 3050 Laptop GPU (**4 GB VRAM**)
* **Critical Design Constraint (4 GB VRAM):** Models **must NOT be loaded simultaneously**. The PC indexer uses a **strict sequential stage pipeline** — load 1 model $\rightarrow$ process pending batch $\rightarrow$ unload & `torch.cuda.empty_cache()` / `gc.collect()` $\rightarrow$ load next model. Measure available VRAM on the target PC. The target peak is $\le 3.5\text{ GB}$.
* **CPU fallback:** Validate CPU execution for each selected model and precision. If these settings cannot run, leave that stage pending with a retry action. Present a smaller model as an explicit alternative.

### Processing budget on the target PC

A local hardware check on 6 December 2026 reported an i5-12500H with 12 cores and 16 logical processors, 15.69 GiB of OS-visible physical RAM, and an RTX 3050 Laptop GPU with 4,096 MiB total and 2,957 MiB free at the time of inspection. Free GPU memory changes with other applications. Read it before each model load. Under pressure reduce batch size, offload compatible layers to CPU or pause and resume the same stage. Keep the chosen weights, decoded inputs, sampling schedule and speech settings fixed. A smaller model, reduced precision or fewer frames requires its own quality comparison.

| Optimization | Windows Helper | Android Gallery |
| --- | --- | --- |
| Reuse verified work | Key cached stage results by paired library, original digest, input quality and a digest of model revision, decoding, prompts and stage settings. Invalidate dependent stages when an input changes. | Check access and media generation before reusing a known hash. Request only stale stages and keep serving the last complete compatible index during upgrades. |
| Overlap CPU work with one GPU stage | Prepare the next item's metadata and decoded inputs while the GPU processes the current item. Start with one CPU producer and one ready item. Enforce byte limits on decoded buffers and scratch, and drain on pause. Group compatible items so model startup is amortized. | Publish small committed batches to search. Resolve local playback directly from authorized URIs. |
| Preserve output quality | Use original bytes by default. Reuse decoded frames/audio only when orientation, timestamps, color processing, sample rate and channel requirements match the receiving model. Keep each consumer's own preprocessing. | Verify model revision, dimension, normalization and data type before querying a downloaded index. Stage an incompatible update separately and atomically switch the encoder and index together. |

A synthetic warm-cache check on this PC compared five scans of 48 unchanged 2 MiB files. Median full SHA-256 rescan time was 79.65 ms versus 0.25 ms for checking cached file metadata. All 48 digests agreed. This measures repeat-scan overhead on Windows only. First imports still read the bytes, and Android permission and generation checks need separate device measurements.

### Mobile App (Android Only — Native Kotlin)
* **Framework:** **Native Android (Kotlin + Jetpack Compose + Material 3)**, Min SDK **API 26 (Android 8.0)**, Target **API 35**.
* **Why Native Kotlin for Android-first:** Direct zero-overhead integration with Google's official `com.google.ai.edge.litertlm:litertlm-android`, `ai.sqlite:vector` (or Requery `sqlite-android` + `sqlite-vec`), `WorkManager`, `MediaStore` (`ACCESS_MEDIA_LOCATION`), `Media3 ExoPlayer` (exact video timestamp seek), `CameraX` (QR sync), and `NsdManager` (local Wi-Fi discovery).
* **Target RAM Budget:**
  * Search-only mode: **~500–650 MB** active RAM (`EmbeddingGemma 2 Text-Only` + `whisper.cpp base` + `sqlite-vec`).
  * Overnight draft-indexing mode (charging only): **~700–900 MB** peak RAM (`EmbeddingGemma 2 Omnimodal` + `BlazeFace/YuNet` + `MobileFaceNet`).

---

## 3. Complete AI Model Stack & Compatibility Matrix

| Pipeline Stage | PC (`pc_hd` Tier) | Mobile Draft (`mobile_draft` Tier) | Mobile Search-Only (Daily Use) |
| :--- | :--- | :--- | :--- |
| **Multimodal Embeddings** *(Images, Video Frames, Audio, Text)* | **`google/embeddinggemma-2`**<br>PyTorch / `sentence-transformers[image,audio,video]`<br>normalized 768d float32<br>VRAM: ~2–3.5 GB | **`litert-community/embeddinggemma-2-740m-litert-lm`**<br>LiteRT-LM INT4/INT8 (~485 MB disk, ~567 MB RAM)<br>normalized 768d float32 | **`litert-community/embeddinggemma-2-text-270m-litert-lm`**<br>LiteRT-LM (~165 MB disk, ~191 MB RAM)<br>*Shares exact vector space with PC!* |
| **Face Detection & Recognition** *(People & Relationships)* | **InsightFace `buffalo_l`**<br>`det_10g.onnx` (SCRFD) + `w600k_r50.onnx` (ArcFace ResNet-50)<br>~275–326 MB • `onnxruntime-gpu` + DBSCAN/HDBSCAN | **BlazeFace / YuNet** (~1–2 MB `.tflite`) + **`MobileFaceNet`** (~1.5–5 MB `.tflite`) via LiteRT | **None loaded** (queries filter by `person_id` in SQLite!) |
| **Speech-to-Text** *(Video Audio + Voice Query)* | **`faster-whisper` (`large-v3-turbo` INT8)**<br>CTranslate2 • ~3–4 GB VRAM<br>High accuracy on Hinglish, Indian accents, noise | **`whisper.cpp` (`base` / `small` Q4/Q5)**<br>via Android NDK JNI (~148–488 MB) | **`whisper.cpp` (`base`)** + Silero VAD<br>~148 MB disk, ~300–450 MB RAM |
| **Query Parser & Scene Captioner** *(Complex actions & vague sentences)* | **`Gemma 3n-E4B`** (or `E2B`) via **Ollama** (`ollama run gemma3n:e4b`)<br>~3–4 GB VRAM • Generates rich text captions per photo/keyframe | **Skipped** during mobile draft indexing (saves battery/RAM) | **Deterministic + Intent Router** (Regex/gazetteer + `EmbeddingGemma 2` zero-shot classification; optional `Gemma 3n-E2B` LiteRT on high-RAM phones) |
| **GPS Place & Day/Night** | **GeoNames SQLite R-Tree** (`cities1000` / `cities15000`) + `timezonefinder` + `astral` solar elevation | **Same GeoNames SQLite R-Tree** + Pure Kotlin NOAA Solar Elevation formula | **Indexed tags in SQLite** (instant lookup) |

### Crucial Cross-Platform Rules Verified Online
1. **Asymmetric Task Prefixes (`EmbeddingGemma 2`):**
   * Text **search queries** MUST use `prompt_name="SearchQuery"` (`task: search query | text: <trimmed query>`).
   * Indexed **captions/transcripts** MUST use `task: search result | text: <trimmed text>`.
   * **Images, audio, and video** inputs are passed as raw modality inputs without task prompts.
2. **Matryoshka (MRL) Truncation & Storage Budgets:**
   * Keep the native 768 dimensions and L2-normalize for the quality profile. Compare reduced dimensions separately against this reference. [Google retrieval benchmarks by dimension](https://huggingface.co/google/embeddinggemma-2)
   * **Separate Budgets (Measured before claiming):**
     * *AI Model Packs (one-time on phone):* ~165 MB (`Fast & Light`) or ~511–659 MB (`Hybrid`).
     * *Offline Place DB (`geonames.db`, Mode 2/3 only):* ~15–30 MB (excluded from per-sync deltas).
     * *Per-Library Vectors:* 50,000 native 768d float32 vectors require 153.6 MB before database overhead. A compact candidate using `50,000 vectors × 256 × 4 bytes (float32)` = **51.2 MB** raw vectors (or **12.8 MB** if quantized to `int8[256]`), before transcripts, metadata, or face crops. Measure a video-heavy album (`float[256]` vs `int8[256]` recall) before locking the final storage target.
3. **Face Embedding Space Mismatch Workaround:**
   * `InsightFace w600k_r50` (PC, 512d) and `MobileFaceNet` (Mobile, 128d/512d) are **incompatible vector spaces**.
   * **Fix:** PC exports **1–3 tiny `112×112` aligned face crop JPEGs (~4 KB each)** per named person (`Me`, `Sister`, `Brother`) inside `person_ref_crops`. On first mobile launch (or after sync), the phone computes `MobileFaceNet` reference vectors from those crops and stores them locally so new phone photos match the exact same `person_id`s!

---

## 4. End-to-End Indexing Pipelines

### What the gallery extracts

| Searchable information | Photo | Video | Producer and limits |
| --- | --- | --- | --- |
| Library entry | Accessible Android URI, album, display name, dimensions and orientation | Same plus duration and presence of an audio track | MediaStore and file headers. Each local copy has its own URI. Share completed analysis by full content hash. |
| When and where | Capture time, offset if recorded, coordinates if available | Container creation time and location if recorded | EXIF or container reader. Keep the raw time and its source. A file modification date or download date is a fallback for browsing. |
| Place and lighting | Nearby locality and region, solar phase at capture | Same for the recording location and time when available | Offline gazetteer and solar calculation. Label a nearby city as approximate. A recording coordinate alone gives no route. Keep a visual lighting estimate separate from a measured time and location. |
| People | One box and face vector per detected face, quality, candidate group, confirmed assignments | Same per sampled frame, linked to its segment and time | Face detector and face encoder. A person UUID can exist before naming. The user supplies names, relationships and aliases. Faces outside sampled frames can be missed. |
| Scene and visible action | Visual search vector, optional generated caption such as “two people holding a book” | Visual vector and optional caption for each sampled scene, with its timestamp | EmbeddingGemma 2 creates vectors. A separate vision-language captioner generates descriptions on the PC. A caption is a visual interpretation. Gift intent or family relationships need separate evidence. |
| Speech and sound | No audio field for a still image | Audio vector per window, transcript text and utterance start/end times when speech is detected | EmbeddingGemma 2 supports sound similarity. Whisper produces searchable words. Run ASR on the source timeline, partition into canonical non-overlapping utterances and index one FTS row per utterance, including after retries. Silent clips remain visually searchable. Speaker identity is unknown without independent attribution. |
| Search evidence | Link to the local copy plus the matched name, metadata, caption or similarity signal | Same plus the matching interval, transcript excerpt and nearby face observations | Keep evidence type, generating model/version and indexing status for each stage. Missing GPS, skipped captions and failed transcription remain distinguishable. |

EmbeddingGemma 2 maps a photo, sampled scene, sound or text to a numerical representation for similarity search. The proposed index uses normalized 768-dimensional vectors. Pin the model revision and preprocessing on both devices and measure retrieval parity. Exact sign, receipt or book-cover text would require a separately tested OCR stage. OCR is outside the baseline. [Google model card](https://huggingface.co/google/embeddinggemma-2)

### Gallery behavior during setup and recovery

* Show accessible items in the timeline immediately. Display the selected-library scope, a control to change access, pending counts and per-stage failures. Ask whether to analyze new items while charging and show pack sizes and free space before downloading. Use local Wi-Fi pairing by default. ADB over USB is a developer path.
* Expose transfer progress and processing progress separately. Publish each completed batch to search. The phone commits the delta and batch receipt in one transaction, then acknowledges it. The PC retains the derived delta until acknowledgment and can resend it after disconnect. A repeated batch ID is safe to acknowledge again.
* Let users edit voice text and query chips, resolve ambiguous relatives and inspect evidence on partial matches. Preview a person group across dates before naming it, support undo for assignments and merges, and preserve manual corrections on upgrade.
* Keep local-copy URIs on the phone during sync. Reconcile edits, moves, deletions and permission changes with MediaStore. Hide inaccessible copies and their cached previews immediately. Retain shared analysis while another authorized copy exists. Offer a user-initiated export and restore of people, aliases and corrections keyed by person UUID, content hash and face observation. Recheck access and relink on restore.

### Recovering personal edits on a replacement phone

The Android command **Back up names, notes, and corrections** writes a versioned JSON file to a user-chosen location. Tell the user to save a copy outside this phone and back up the original photos and videos separately. The temporary PC processing batch cannot recover a lost camera roll.

Export people by UUID, relationship, aliases and edit revision; notes by original SHA-256, body and revision (including intentional clears); and face corrections by correction UUID, original hash, normalized box and original frame time. Preserve user-confirmed rejections. Identify the source library and format version. Exclude local URIs, credentials, thumbnails, generated captions and vectors. Explain that the file contains personal names and note text.

On restore, validate the complete file before a transaction. Match accessible originals by hash across filenames and folders. Show counts for linked, waiting for originals and needing review. Keep unmatched records pending and confirm ambiguous face matches. Reimporting the same export is idempotent. Within one library, keep newer edits and cleared-note revisions; on divergent same-revision edits ask the user. Restored annotations enter search only after the user selects eligible albums on the new phone. Keep exclusions active on an existing phone.

Excluding an album removes its eligible search projections when no other authorized copy remains. Rebuilding regenerates projections only from accessible, included content. The authored note stays available in the authorized local viewer. Clearing the note is a separate confirmed edit that saves an empty body at the next revision; old sync batches and backups cannot resurrect it automatically.

### Library scanning, edits and personal context

* Compare each accessible MediaStore URI, size, modification time and available generation marker with its previous scan. Reuse the verified content hash when unchanged. Hash new or changed bytes and invalidate cached markers after MediaStore version resets or uncertain identity. Before publishing analysis, recheck that the input still matches the current copy.
* A changed hash creates a new content version. For photos, use URI continuity and 64-bit perceptual similarity to suggest an edit relationship. Offer “Copy tags from original?” with a preview. Re-detect faces after a crop and ask for confirmation before applying a manual face assignment. Keep the original assignments on any surviving original.
* Pick up to three high-quality reference faces across separate captures, favoring different dates (a week apart when available), poses and lighting. Exclude near-duplicate burst frames. Use fewer crops when distinct examples are unavailable.
* For voice searches, suggest likely names and places from local aliases using normalized spelling, transliteration and phonetic/edit distance. Prefer exact hits. Offer competing candidates as editable chips and keep the spoken transcript editable. Expand “gifting” to giving/handing/present as weaker visual evidence. Let users add or clear a Memory Note on a photo or video. Update its FTS entry atomically, preserve the phone revision across PC upgrades, and include notes in export/restore.
* Show separate evidence lines such as “Rohan seen at 0:05” and “Heard at 1:42: lovely days”. Display only the count the app can access, with “Manage access”. Overnight indexing uses resumable charging-constrained WorkManager batches and exposes progress, pause and resume after interruption.

### A. Media Ingestion & Video Segmentation
* **Supported Formats:** JPEG, PNG, HEIC/HEIF (`pillow-heif`), WebP, MP4, MOV, MKV.
* **Identity Key:** `file_hash` (full SHA-256 computed incrementally during reading) so renamed/moved files aren't duplicated.
* **Video Handling (Timestamp-Accurate Search):**
  * **Visual Keyframes (Long-Video Coverage Policy):** Use `FFmpeg` / `PySceneDetect` for scene-change cuts **plus** an adaptive floor stride (`2s` for clips $\le 5\text{ min}$, `5s` for $5\text{–}20\text{ min}$, `10s` max for $> 20\text{ min}$, plus extra `1.5s` sampling around speech/audio energy peaks) — avoiding a flat 60-frame cap so brief 2-second actions near the beginning, middle, or end of a 1-hour video are not skipped.
  * **Audio & Transcripts:** Extract 16 kHz mono WAV via `FFmpeg`; retain the complete timeline for Whisper (`utterance` rows). For raw sound embeddings alone, split into **20-second overlapping windows** (5s overlap) with `(start_sec, end_sec)`.
  * Each keyframe and audio chunk becomes a row in `video_segments` linked to `media_items`, so search jumps directly to e.g. `01:42` where the transcript matches *"lovely days"*.

### B. Deterministic Metadata: Offline GPS & Day/Night
1. **Offline Reverse Geocoding:**
   * Build `geonames.db` from GeoNames (`cities1000.txt` + `admin1CodesASCII.txt` + `countryInfo.txt`) indexed with **SQLite R-Tree** (`geonames_rtree`).
   * Bounding-box query + Haversine refinement returns `city`, `district/state`, `country`, and alternate names (e.g., `Ayodhya, Uttar Pradesh, India`) in `< 1 ms`.
2. **True Solar Day / Night / Twilight:**
   * Extract `DateTimeOriginal` + `OffsetTimeOriginal` + `GPSInfo` from EXIF (or QuickTime `creation_time` / `location` tags via `ffprobe` for videos).
   * If `OffsetTimeOriginal` is missing (common on Android/cameras), resolve timezone offline using `timezonefinder(lat, lon)` to convert local wall-clock time to **UTC**.
   * Compute solar elevation angle $\theta$ via `astral.sun.elevation(observer, utc_dt)`:
     * $\theta > +6^\circ$: `day`
     * $0^\circ < \theta \le +6^\circ$: `golden_hour`
     * $-6^\circ \le \theta \le 0^\circ$: `twilight` (Civil)
     * $-18^\circ \le \theta < -6^\circ$: `dusk_dawn`
     * $\theta < -18^\circ$: `night`
   * **No-EXIF Fallback (WhatsApp / downloaded images):** Compute mean perceptual luminance ($Y$) + top-sky HSV brightness + zero-shot `EmbeddingGemma 2` similarity against `["outdoor daytime photo", "nighttime dark photo", "indoor artificial lighting"]`, marked `solar_source = 'visual_fallback'`.

### C. Staged PC Pipeline (4 GB VRAM Safe)
1. **Stage 0 — Scanner & Metadata:** Hash files, extract EXIF/video metadata, GeoNames lookup, Solar Day/Night, generate thumbnails (`384px` WebP). *(CPU only, fast)*
2. **Stage 1 — Face Engine:** Load `InsightFace buffalo_l` $\rightarrow$ detect/align faces $\rightarrow$ compute 512d ArcFace vectors $\rightarrow$ match existing known `people` centroids (cosine $\ge 0.45$) or cluster unknowns with `DBSCAN` $\rightarrow$ unload model. *(~1 GB VRAM)*
3. **Stage 2 — Video Speech Engine:** Load `faster-whisper large-v3-turbo` (INT8) $\rightarrow$ transcribe all video audio tracks with segment timestamps & language detection $\rightarrow$ insert into `media_fts` $\rightarrow$ unload model. *(~3.2 GB VRAM)*
4. **Stage 3 — Captioning Engine (Opt-In / Benchmark-Gated):** Note that `gemma3n:e4b` is ~9.8 GB on disk in Ollama; benchmark both `gemma3n:e2b` and `e4b` on the RTX 3050 (4 GB VRAM) and CPU fallback on real photo+video batches first before deciding whether captions are enabled by default or smart-triggered only on tricky scenes. Unload immediately (`keep_alive: 0`).
5. **Stage 4 — Multimodal Vector Engine:** Load `EmbeddingGemma 2` $\rightarrow$ embed photos, video keyframes, video audio chunks, and caption+transcript text $\rightarrow$ retain 768 dimensions + L2 normalize $\rightarrow$ write to `sqlite-vec` $\rightarrow$ unload. Use a text/vision pass with the audio tower disabled, unload it, then a text/audio pass with the vision tower disabled. Start audio batches at one and increase only after measuring headroom. On OOM retry smaller batches, then CPU. Bound temporary files by bytes, release each WAV/frame after its last consumer and generate on demand when the disk budget is tight. [Selective encoder loading](https://huggingface.co/google/embeddinggemma-2)

---

## 5. Shared SQLite Database Schema (`gallery_index.db`)

Designed to run identically on **PC (`sqlite3` + `sqlite-vec`)** and **Android (`ai.sqlite:vector` / Requery `sqlite-android` + `sqlite-vec` + `FTS5` + `R-Tree`)**:

```sql
-- 1. Core Media Table
CREATE TABLE media_items (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    file_hash       TEXT UNIQUE NOT NULL,
    photo_phash     BLOB CHECK (photo_phash IS NULL OR length(photo_phash) = 8),
    capture_time_raw TEXT,
    capture_time_source TEXT,
    media_type      TEXT CHECK(media_type IN ('image', 'video')) NOT NULL,
    width           INTEGER,
    height          INTEGER,
    duration_sec    REAL DEFAULT 0,
    captured_at_utc TEXT,
    lat             REAL,
    lon             REAL,
    place_name      TEXT,       -- e.g. "Ayodhya"
    place_admin     TEXT,       -- e.g. "Uttar Pradesh"
    place_country   TEXT,       -- e.g. "India"
    solar_phase     TEXT,       -- 'day' | 'golden_hour' | 'twilight' | 'dusk_dawn' | 'night' | 'unknown'
    solar_elevation REAL,
    solar_source    TEXT,       -- 'exif_solar' | 'visual_fallback'
    is_screenshot   INTEGER DEFAULT 0, -- 1 = Screenshots album or missing camera EXIF
    burst_group_id  TEXT,              -- Consecutive near-identical photo_phash burst ID
    caption         TEXT,       -- Gemma 3n scene description
    index_tier      TEXT CHECK(index_tier IN ('pending_pc_sync', 'mobile_draft', 'pc_hd', 'excluded')) NOT NULL,
    updated_at      TEXT NOT NULL
);

CREATE TABLE media_copies (
    mobile_uri TEXT PRIMARY KEY,
    media_id INTEGER REFERENCES media_items(id) ON DELETE SET NULL, -- preserved if search analysis is purged
    mediastore_id INTEGER,
    volume_name TEXT,                 -- Android MediaStore.VOLUME_NAME
    bucket_id TEXT,                   -- Android MediaStore.BUCKET_ID (survives folder renames)
    size_bytes INTEGER,
    modified_epoch INTEGER,
    generation_modified INTEGER,
    album TEXT,
    display_name TEXT,
    accessible INTEGER NOT NULL DEFAULT 1
);

-- 2. Video Keyframes & Audio Chunks (for exact timestamp jump)
CREATE TABLE video_segments (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    media_id        INTEGER NOT NULL REFERENCES media_items(id) ON DELETE CASCADE,
    segment_type    TEXT CHECK(segment_type IN ('keyframe', 'audio_chunk', 'utterance')) NOT NULL,
    start_sec       REAL NOT NULL,
    end_sec         REAL NOT NULL,
    transcript      TEXT,
    caption         TEXT
);

-- 3. Unified 768d Multimodal Vector Index (sqlite-vec)
-- vector_type: 'image' | 'keyframe' | 'audio' | 'text_caption'
CREATE TABLE vector_map (
    vec_id          INTEGER PRIMARY KEY AUTOINCREMENT,
    media_id        INTEGER NOT NULL REFERENCES media_items(id) ON DELETE CASCADE,
    segment_id      INTEGER REFERENCES video_segments(id) ON DELETE CASCADE,
    vector_type     TEXT NOT NULL
);
CREATE VIRTUAL TABLE vec_media USING vec0(
    vec_id          INTEGER PRIMARY KEY,
    embedding       float[768] distance_metric=cosine
);

-- 4. Full-Text Search (Captions, Transcripts, Place Names)
CREATE VIRTUAL TABLE media_fts USING fts5(
    media_id UNINDEXED,
    segment_id UNINDEXED,
    place_text,
    caption_text,
    transcript_text,
    people_text,
    memory_note_text,
    tokenize = 'unicode61'
);

-- 5. People, Relationships & Face Clusters
CREATE TABLE people (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    person_uuid     TEXT UNIQUE NOT NULL, -- Stable UUID across PC & Phone
    edit_revision   INTEGER NOT NULL DEFAULT 0,
    display_name    TEXT,                 -- e.g. "Ananya" (NULL if unnamed cluster)
    relationship    TEXT,                 -- e.g. "me" | "sister" | "brother" | "mom" | "dad" | "friend"
    is_self         INTEGER DEFAULT 0,    -- 1 = resolves "me", "I", "myself" in queries
    aliases         TEXT DEFAULT '[]',    -- JSON list: ["didi", "sis", "anu"]
    cover_face_id   INTEGER,              -- Best sharp front-facing face for avatar
    is_ignored      INTEGER DEFAULT 0,    -- 1 = hidden stranger / photobomber
    pc_centroid     BLOB,                 -- 512d float32 (InsightFace)
    mobile_centroid BLOB,                 -- 128d/512d float32 (MobileFaceNet)
    updated_at      TEXT NOT NULL
);

CREATE TABLE faces (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    face_uuid       TEXT UNIQUE NOT NULL, -- Durable observation ID across PC/Phone sync
    media_id        INTEGER NOT NULL REFERENCES media_items(id) ON DELETE CASCADE,
    person_id       INTEGER REFERENCES people(id) ON DELETE SET NULL,
    segment_id      INTEGER REFERENCES video_segments(id) ON DELETE CASCADE,
    cluster_id      INTEGER,
    bbox_norm       TEXT,                 -- JSON [x1, y1, x2, y2] in 0..1
    confidence      REAL,                 -- Detector score (0..1)
    quality_score   REAL,                 -- Sharpness + face size + frontality (cover picker)
    manual_lock     INTEGER DEFAULT 0,    -- 1 = user explicitly assigned/moved; AI never overwrites
    pc_embedding    BLOB,
    mobile_embedding BLOB
);

-- Durable face corrections (survives re-detection / 4K frame order changes)
CREATE TABLE face_corrections (
    correction_uuid TEXT PRIMARY KEY,
    file_hash       TEXT NOT NULL,
    segment_time_sec REAL DEFAULT 0.0,
    bbox_norm       TEXT NOT NULL,        -- JSON [x1, y1, x2, y2]
    person_uuid     TEXT REFERENCES people(person_uuid) ON DELETE CASCADE,
    action          TEXT CHECK(action IN ('assign', 'unassign', 'ignore')) NOT NULL,
    status          TEXT CHECK(status IN ('applied', 'needs_review')) NOT NULL DEFAULT 'applied',
    updated_at      TEXT NOT NULL
);

-- Durable Undo history & "Different Person" rejections (survive restarts & sync)
CREATE TABLE person_edit_log (
    edit_uuid       TEXT PRIMARY KEY,
    action          TEXT NOT NULL,        -- 'name' | 'merge' | 'reassign' | 'hide'
    payload_json    TEXT NOT NULL,        -- Reversible before/after snapshot
    created_at      TEXT NOT NULL,
    reverted_at     TEXT
);

CREATE TABLE person_rejections (
    person_a_uuid   TEXT NOT NULL,
    person_b_uuid   TEXT NOT NULL,
    created_at      TEXT NOT NULL,
    PRIMARY KEY (person_a_uuid, person_b_uuid)
);

CREATE TABLE person_ref_crops (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    person_id       INTEGER NOT NULL REFERENCES people(id) ON DELETE CASCADE,
    source_face_uuid TEXT NOT NULL REFERENCES faces(face_uuid) ON DELETE CASCADE,
    crop_jpeg       BLOB NOT NULL         -- 112x112 aligned face (~4 KB) for mobile vector regeneration
);

-- Per-stage outcomes. reason records conditions such as missing GPS or silent audio.
CREATE TABLE processing_status (
    media_id INTEGER NOT NULL REFERENCES media_items(id) ON DELETE CASCADE,
    stage TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('pending','running','done','skipped','failed')),
    producer_version TEXT NOT NULL,
    settings_digest TEXT NOT NULL, -- preprocessing, prompts and upstream stage recipes
    input_kind TEXT NOT NULL CHECK(input_kind IN ('original','proxy')),
    reason TEXT,
    updated_at TEXT NOT NULL,
    PRIMARY KEY(media_id, stage)
);

-- Phone-authored notes travel with user edits. A cleared note keeps its revision.
CREATE TABLE memory_notes (
    file_hash TEXT PRIMARY KEY NOT NULL, -- portable original SHA-256, survives analysis rebuild
    body TEXT NOT NULL,
    revision INTEGER NOT NULL
);

-- Durable per-peer ledger. On Android, committed is the receipt.
CREATE TABLE sync_batches (
    device_id TEXT NOT NULL,
    batch_id TEXT NOT NULL,
    created_at TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('receiving','processing','ready','committed','acked','cancelled')),
    delta_sha256 TEXT,
    PRIMARY KEY(device_id, batch_id)
);
CREATE TABLE sync_uploads (
    device_id TEXT NOT NULL,
    batch_id TEXT NOT NULL,
    original_sha256 TEXT NOT NULL,
    payload_sha256 TEXT NOT NULL,
    payload_bytes INTEGER NOT NULL CHECK(payload_bytes >= 0),
    durable_offset INTEGER NOT NULL CHECK(durable_offset BETWEEN 0 AND payload_bytes),
    PRIMARY KEY(device_id,batch_id,original_sha256),
    FOREIGN KEY(device_id,batch_id) REFERENCES sync_batches ON DELETE CASCADE
);

-- Excluded private albums (keyed by device + storage volume + MediaStore bucket_id so renames/collisions are safe)
CREATE TABLE excluded_albums (
    device_id       TEXT NOT NULL,
    volume_name     TEXT NOT NULL,
    bucket_id       TEXT NOT NULL,
    album_name      TEXT NOT NULL,
    excluded_at     TEXT NOT NULL,
    PRIMARY KEY (device_id, volume_name, bucket_id)
);

-- Privacy Rule: "Remove smart search data" vs "Remove a library entry"
-- Removing smart search data runs inside ONE atomic transaction:
--   Apply a content-wide purge only after the last eligible copy is excluded.
--   Clear cover pointers, rebuild affected centroids from eligible faces, and prevent
--   undo, restore or stale deltas from making excluded observations searchable.
--   Keep authored corrections and notes outside the derived search index.
--   1. DELETE FROM media_fts WHERE media_id = ?;  (FTS5 has no FK cascade!)
--   2. DELETE FROM vec_media WHERE vec_id IN (SELECT vec_id FROM vector_map WHERE media_id = ?);
--   3. DELETE FROM vector_map / video_segments / faces / processing_status WHERE media_id = ?;
--   4. Clear derived captions, coordinates, place and solar tags; mark the content excluded.
--   5. Preserve accessible media_copies rows so the user's local original file stays browsable.

-- 6. Sync Tracking
CREATE TABLE sync_state (
    device_id       TEXT PRIMARY KEY,
    last_sync_utc   TEXT NOT NULL,
    last_schema_ver INTEGER NOT NULL
);
```

---

## 5.5 People, Face Naming, Relationships & Editing Lifecycle

Because queries like *"me gifting my sister a book"* and *"video of my brother telling lovely days"* depend on knowing **who is who**, the People pipeline is designed like Google Photos / Immich — with added **relationship + alias resolution** and **manual lock protection**:

### 1. Automatic Face Filtering & Pre-Clustering With Unique IDs (Zero Clutter)
* **Every Cluster Gets a Unique `person_uuid` Upfront (Even Before Naming!):** During initial PC indexing, every recurring face cluster ($\ge 2$ photos) automatically receives a permanent `people` row with a unique **`person_uuid`**, its `pc_centroid`, its `cover_face_id`, and 1–3 `112×112` `person_ref_crops` (~4 KB each) — **even if `display_name` is still `NULL`**. That way you do NOT have to name everyone on Day 1: you can name `"Me"`, `"Sister"`, and `"Brother"` today, and slowly name friends like `"Kabir"` months later offline on your phone — and all 2 years of Kabir's old + new photos are already grouped under his `person_uuid`!
* **Crowd / Blur Rejection:** During detection, faces smaller than `40×40 px` or below `det_score < 0.65` are discarded so background tourists in Ayodhya don't create hundreds of junk clusters.
* **Cover Avatar Selection:** For every person cluster, `quality_score` ranks faces by `(face_area × sharpness × frontality_from_landmarks)` so the People grid shows a crisp, front-facing portrait instead of a blurry side profile.
* **2-Tier People List:** Clusters with $\ge 3$ photos appear in the main **People** grid sorted by photo count; 1–2 photo appearances sit in a collapsible **"More / Rare Faces"** drawer so naming your core family takes ~60 seconds.

### 2. Naming a Face, Setting Relationship & Aliases
In the Android Gallery, tapping any unnamed cluster (or tapping a face bounding box directly inside a photo) opens the **Person Editor**:
* **Display Name:** e.g. `"Ananya"`
* **Relationship Chip:** `Me (Self)` | `Sister` | `Brother` | `Mom` | `Dad` | `Spouse` | `Friend` | `Cousin` | `Custom`
* **Auto-Generated + Editable Aliases:** Choosing `Sister` automatically pre-fills `["sister", "sis", "didi", "behen"]` (editable). Choosing `Me` sets `is_self = 1` and maps `["me", "i", "myself", "mera"]`.
* **Multiple People with the Same Relationship:** If you have two sisters (`"Ananya"` and `"Riya"`), both have `relationship = 'sister'`.
  * Querying `"my sister"` matches `person_id IN (Ananya, Riya)` (returns photos with either sister!).
  * Querying `"Ananya"` matches `person_id = Ananya` only.
* **Instant FTS Sync:** Every save/rename immediately updates `media_fts.people_text` for all photos containing that `person_id`, so full-text search also finds them immediately.

### 3. Fixing Mistakes: Durable Face Corrections, Merge, Reassign, Undo & Rejections
1. **Merge Clusters & Durable Undo (`person_edit_log`):**
   * User selects 2+ clusters $\rightarrow$ taps **Merge** $\rightarrow$ writes a reversible snapshot into `person_edit_log` *before* moving `faces` and retiring the source `people` row, so the 10-second `UNDO` toast and *"Recent Changes"* restore survive app restarts and PC syncs.
2. **Wrong Face in a Cluster (`face_corrections` Reconciliation):**
   * Tapping a face $\rightarrow$ **"Not [Name]?"** saves a durable **`face_corrections`** record keyed by `(file_hash, segment_time_sec, bbox_norm)` + sets `faces.manual_lock = 1`.
   * **Reconciliation on PC 4K Upgrade / Restore:** Incoming face detections match saved `face_corrections` by same `file_hash`, nearest timestamp (`<= 1.0s`), and bounding-box IoU (`>= 0.50`). If ambiguous (e.g., two faces overlap or missing in re-detection), it stays `status = 'needs_review'` for user confirmation instead of silently dropping!
3. **"Different Person" Rejections (`person_rejections`):**
   * Tapping **"No, different person"** on *"Is this also Ananya?"* writes `(person_a_uuid, person_b_uuid)` to `person_rejections` so that lookalike suggestion never returns after restart or sync.
4. **Hide Strangers / Photobombers:**
   * Tap **"Hide Person"** $\rightarrow$ sets `is_ignored = 1`. Keeps the cluster hidden from the People UI while retaining its centroid so newly added photos of that same stranger stay hidden automatically.

### 4. Two-Way Sync of People Edits (PC $\leftrightarrow$ Phone)
* Every person uses a globally unique **`person_uuid`** (UUIDv4) so edits made offline on your phone never collide with PC IDs.
* **Conflict Resolution Rules on Sync:**
  * Android owns names, aliases, relationships and hidden status. Increment the phone-authored person revision for each edit. A PC delta can add analysis but must preserve any newer phone revision, even when the PC clock is ahead.
  * Face assignments with `manual_lock = 1` **always override** automatic AI clustering (`manual_lock = 0`).
  * After merging phone edits on PC, PC refreshes `pc_centroid` + `person_ref_crops` (1–3 `112×112` JPEGs per person) and sends them back so the phone updates its `mobile_centroid`s automatically.

### 5. What Happens When a Brand-New Person Appears Later? (Zero Redo!)
Suppose a new friend (*"Kabir"*) appears in new photos with you next month:
1. **You are already recognized automatically:** Your existing named family (`Me`, `Sister`, `Brother`) stay locked in `people`. In any new photo with you + Kabir, your face matches your saved `centroid` automatically — **you never re-name yourself or anyone else**.
2. **Only Kabir's face becomes a new Unnamed Cluster:** Unmatched faces are checked against each other; if there's 1 photo it waits in *"Rare / Recent Faces"* (or you tap his face directly inside the photo), and once named `"Kabir"` (`Friend`), he's saved permanently.
3. **Instant Retroactive Group Link vs. Ungrouped Face Sweep:**
   * **Offline on save:** Naming an already-clustered group (`person_uuid`) links all photos in that group and updates `media_fts.people_text` on the phone; the PC receives revisions at sync.
   * **Ungrouped Singleton Sweep (PC or Hybrid `MobileFaceNet` Only):** Sweeping *other* ungrouped 1-photo faces (`WHERE person_id IS NULL`) requires face embeddings (`pc_embedding` on PC, or `mobile_embedding` if Hybrid/Standalone mode generated them). In **Fast & Light (Lite)** mode where `pc_embedding` is stripped, the phone immediately names the cluster and queues ungrouped-face sweeping for the next PC sync (`"Named! Any stray ungrouped photos will be checked on next PC sync"`).

---

## 6. Query Resolution & Hybrid Ranking Engine

Consider the user query:
> *"me with my sister in Ayodhya on a boat at night"* or *"me gifting my sister a book"* or *"video of my brother telling lovely days"*

### Step 1: Voice Input (Optional) & Mishearing Correction
* Mic audio (16 kHz mono PCM) $\rightarrow$ Silero VAD $\rightarrow$ `whisper.cpp base` $\rightarrow$ text query.
* **Non-Silent Phonetic / Edit-Distance Chips:** Suggests likely `people` names, aliases, and `place_name`s (e.g., **"Did you mean Kabir?"** when `"Cab here"` could mean Kabir or Kabeer) as editable chips, preferring exact hits and always keeping the original spoken transcript editable.

### Step 2: Query Understanding (Hybrid Parser)
A fast local parser (deterministic rules + `people` dictionary + action synonyms + optional `Gemma 3n-E2B` JSON extractor) decomposes the query into:
* **People Slots:** `"me"` $\rightarrow$ `person_id=1`; `"sister"` / `"didi"` $\rightarrow$ `person_id=2`; `"brother"` $\rightarrow$ `person_id=3`.
* **Location Slot:** `"Ayodhya"` $\rightarrow$ `place_name LIKE '%Ayodhya%'`.
* **Time/Lighting Slot:** `"night"` $\rightarrow$ `solar_phase IN ('night', 'twilight')`; `"day"` $\rightarrow$ `'day'`.
* **Media Type Hint:** `"video of..."` $\rightarrow$ prefer `media_type = 'video'`.
* **Dates (Optional):** `"last Diwali"`, `"2024"`, `"March"` $\rightarrow$ date range filter on `captured_at_utc`.
* **Action Synonyms & Semantic Core:** Expands `"gifting"` $\rightarrow$ `giving / handing / present` as weaker visual evidence alongside `"boat ride"`, `"telling lovely days"` $\rightarrow$ embedded with `EmbeddingGemma 2` (`task: search query | text: ...`), and searches `memory_notes` via `media_fts.memory_note_text`.

### Step 3: Multi-Signal Retrieval + Reciprocal Rank Fusion (RRF)
1. **Candidate Filtering / Smart Partial Matches:**
   * Hard/soft match `people` (`media_id` contains *all* requested `person_id`s gets strong boost; partial match gets smaller boost).
   * Location & Solar Phase act as **high-weight boosts + optional strict toggle**.
   * **Anti-Junk Fallback Rule:** Only display fallback results when there is named evidence worth showing (e.g., *"Ananya and a boat · location unknown"*). When evidence is weak, suggest **"Try removing Ayodhya"** instead of filling the grid with unrelated photos.
2. **3 Parallel Retrieval Lists:**
   * **Visual Vector (`vec_media` where `vector_type IN ('image', 'keyframe')`):** Matches *"on a boat"*, *"gifting a book"*.
   * **Audio + Transcript Vector (`vec_media` where `vector_type IN ('audio', 'text_caption')`):** Matches *"telling lovely days"* even if phrased slightly differently.
   * **Keyword/Phrase (`media_fts` sorted by `bm25(media_fts) ASC`):** Remember that **SQLite FTS5 `bm25()` returns negative numbers where smaller/more-negative = better match**. Never add raw `bm25()` to positive similarity scores! Sort FTS hits by `bm25(media_fts) ASC` to obtain rank $r_{\text{fts}}(m)$, then fuse via RRF ($\frac{1}{k + r_{\text{fts}}(m)}$).
3. **Final Fusion Score & Result De-Cluttering:**
   $$\text{Score}(m) = w_{\text{vis}} \cdot \text{RRF}_{\text{vis}}(m) + w_{\text{aud}} \cdot \text{RRF}_{\text{aud}}(m) + w_{\text{fts}} \cdot \text{RRF}_{\text{fts}}(m) + w_{\text{face}} \cdot \text{PeopleMatch}(m) + w_{\text{geo}} \cdot \text{GeoMatch}(m) + w_{\text{time}} \cdot \text{SolarMatch}(m) - w_{\text{ss}} \cdot \text{IsScreenshot}(m)$$
   * **Screenshot Down-Ranking:** Non-camera screenshots (`is_screenshot = 1`) are penalized by default unless the user taps **`[Include screenshots]`** or explicitly searches *"screenshot"*.
   * **Burst-Shot Collapse:** Multiple high-scoring hits sharing a `burst_group_id` (consecutive shots within `<= 10s` and `photo_phash` Hamming distance `<= 6`) collapse into 1 representative card with a `"N similar"` expandable badge.
4. **Result Output:** For videos, rank utterances alongside face observations near the same time. Show separate evidence lines such as **"Heard 'lovely days' at 1:42 · Rohan seen at 0:05"**. A face elsewhere in the clip only supports a whole-video match. Attach `best_segment_start_sec` so tapping opens playback right at that moment.

---

## 7. Two-Way Delta Sync Protocol (Local Wi-Fi / USB)

* **Transport, Encrypted Local Wi-Fi (TLS Pinning) & Multi-Phone Isolation (Shared Family PC):**
  * PC runs a local `FastAPI` sync server (`0.0.0.0:8765`) over **HTTPS (`tls_sha256` pinned self-signed cert)** wrapped in a **1-click Windows Desktop / System Tray App** (zero watched PC folders, zero end-user PC gallery browser), discoverable via **mDNS (`_aigallery._tcp`)** + **QR code** (pairing IP, port, `tls_sha256` cert fingerprint, bearer token), or USB (`adb reverse`). Android pins exclusively to `tls_sha256` so photos and transcripts never travel unencrypted on shared Wi-Fi.
  * **Per-Device Isolation (`pc_data/<device_id>/`):** Every paired phone gets its own isolated SQLite workspace, `person_uuid` namespace (so Phone A's `"Me"` and Phone B's `"Me"` never collide), staging directory, and auth token. `Forget this PC` / `Revoke` deletes that phone's entire workspace, tokens, and cached deltas cleanly.
  * **Album Eligibility Race Guard:** Phone checks `(volume_name, bucket_id) NOT IN excluded_albums` **both before uploading** AND **before committing returned PC delta results** (so excluding an album mid-batch discards any pending delta for that album before commit). Cross-album duplicate hashes respect excluded-album boundaries cleanly.
* **Pairing vs. Automatic Transfers (Shared Family PC Safety):**
  * Pairing with a PC does **not** silently enable ongoing background uploads. After pairing, explicitly ask: *"Automatically process new photos on [PC Name] while charging?"*
  * Settings always display: **paired PC name**, **selected albums**, **last transfer time**, **Pause auto-sync**, and **Forget this PC**, plus a plain disclosure that temporary copies are sent to that computer for processing.
* For a long transfer started from the visible app, use a user-initiated data transfer job on Android 14+ and an eligible foreground transfer with progress and cancellation on older supported releases. Persist progress across suspension. [Android transfer guidance](https://developer.android.com/develop/background-work/background-tasks/uidt)
* Upload chunks by explicit byte offset. The host acknowledges only durably written bytes, reports the next offset on reconnect, and verifies final length and SHA-256 before processing. Resume retained partials; expire abandoned uploads. Verify the immutable delta digest before phone commit and reject reuse of a batch ID with different content.
* Offer optional 720p video plus audio over Wi-Fi. Preserve orientation, original timeline and source metadata. Keep original and payload hashes separate and mark each proxy-derived stage. Show reduced face/detail accuracy and phone transcode cost before starting. Allow later original-quality processing to replace proxy results for the same content.
### Batch lifecycle

| Step | Local endpoint | Behavior |
| --- | --- | --- |
| Pair and resume | `POST /sync/handshake` | Before any media or edits, exchange supported protocol and delta-schema ranges plus supported embedding profiles (model revision, preprocessing, dimension, normalization and dtype). Select a mutually readable tuple and bind it to the batch ID. If none exists, identify which app needs updating, transfer zero media bytes and keep the active offline index intact. Recheck the tuple on resume before accepting more bytes. Return retained upload offsets and available result digests so the phone can resume after either device restarts. |
| Send inputs and edits | `POST /sync/upload-drafts` | Upload original bytes by default, or the chosen video proxy. Include source hash, payload hash and offset. Send phone-authored names, face corrections and note revisions even in an edits-only batch. |
| Process | `POST /sync/trigger-upgrade` | Reuse current analysis. Schedule missing stages and requested quality or model upgrades. Repeating the request for a ready batch returns its existing result. |
| Download results | `GET /sync/pull-delta` | Return the immutable batch delta and digest. Deliver derived metadata and reference crops. Keep Android media URIs local. |
| Commit and acknowledge | `POST /sync/ack` | The phone verifies the digest and commits the analysis and receipt together, preserving current user edits. It acknowledges the batch ID and digest after commit. If the reply is lost, acknowledge again from the receipt. The PC can release the result payload after acknowledgment. |

PC scratch files can be released after their last processing stage. Incomplete uploads can resume until cancellation or expiry. The retained result delta supports delivery retries after the temporary media has been removed.

---

## 7.5 Mobile App Modes & Modular AI Add-On Packs (Zero Bloat)

Not every user wants ~650+ MB of indexing models sitting on their phone. On first launch (and anytime under **Settings $\rightarrow$ AI Add-Ons & Mode**), the phone lets you pick a preset mode or toggle individual add-ons — **while always keeping full natural-language understanding & offline DB search active**:

### 3 App Modes
| Mode | Who It's For | Models Downloaded on Phone | Total Download | Search Capabilities Offline |
| :--- | :--- | :--- | :--- | :--- |
| **1. PC-Sync Lite (Recommended)** | You index on PC & want tiny phone footprint | **Text Search Core (`text-270m`, ~165 MB)** *(+ optional Voice Pack)* | **~165 MB** *(or ~313 MB w/ Voice)* | **100% full vague human-language search** (*"me gifting my sister a book"*, *"brother telling lovely days"*, *"ayodhya night boat"*) over all PC-synced photos & videos! |
| **2. Hybrid (PC-Sync + New Phone Photos)** | You want new phone photos searchable tonight before PC sync | **Omnimodal Indexer (`740m`, ~485 MB)** *(replaces `270m`!)* + **Face Pack (~6 MB)** + **GeoNames (~20 MB)** + optional Voice | **~511 MB** *(~659 MB w/ Voice)* | Full offline search + overnight `mobile_draft` indexing of new phone camera photos/videos, auto-upgraded to `pc_hd` on next PC sync. |
| **3. Standalone Phone-Only** | No PC at all | Same as Hybrid Mode | **~511–659 MB** | Indexes everything directly on phone while charging. |

### Individual Toggleable Add-On Packs (`ModelManager`)
1. **Smart Language Search Core (`embeddinggemma-2-text-270m.litertlm`, ~165 MB):**
   * *Default Base Pack* for Mode 1. Runs in ~191 MB RAM. Converts any long, short, or vague human sentence into the 768d vector space used by the synced SQLite `vec_media` table, paired with the deterministic `query_parser` (People + Relationships + Places + Day/Night) and `FTS5` BM25.
   * **Zero-Model Emergency Fallback:** Even before downloading `text-270m` (or if uninstalled), the app still queries `people`, `place_name`, `solar_phase`, `captions`, and `transcripts` via SQL + `FTS5` keyword matching!
2. **Offline Voice & Video Speech Pack (`whisper.cpp ggml-base.bin` + Silero VAD, ~148 MB):**
   * *Optional Toggle.* Powers **both** offline spoken search queries (Mode 1/2/3) **and** on-device video audio transcription during Mode 2/3 draft/standalone indexing. If skipped, typed search still works 100% offline.
3. **On-Device Photo/Video Indexer Pack (`embeddinggemma-2-740m.litertlm`, ~485 MB):**
   * *Optional Toggle.* Automatically replaces Pack 1 (`text-270m`) so you never store duplicate weights! Unlocks overnight `mobile_draft` indexing for newly taken phone media.
4. **On-Device Face Recognition Pack (`BlazeFace/YuNet + MobileFaceNet`, ~6 MB):**
   * *Optional Toggle.* Uses PC-synced `person_ref_crops` to tag your family in brand-new phone photos offline.
5. **Offline Place Names Pack (`geonames.db`, ~15–30 MB):**
   * *Optional Toggle.* Only needed if Mode 2/3 indexes new GPS photos offline (in Mode 1, PC already saved `place_name` in `gallery_index.db`!).
6. **Pro AI Query Refiner (`Gemma 3n-E2B` LiteRT, ~2 GB):**
   * *Off by default.* Optional toggle for 8 GB+ RAM flagship phones if you want local LLM rewriting of ultra-complex queries (not required—Mode 1's `query_parser` + `text-270m` handles human queries at < 200 MB RAM).

> **Smart Switching:** Switching from **Hybrid $\rightarrow$ PC-Sync Lite** deletes the ~485 MB `740m` + Face packs cleanly to reclaim storage, downloads/keeps only `text-270m` (~165 MB), and keeps all your synced `gallery_index.db` data intact!

---

## 7.6 Progressive Disclosure, Accessibility & Safe Sharing UX

All technical terms (`LiteRT`, `270M/740M`, `pc_hd`, `mobile_draft`, `RRF`, `sqlite-vec`) stay hidden from end users.

1. **Value-First Onboarding ("Try Before Setup"):**
   * Show accessible `MediaStore` photos in the timeline **immediately** on first launch — before asking users to choose a mode, download models, or pair a PC.
   * Offer **"Try smart search on one album"** first; once they see it find a real memory, offer **"Use my PC to organize the rest"** (`Fast & Light` / `Smart Away From PC` / `Phone Only`).
2. **One Familiar Layout + Accessibility (No Multi-Mode UI Clutter):**
   * Keep one clean Google Photos–style layout rather than separate beginner/pro app modes.
   * Provide a **Larger thumbnails** toggle, clearly labeled bottom **Voice Search** mic button, full support for Android system font scaling & TalkBack screen readers, starter chips (`🌙 Night Memories`, `📍 Ayodhya`, `🎬 Spoken Moments`, `📅 On This Day`), **"Add a memory note"** directly on every photo/video, and technical match evidence (*"Why did this match?"*, face box editor) tucked under `•••`.
3. **Album Privacy (`Exclude from smart gallery`):**
   * Any album can be marked **Exclude from smart gallery** (`excluded_albums`), immediately blocking it from PC transfers, search results, home suggestions, and face-naming prompts. If an album was previously indexed, explain and offer removing its existing index entries without deleting original files.
4. **"Lazy" Face Naming & 10-Second Undo:**
   * Occasional 1-tap home nudges (*"Seen in 85 photos — Who is this?"* with big chips `Me | Sister | Brother | Mom | Dad | Friend | Skip`), lookalike confirmation (*"Is this also Ananya?"*), voice naming (*"This is my sister Ananya"*), and a 10-second **`UNDO`** toast + Recent Changes history.
5. **Safe Timestamped Video Sharing (`Media3 Transformer`):**
   * Tapping **Share** on a video search result clearly displays **"Share full video · 20 min"** vs **"Share this moment (01:38 – 01:48)"** with an inline clip preview and draggable start/end handles so users never accidentally send an entire 20-minute private video when they meant a 10-second quote.

---

## 8. Planned Repository Structure

```text
ai-gallery/
├── BLUEPRINT.md                  # Architecture specification (this file)
├── UI_AND_FEATURE_SPEC.md        # Screen-by-screen wireframes, button placements & UX states
├── TASKS.md                      # Detailed task breakdown & verification tests
├── shared/                       # CONTRACT ONLY (no code imports between App 1 & App 2)
│   ├── schema.sql                # Unified SQLite + sqlite-vec + FTS5 schema
│   ├── query_parser_rules.json   # Relationship & time-of-day synonyms
│   └── sync_protocol.md          # OpenAPI / delta payload spec
├── pc_engine/                    # APP 1: Standalone Windows PC Helper (Python + Tray UI)
│   ├── pyproject.toml            # Managed via uv
│   ├── config.py                 # Hardware profiles (rtx3050_4gb / cpu)
│   ├── geo/
│   │   ├── build_geonames_db.py  # Downloads & builds offline R-Tree GeoNames DB
│   │   └── solar_time.py         # timezonefinder + astral Day/Night classifier
│   ├── pipeline/
│   │   ├── scanner.py            # Hashing, EXIF, FFmpeg keyframe & audio extract
│   │   ├── stage1_faces.py       # InsightFace buffalo_l + DBSCAN clustering
│   │   ├── stage2_speech.py      # faster-whisper large-v3-turbo INT8
│   │   ├── stage3_captions.py    # Gemma 3n via Ollama (optional/smart)
│   │   └── stage4_embeddings.py  # EmbeddingGemma 2 (native 768d) + sqlite-vec
│   ├── search/
│   │   ├── query_parser.py       # People, geo, solar, media_type, semantic split
│   │   └── hybrid_ranker.py      # RRF + BM25 + metadata fusion
│   ├── sync/
│   │   ├── server.py             # FastAPI sync & local prototype web API
│   │   └── bundle_exporter.py    # Exports phone-ready SQLite + ref crops
│   ├── desktop_tray/             # 1-click Windows Desktop / System Tray UI (no CLI)
│   └── tests/                    # pytest unit, integration & VRAM tests
└── android_app/                  # APP 2: Standalone Native Android App (Kotlin + Jetpack Compose)
    ├── app/build.gradle.kts      # litertlm-android, ai.sqlite:vector, Media3, WorkManager
    └── app/src/main/
        ├── cpp/                  # whisper.cpp NDK JNI wrapper + Silero VAD
        └── java/com/aigallery/
            ├── ai/               # ModelManager (Add-On Packs), LiteRtEmbeddingEngine, WhisperStt, FaceDraft
            ├── db/               # SQLite + sqlite-vec + FTS5 + GeoNames R-Tree
            ├── media/            # MediaStoreScanner + ClipExporter (Media3 Transformer moment trim)
            ├── search/           # QueryParser + HybridRanker (RRF + BM25)
            ├── indexing/         # WorkManager mobile_draft overnight worker + NOAA Solar
            ├── sync/             # NsdManager / CameraX QR pairing + delta sync client
            └── ui/               # Compose UI: Gallery, Search/Voice, People Editor, Add-Ons, ExoPlayer
```

---

## 9. External Prerequisites & Licensing Checklist

1. **Hugging Face Account + Gemma Terms:** Accept Google's Gemma license on `google/embeddinggemma-2` and `litert-community/embeddinggemma-2-*` (Apache 2.0 for EmbeddingGemma 2; Gemma Terms of Use for Gemma 3n).
2. **Face Recognition Licensing (`InsightFace buffalo_l`):** Note that pretrained **`InsightFace buffalo_l` weights are licensed for non-commercial research only** (InsightFace requires separate commercial licensing). Before shipping any commercial or public distributed installer, either obtain a commercial license or swap to commercially permissive Apache-2.0/MIT pretrained face weights.
3. **PC Tools:** Python 3.11+, `uv`, `FFmpeg` (on PATH), CUDA 12.x drivers (already present on RTX 3050), and `Ollama` (for benchmarking `gemma3n:e2b` / `e4b`).
3. **Offline Geo Data:** GeoNames `cities1000.zip` + `admin1CodesASCII.txt` + `countryInfo.txt` (CC-BY 4.0, free offline download).
4. **Android Permissions:**
   * `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `ACCESS_MEDIA_LOCATION` (required for GPS EXIF on Android 10+!), `RECORD_AUDIO`, `CAMERA` (QR sync), `FOREGROUND_SERVICE_DATA_SYNC`.
