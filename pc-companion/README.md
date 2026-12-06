# AI Gallery — Standalone Family Home PC Companion

This folder (`pc-companion/`) is a completely separate PC application inside this repository. It does **not** interfere with the Android Gradle project (`app/`).

It runs 100% locally on your home Wi-Fi (zero cloud) and upgrades photos & videos for your whole family (your phone, sister's phone, mom's phone, etc.) using isolated per-phone QR/PIN profiles and auto-wiping temporary sandboxes.

---

## Option 1: Download Ready-Made PC Build from GitHub Actions

Whenever this repository is pushed to GitHub (or when you click **Run workflow** in the **Actions** tab):

1. Open your GitHub repository -> **Actions** -> **Build PC Companion**.
2. Open the latest run and download the build for your computer:
   - **Windows:** `AI-Gallery-PC-Companion-windows` (`AI-Gallery-PC-Companion.exe`)
   - **macOS:** `AI-Gallery-PC-Companion-macos`
   - **Linux:** `AI-Gallery-PC-Companion-linux`
3. Double-click the executable — the Family PC Dashboard opens automatically at `https://127.0.0.1:8765/`.

---

## Option 2: Run Directly with Python (3.10+)

```bash
cd pc-companion
python app.py
```

On first launch, `app.py` automatically sets up its own private virtual environment (`~/.ai_gallery_pc_helper/.venv`), installs the lightweight web server packages, and opens the dashboard in your browser.

---

## Option 3: Build Standalone Executable on Your Own PC

- **Windows:** Double-click `build_windows.bat` -> outputs `pc-companion/dist/AI-Gallery-PC-Companion.exe`
- **macOS / Linux:**
  ```bash
  cd pc-companion
  chmod +x build_mac_linux.sh
  ./build_mac_linux.sh
  ```
  Outputs `pc-companion/dist/AI-Gallery-PC-Companion`.

---

## Pairing Multiple Family Phones

1. Open the PC Dashboard (`https://127.0.0.1:8765/`).
2. Click **+ Add Phone** (e.g., `My Phone`, `Sister's Phone`, `Mom's Phone`).
3. On each Android phone, open **AI Gallery -> Settings -> Pair PC** and scan that person's QR code (or enter their 6-digit PIN).
4. Each phone gets its own private token and sandbox folder on the PC, which is wiped automatically as soon as the phone receives its upgraded results.
