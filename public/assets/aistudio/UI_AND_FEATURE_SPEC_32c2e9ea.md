# AI Gallery — Complete UI, Feature & Button Specification

> **Purpose:** Implementation-ready UI & feature specification for **two completely separate applications**:
> * **Part A — App 1 (`android_app/`):** Native Android Gallery App (Kotlin + Jetpack Compose — Screens 1–7).
> * **Part B — App 2 (`pc_engine/desktop_tray/`):** Windows PC Helper Tray App (System Tray + Status Window — Screen 8).
>
> Both apps share **zero UI code** and communicate only over the local Wi-Fi/USB sync API (`shared/sync_protocol.md`).

---

## Quick Comparison: Which App Has What UI?

| Feature / Screen | **Android App (`android_app/`)** | **Windows PC Helper (`pc_engine/`)** |
| :--- | :--- | :--- |
| Photo & video grid, ExoPlayer, clip trimmer | ✅ Full gallery & viewer | ❌ None (phone owns originals) |
| Voice & text search, query chips, memory notes | ✅ 100% offline search | ❌ None in end-user UI (`--dev-preview` only) |
| People naming, relationships, merge, undo | ✅ Full UI & nudges | ❌ Headless computation only |
| QR Pairing | ✅ CameraX QR Scanner | ✅ Displays QR / PIN for phones |
| Batch status, GPU/CPU toggle, phone revoke | ✅ Sync controls per PC | ✅ Tray icon + 1 simple status window |

---

## Part A — Android App (`android_app/` — Kotlin + Jetpack Compose)

### 1. Global UI Rules & Accessibility Baseline (Android)

* **No Technical Jargon Anywhere in End-User UI:** Never display `LiteRT`, `270M`, `740M`, `pc_hd`, `mobile_draft`, `RRF`, `BM25`, `sqlite-vec`, `ONNX`, or `DBSCAN` in user-visible screens.
* **Single Familiar Layout (No Multi-Mode UI Clutter):** One Google Photos–style layout across all users, paired with:
  * **Larger Thumbnails Toggle** (`2 columns` big cards vs `4 columns` dense grid) directly in the top bar.
  * **Android System Font Scaling + TalkBack Semantics:** Every icon-only button (`Voice`, `Share`, `Memory Note`, `More`, `Undo`) must have explicit `contentDescription` and minimum `48dp × 48dp` touch targets.
* **Progressive Disclosure:** Technical details (*"Why did this match?"*, bounding-box face editor, stage status, file hash) live strictly inside the `•••` / Info sheet of a photo or video.

---

## 2. Top-Level Navigation Map (Android)

```text
Bottom Navigation Bar (always visible on top-level tabs):
┌──────────────┬──────────────┬──────────────┬──────────────┐
│  🖼️ Photos   │  🔍 Search   │  👤 People   │  📁 Albums   │
└──────────────┴──────────────┴──────────────┴──────────────┘

Top App Bar (shared across top-level tabs):
┌───────────────────────────────────────────────────────────┐
│  AI Gallery (1,240)       [⊞/⊟ Size]  [☁️/💻 Sync]  [⚙️]  │
└───────────────────────────────────────────────────────────┘
```

| Route ID | Screen Name | Entry Points |
| :--- | :--- | :--- |
| `route/photos` | Immediate Timeline & Home | App launch, Bottom Tab 1 |
| `route/search` | Text & Voice Search | Bottom Tab 2, Tap starter pill or search prompt |
| `route/people` | People & Relationships Grid | Bottom Tab 3 |
| `route/person_detail/{uuid}` | Person Album & Lookalike Review | Tap any person card on `People` |
| `route/albums` | Device Albums & Privacy Exclusions | Bottom Tab 4 |
| `route/viewer/{mediaId}?t={sec}` | Photo & Video Viewer + Evidence | Tap any grid thumbnail |
| `route/settings` | Modes, Add-Ons, PC Sync & Backup | Top-right `⚙️` Gear OR Sync status pill |
| `route/pair_pc` | QR Scanner / PIN / USB Pairing | `[Pair with Windows PC]` on `Settings` |

---

## 3. Screen-by-Screen Wireframes, Buttons & Interactions

### Screen 1: `PhotosScreen` (`route/photos`)

**Goal:** Show accessible photos immediately on launch **before** asking for model downloads, mode selection, or PC pairing.

```text
┌─────────────────────────────────────────────────────────┐
│ AI Gallery (1,240)           [⊞ Grid] [💻 Ready] [⚙️]   │
├─────────────────────────────────────────────────────────┤
│ 📷 Access: "120 items available"       [Change selection] │
├─────────────────────────────────────────────────────────┤
│ ✨ Try-Before-Setup Card (ONLY when nothing indexed):   │
│ "Find moments like 'boat in Ayodhya' without cloud."    │
│  [Try smart search on one album]            [Not now]   │
├─────────────────────────────────────────────────────────┤
│ 👤 Lazy Face Nudge Card (max 1/session, non-excluded):  │
│  (Face)  "Seen in 85 photos — Who is this?"             │
│  [Me] [Sister] [Brother] [Mom] [Dad] [Friend] [Skip]    │
├─────────────────────────────────────────────────────────┤
│ Today                                                   │
│ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐    │
│ │          │ │    ▶0:42 │ │          │ │          │    │
│ └──────────┘ └──────────┘ └──────────┘ └──────────┘    │
│ 14 Nov 2024 · Ayodhya                                   │
│ ┌──────────┐ ┌──────────┐ ┌──────────┐ ┌──────────┐    │
│ │   🌙     │ │   🌙     │ │    ▶4:12 │ │          │    │
│ └──────────┘ └──────────┘ └──────────┘ └──────────┘    │
├─────────────────────────────────────────────────────────┤
│  [🖼️ Photos]   [🔍 Search]   [👤 People]   [📁 Albums]  │
└─────────────────────────────────────────────────────────┘
```

**Button Locations & Actions:**
* **Top-Right `[⊞ / ⊟ Grid]`:** Toggles `2-column Larger Thumbnails` $\leftrightarrow$ `4-column Standard Grid` (persisted in `DataStore`).
* **Top-Right `[💻 Sync Pill]`:** Shows live state (`PC Offline` / `Syncing 45%` / `3 new ready for PC`). Tapping opens PC Sync sheet or navigates to `route/settings#sync`.
* **Top-Right `[⚙️ Settings]`:** Navigates to `route/settings`.
* **Selected Media Banner `[Change selection]` (Android 14+ partial access):** Shows exact available photo+video count (`"120 items available · Change selection"`) so users can add 5 more photos/videos without being pushed toward full-library or GPS permissions. Location permission (`ACCESS_MEDIA_LOCATION`) is requested separately only when enabling offline GPS place tagging.
* **Try-Before-Setup `[Try smart search on one album]`:** Opens simple Album Picker sheet (excluding excluded albums), then offers a clear choice:
  * **`[Analyze on This Phone]`** — downloads the on-device indexer, analyzes only that 1 album locally with a live progress bar, and enables visual/moment search as results arrive.
  * **`[Analyze via Home PC]`** — pairs with PC, processes that 1 album first, and streams results back right away.
  * Once the user searches a real memory in that album, offers *"Organize the rest of my library"*.
* **Lazy Face Nudge Chips:**
  * `[Me]` sets `is_self = 1`, `relationship = 'me'`, opens quick name input (optional) + saves immediately with 10s `UNDO` snackbar.
  * `[Sister]` / `[Brother]` / `[Mom]` / `[Dad]` / `[Friend]` opens minimal inline name field + saves with auto-aliases + 10s `UNDO`.
  * `[Skip]` dismisses this face nudge for 14 days.

---

### Screen 2: `SearchScreen` (`route/search`)

**Goal:** Effortless search for elders, typos, Hinglish, voice, and vague multi-part sentences — with zero silent overwriting and zero junk fallback flooding.

```text
┌─────────────────────────────────────────────────────────┐
│ [←]  Ask or search ("boat in Ayodhya"...)          [×]  │
├─────────────────────────────────────────────────────────┤
│ Starter Chips (when query is empty):                    │
│ [🌙 Night Memories] [📍 Ayodhya] [🎬 Spoken Moments]    │
│ [👨‍👩‍👧 Family] [📅 On This Day]                           │
├─────────────────────────────────────────────────────────┤
│ Editable Transcript & Ambiguity Chips (when active):    │
│ Transcript: "me with Cab here in Ayodhya"  [✏️ Edit]    │
│ Suggestions: [Did you mean Kabir?] [Did you mean Kabeer?]│
│ Active Filters: [👤 Me ×] [📍 Ayodhya ×] [🌙 Night ×]   │
│ Result Options: [📷 Hide screenshots ✓]  (tap to include)│
├─────────────────────────────────────────────────────────┤
│ Smart Partial Banner (ONLY when strong evidence exists):│
│ "Showing: Ananya and a boat · location unknown"         │
│                                                         │
│ Weak/Empty Banner (when no strong match exists):        │
│ "No matching moments found with all filters."           │
│ [Try removing "Ayodhya"]        [Try removing "Night"]  │
├─────────────────────────────────────────────────────────┤
│ Results Grid (2-col with evidence lines):               │
│ ┌──────────────────────┐  ┌──────────────────────┐      │
│ │ [Photo]  [7 similar] │  │ [Video Thumb ▶ 1:42] │      │
│ │ 👤 Me, Ananya        │  │ 🗣️ "lovely days" 1:42│      │
│ │ 📍 Ayodhya · 🌙 Night│  │ 👤 Rohan seen at 0:05│      │
│ └──────────────────────┘  └──────────────────────┘      │
│                                                         │
│ Subtle Footer: "14 new photos waiting for PC sync"      │
├─────────────────────────────────────────────────────────┤
│         ┌───────────────────────────────────┐           │
│         │   🎤  Hold or Tap to Speak        │           │
│         └───────────────────────────────────┘           │
│  [🖼️ Photos]   [🔍 Search]   [👤 People]   [📁 Albums]  │
└─────────────────────────────────────────────────────────┘
```

**Button Locations & Actions:**
* **Bottom Thumb-Zone `[🎤 Voice Search]` Button (`56dp` height, clearly labeled):**
  * If Voice Add-On Pack is installed: opens **Voice Listening Sheet** (live mic waveform, example phrase *"Try: 'video of my brother telling lovely days'"*, `[Done]` and `[Cancel]`).
  * If Voice Add-On Pack is **not** installed: opens 1-tap prompt *"Install Offline Voice Search (+148 MB)?"* (`[Install Now]` | `[Type Instead]`).
* **`[Did you mean Kabir?]` Chip:** Never silently replaces user text! Tapping swaps the ambiguous token (`"Cab here"` $\rightarrow$ `"Kabir"`) and re-runs search; `[✏️ Edit]` focuses the query box with raw spoken text intact.
* **Removable Filter Chips (`[📍 Ayodhya ×]`):** Tapping `×` drops that constraint and immediately re-ranks.
* **`[📷 Hide screenshots ✓]` / `[Include screenshots]` Chip:** Keeps screenshots down-ranked/hidden by default; 1 tap includes them (auto-enabled if query contains `"screenshot"`).
* **`[7 similar]` Burst Badge:** Tapping expands the collapsed consecutive burst shots in place without cluttering top results.
* **Empty/Weak State:** Never floods grid with unrelated photos. Only shows partial fallback when named evidence exists (*"Ananya and a boat · location unknown"*); otherwise shows `[Try removing "..."]` pills.

---

### Screen 3: `MediaViewerScreen` (`route/viewer/{mediaId}?t={sec}`)

**Goal:** View photo or play video at exact timestamp, add personal Memory Notes, inspect/fix faces, and share safely.

```text
┌─────────────────────────────────────────────────────────┐
│ [←]  14 Nov 2024 · Ayodhya · 🌙 Night             [•••] │
├─────────────────────────────────────────────────────────┤
│                                                         │
│         [Full-Screen Photo OR ExoPlayer Video]          │
│         (If ?t=102, video auto-seeks to 01:42)          │
│         (Toggleable Face Boxes overlay: [Ananya ▾])     │
│                                                         │
│   Video Timeline (if video):                            │
│   0:00 ──●(Rohan 0:05)──────────●("lovely days" 1:42)─  │
├─────────────────────────────────────────────────────────┤
│ Search Evidence Strip (if opened from search):          │
│ 🗣️ Heard "lovely days" at 1:42  ·  👤 Rohan seen 0:05   │
├─────────────────────────────────────────────────────────┤
│ Edit-Copy Tag Banner (if photo_phash matches original): │
│ "Edited from earlier photo — Copy tags?" [Preview][Skip]│
├─────────────────────────────────────────────────────────┤
│ [📝 Note]    [👤 People (2)]    [📤 Share]    [ℹ️ Info] │
└─────────────────────────────────────────────────────────┘
```

**Button Locations & Actions:**
* **`[📝 Note]` (Memory Note Sheet):** Opens bottom sheet with multi-line text field (*"Add the story behind this moment — e.g., Gifted Gita to Ananya"*), `[Save]` (updates `memory_notes` + `media_fts` atomically), and `[Clear Note]` (asks “Delete the note you wrote?” before clearing its text and advancing its revision).
* **`[👤 People (N)]`:** Toggles interactive face bounding boxes on the photo/current video frame. Tapping any box opens **Face Assignment Sheet**:
  * Header: Cropped face + current label (`"Ananya"` or `"Unknown"`).
  * **`[Not Ananya? Pick someone else]`** (scrollable list of named & unnamed people + search).
  * **`[Create New Person]`** (opens `PersonEditorSheet`).
  * **`[Remove / Hide this face]`**.
  * Any change sets `faces.manual_lock = 1` and shows a **10-second `UNDO` snackbar**.
* **`[📤 Share]`:**
  * For **Photos**: Opens Android `Intent.ACTION_SEND` directly.
  * For **Videos**: Opens **Screen 4 (`ShareMomentSheet`)** first!
* **`[ℹ️ Info]` & Top-Right `[•••]` Menu:**
  * `Why did this match?` (shows matched signals: face, speech quote + time, caption, GPS locality note *"Approximate city: Ayodhya"*, lighting source *"EXIF + Sun angle"* vs *"Visual estimate"*).
  * `Stage Status` (shows e.g. *"Analyzed on PC"*, *"Audio: Silent"*, *"GPS missing"*).
  * `Delete from Device` (standard MediaStore delete confirmation).

---

### Screen 4: `ShareMomentSheet` (Modal Bottom Sheet on Video Share)

**Goal:** Prevent users from accidentally sending a 20-minute private video on WhatsApp when they only searched for a 5-second quote.

```text
┌─────────────────────────────────────────────────────────┐
│ Share Video                                         [×] │
├─────────────────────────────────────────────────────────┤
│ ┌─────────────────────────────────────────────────────┐ │
│ │ ✂️ Share this moment (01:38 – 01:48 · 10 sec)        │ │
│ │    [▶ Preview Clip]                                 │ │
│ │    Start [01:38] ◄═══════●════════► End [01:48]     │ │
│ │                                 [Share 10s Clip 📤] │ │
│ └─────────────────────────────────────────────────────┘ │
│                                                         │
│ ┌─────────────────────────────────────────────────────┐ │
│ │ 🎬 Share full video · 20 min (412 MB)               │ │
│ │                                 [Share Full Video]  │ │
│ └─────────────────────────────────────────────────────┘ │
└─────────────────────────────────────────────────────────┘
```

* **`[▶ Preview Clip]`:** Plays only the `[start, end]` range in an inline preview player.
* **Trim Handles:** User can drag start/end sliders (defaulting to `5s` padding around the matched utterance/segment).
* **`[Share 10s Clip 📤]`:** Runs `Media3 Transformer` locally offline to trim `[start, end]` into app cache, shows progress bar, then fires Android `ACTION_SEND` for the short clip only.
* **`[Share Full Video]`:** Clearly warns duration + file size (`20 min · 412 MB`) before opening Android share sheet.

---

### Screen 5: `PeopleScreen` (`route/people`), `PersonDetailScreen` & `PersonEditorSheet`

```text
PeopleScreen:
┌─────────────────────────────────────────────────────────┐
│ People                           [🔍 Find]  [Merge ☑️]  │
├─────────────────────────────────────────────────────────┤
│ (Ananya)       (Rohan)        (Aarav · Me)   (👤 ?)     │
│  Ananya         Rohan          Aarav          Who is    │
│  Sister · 450   Brother · 310  Me · 1,200     this? · 85│
├─────────────────────────────────────────────────────────┤
│ ▸ More / Rare & Hidden Faces (1–2 photos · 19 people)   │
└─────────────────────────────────────────────────────────┘
```

* **`[Merge ☑️]` (Top-Right):** Enters multi-select mode; bottom bar shows **`[Merge Selected (2)]`** + **`[Hide Selected]`** + **`[Cancel]`**. Merging shows preview of both cover faces, asks `"Keep which name?"`, executes merge, and shows 10s **`UNDO`**.
* **Tapping `"Who is this? · 85"` (`PersonDetailScreen` + Preview First):**
  * Shows a **horizontal preview strip across different dates** (`2024`, `2025`, `2026`) *before* naming so user can verify all photos belong to Kabir!
  * **`[Add Name & Relationship]`** button opens `PersonEditorSheet`:
    * **`[🎤 Voice Name]`** (*"Say: This is my friend Kabir"*).
    * **Name Input** (`"Kabir"`).
    * **Relationship Chips:** `Me (Self)` | `Sister` | `Brother` | `Mom` | `Dad` | `Spouse` | `Friend` | `Cousin` | `Custom`.
    * **Also Known As (Aliases):** Editable chips auto-populated by relationship (`Sister` $\rightarrow$ `sister, sis, didi, behen`).
    * **`[Save]`** (immediately renames the cluster & updates `media_fts` offline; if ungrouped singleton faces exist and the phone is in `Fast & Light` Lite mode, shows `"Named! Stray ungrouped photos will be checked on next PC sync"` — or checks eligible stored face vectors in the background in Hybrid mode).
  * **Lookalike Confirmation Banner** (inside `PersonDetailScreen` when an unnamed cluster sits near threshold `0.40–0.45`): *"Is this also Ananya? (12 photos)"* $\rightarrow$ **`[Yes, Merge]`** | **`[No, Different Person]`** (persisted durably in `person_rejections` so it never returns).

---

### Screen 6: `AlbumsScreen` (`route/albums`)

```text
┌─────────────────────────────────────────────────────────┐
│ Device Albums                                           │
├─────────────────────────────────────────────────────────┤
│ ┌──────────────┐ Camera (1,020 items)             [•••] │
│ │   [Thumb]    │ Synced & searchable                    │
│ └──────────────┘                                        │
│ ┌──────────────┐ Private Docs (48 items)          [•••] │
│ │   [Thumb]    │ 🔒 Excluded from smart gallery         │
│ └──────────────┘                                        │
└─────────────────────────────────────────────────────────┘
```

* Tapping **`[•••]`** on any album opens **Album Options Sheet**:
  * Toggle: **`Exclude from smart gallery`** (stored by `device_id + volume_name + bucket_id`, so folder renames and duplicate folder names stay excluded; covers PC transfers, search, home starter chips, `On This Day`, and face-naming nudges, and re-checks eligibility before upload and before committing any in-flight PC batch).
  * If toggled ON when the album already has indexed entries, displays a clear dialog:
    *"Private Docs already has 48 analyzed items. Your original files stay untouched in your phone. Remove search results for Private Docs? Your notes and corrections will be kept."*
    **`[Exclude & Remove Search Data]`** *(atomically clears captions, transcripts, `media_fts`, vectors, faces, and previews while keeping accessible `media_copies` intact)* | **`[Cancel]`**.

---

### Screen 7: `SettingsScreen` (`route/settings`) & `PcPairingScreen` (`route/pair_pc`)

```text
┌─────────────────────────────────────────────────────────┐
│ [←]  Settings & Smart Storage                           │
├─────────────────────────────────────────────────────────┤
│ LIBRARY ACCESS & LOCATION                               │
│ "120 items available"                [Change selection] │
│ Note: "Shows photos & videos saved on this phone;       │
│        cloud-only items aren't shown until downloaded." │
│ "Location tags for place search"      [Allow Location]  │
├─────────────────────────────────────────────────────────┤
│ PRIVACY LOCK                                            │
│ [ ] Require Fingerprint / PIN to open AI Gallery        │
├─────────────────────────────────────────────────────────┤
│ HOW SMART SEARCH RUNS ON THIS PHONE  (Free: 18.4 GB)    │
│ (●) Fast & Light (Recommended) · ~165 MB                │
│     PC organizes everything; phone searches offline.    │
│ ( ) Smart Away From PC · ~511 MB                        │
│     Also learns new phone photos while charging.        │
│ ( ) Phone Only · ~511 MB                                │
│     No PC needed.                                       │
│                                                         │
│ OPTIONAL ADD-ONS                                        │
│ [✓] Search by Speaking (Offline Voice)       +148 MB    │
│ [ ] Recognize Family in New Phone Photos       +6 MB    │
│ [ ] Offline Place Names Map                   +20 MB    │
│ [ ] Extra Query Helper (8 GB+ RAM phones)    +2.0 GB    │
├─────────────────────────────────────────────────────────┤
│ FAMILY PC CONNECTION                                    │
│ Status: Paired with "Family-PC"                         │
│ Notice: "Temporary copies are sent to this PC only      │
│          while processing your selected albums."        │
│ [ ] Automatically process new photos while charging     │
│ Selected Albums: Camera, WhatsApp Images      [Change]  │
│ Video Upload Quality: (●) Original  ( ) 720p Proxy      │
│ Last Transfer: Today, 9:15 AM (42 items)                │
│ [Sync Now]           [Pause]          [Forget this PC]  │
├─────────────────────────────────────────────────────────┤
│ PEOPLE & NOTES BACKUP                                   │
│ [Back up names, notes, and corrections]  [Restore]     │
└─────────────────────────────────────────────────────────┘
```

**Key Guardrails Enforced in UI:**
* **Consent Separation:** Pairing QR screen (`route/pair_pc`) only connects the PC. Immediately afterward, a separate prompt asks: *"Automatically process new photos on [PC Name] while charging?"* (`[Only When I Tap Sync]` | `[Yes, While Charging]`).
* **720p Proxy Disclosure:** Selecting `720p Proxy` displays an inline warning: *"Saves Wi-Fi data, but phone transcoding uses battery and face accuracy in distant crowds may be slightly lower. You can upgrade with originals anytime."*
* **Add-On Uninstall:** Turning off an Add-On confirms *"Remove Offline Voice Search to free 148 MB? Typed search still works offline."*

---

## Part B — Windows PC Helper App (`pc_engine/desktop_tray/` — Standalone Desktop App)

### Screen 8: Windows PC Desktop / System Tray Helper (`pc_engine/desktop_tray/`)

**Goal:** Pure phone-helper tray app — zero terminal commands, **no** watched PC folders, and **no** user-facing PC photo-library browser on a shared family computer.

```text
System Tray Menu (Right-click taskbar icon):
  • Open AI Gallery Helper
  • Pair Phone (Show QR Code)
  • Pause Current Batch
  • Quit

Main Desktop Window:
┌─────────────────────────────────────────────────────────┐
│  AI Gallery — Home PC Helper                            │
├─────────────────────────────────────────────────────────┤
│  Active Phone: Pixel 8 (Device ID: px8-9a2f)            │
│  Selected Albums: Camera, WhatsApp Images               │
│  Current Batch:  batch_014 (42 / 85 items)              │
│  Transfer:   [██████████░░░░░░░░░░]  52% (24 MB/s)      │
│  Processing: [██████░░░░░░░░░░░░░░]  31% (Faces)        │
│  Cleanup:    Scratch temp media: 0 MB (auto-cleaned)    │
│                                                         │
│  Paired Phones (Isolated Per-Device Storage):           │
│  • Pixel 8 (Last sync 9:15 AM · Auto: OFF)    [Revoke]  │
│  • Ananya's Galaxy (Last sync Yesterday)      [Revoke]  │
│  [📱 Pair New Phone (QR)]            [⏸️ Pause Batch]   │
├─────────────────────────────────────────────────────────┤
│  Processing: (●) Automatic             ( ) Lower CPU use   │
│  Privacy: "Uploaded media is deleted after processing;  │
│  Revoke deletes all cached index data for that phone."  │
└─────────────────────────────────────────────────────────┘
```

* **`[📱 Pair New Phone (QR)]`:** Displays scannable QR code (`ip`, `port`, `session_token`, `pc_name`) + fallback 6-digit PIN + USB (`adb reverse`) toggle for developers.
* **`[Revoke]`:** Immediately revokes the phone's auth token, aborts active transfers, and deletes `pc_data/<device_id>/` (all cached deltas, crops, and index rows for that phone).
* *(Developer-only evaluation preview runs only when launched explicitly with `--dev-preview`, never exposed in the end-user tray UI.)*


### Quality and progress across the two apps

* **Windows Helper:** Show the paired phone, active stage, completed items and pause/resume. Automatic scheduling uses available GPU memory. Lower CPU use limits preparation concurrency. Both keep the selected analysis settings. If a stage cannot run at those settings, identify the pending stage and offer retry.
* **Android Gallery:** Default to original-quality processing. Show “Ready to search” for committed results and “More details processing” for unfinished stages. A person rename is usable offline as soon as the edit commits. Keep any remaining background matching visible separately. Explain the optional smaller video transfer before the user selects it.

### Android recovery and version messages

* Under Backup show “Save this file somewhere you can reach if you lose this phone. Back up your photos and videos separately.” Restore previews linked items, missing originals and corrections to review before applying changes.
* For a newer phone with an incompatible helper show “Update the PC Helper to process new photos. Your existing gallery is ready to search.” For an incompatible older phone show “Update Android Gallery to sync with this helper.” Both keep local browsing and the last working offline search available.
* The Windows Helper identifies the affected phone and which app needs updating. A compatible pair with different release numbers can proceed normally.
