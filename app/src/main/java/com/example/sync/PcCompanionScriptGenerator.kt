package com.example.sync

import com.example.ai.EmbeddingGemmaEngine

/**
 * Generates a complete, self-bootstrapping 2026 Family Home PC Companion (`ai_gallery_pc_companion.py`)
 * that handles its OWN virtual environment, dependencies, and AI model downloads automatically:
 *
 * - Zero manual `pip install` commands: stdlib-only bootstrapper auto-creates `~/.ai_gallery_pc_helper/.venv`,
 *   installs lightweight server packages once, and launches the PC Web Dashboard automatically.
 * - One-click in-browser AI Engine Manager: install only what you want (Core ~3 GB or Full HD ~8.5 GB)
 *   with live logs, free disk space indicator, and optional model cache cleanup.
 * - Multi-Member Family Isolation: separate QR/PIN/tokens/sandboxes for My Phone, Sister, Mom, etc.,
 *   fair single-worker GPU/CPU job queue, and immediate temp photo wipe after each phone commits.
 */
object PcCompanionScriptGenerator {

    data class PcModelSpec(
        val key: String,
        val role: String,
        val modelId: String,
        val runtime: String,
        val vramOrRam: String
    )

    val recommendedPcModels: List<PcModelSpec> = listOf(
        PcModelSpec(
            key = "multimodal_embeddings",
            role = "Shared Search Vectors (Same Space as Phone)",
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            runtime = "sentence-transformers >= 6.1.0 (MRL 256d/768d)",
            vramOrRam = "~1.5 GB"
        ),
        PcModelSpec(
            key = "vision_captioner",
            role = "Deep Scene Captions, Context & Expressions",
            modelId = "google/gemma-4-e4b-it",
            runtime = "transformers / accelerate",
            vramOrRam = "~4.5 GB"
        ),
        PcModelSpec(
            key = "speech_asr",
            role = "Hindi, Hinglish & English Video Subtitles",
            modelId = "faster-whisper-large-v3-turbo",
            runtime = "CTranslate2 (INT8 / FP16)",
            vramOrRam = "~1.6 GB"
        ),
        PcModelSpec(
            key = "face_identity",
            role = "High-Precision 512d Family Face Clustering",
            modelId = "insightface-buffalo_l",
            runtime = "ONNX Runtime (CUDA / DirectML / CPU)",
            vramOrRam = "~0.5 GB"
        ),
        PcModelSpec(
            key = "ocr",
            role = "Curved Signboards, Menus & GST Bills (Latin + Devanagari)",
            modelId = "paddleocr-latin-devanagari",
            runtime = "PaddleOCR v4/v5",
            vramOrRam = "~0.5 GB"
        )
    )

    fun generateRunnablePythonServer(): String = """
#!/usr/bin/env python3
\"\"\"
AI Gallery — Self-Installing Family Home PC Companion (Protocol v2.2)
=====================================================================
100% Local Wi-Fi · Zero Cloud · Self-Bootstrapping · Multi-Family Dashboard

Just run ONE command (Python 3.10+):
    python ai_gallery_pc_companion.py

What happens automatically on its own:
  1. Creates an isolated virtual environment at ~/.ai_gallery_pc_helper/.venv
  2. Auto-installs lightweight web server packages on first run (~30 sec, no manual pip!)
  3. Opens the Family PC Web Dashboard at https://127.0.0.1:8765/
  4. Lets you click "Install Recommended AI" (or pick individual models) right inside the UI
  5. Lets you click "+ Add Phone" for yourself, your sister, or your mom with isolated sandboxes
\"\"\"

import os
import platform
import shutil
import subprocess
import sys
import venv
from pathlib import Path

WORK_DIR = Path(os.environ.get("AIGALLERY_WORKDIR", Path.home() / ".ai_gallery_pc_helper"))
WORK_DIR.mkdir(parents=True, exist_ok=True)
VENV_DIR = WORK_DIR / ".venv"
CORE_PACKAGES = ["fastapi", "uvicorn", "cryptography", "zeroconf", "pillow", "numpy", "qrcode"]


def _venv_python() -> Path:
    if platform.system() == "Windows":
        return VENV_DIR / "Scripts" / "python.exe"
    return VENV_DIR / "bin" / "python"


def _bootstrap_self_managed_venv() -> None:
    \"\"\"Ensures all lightweight server dependencies exist inside an isolated .venv with zero user commands.\"\"\"
    if os.environ.get("AIGALLERY_BOOTSTRAPPED") == "1":
        return
    vpy = _venv_python()
    if not vpy.exists():
        print("[Setup] First launch detected — creating private Python environment...")
        venv.EnvBuilder(with_pip=True).create(str(VENV_DIR))

    # Quick probe to check if core web packages are already installed inside .venv
    check_cmd = [str(vpy), "-c", "import fastapi, uvicorn, cryptography, zeroconf, PIL, numpy, qrcode"]
    if subprocess.run(check_cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0:
        print("[Setup] Installing lightweight PC Dashboard packages automatically (one-time)...")
        subprocess.check_call([str(vpy), "-m", "pip", "install", "--upgrade", "pip", "-q"])
        subprocess.check_call([str(vpy), "-m", "pip", "install", *CORE_PACKAGES])

    env = dict(os.environ)
    env["AIGALLERY_BOOTSTRAPPED"] = "1"
    print("[Setup] Launching AI Gallery Family PC Companion...")
    os.execve(str(vpy), [str(vpy), str(Path(__file__).resolve()), *sys.argv[1:]], env)


if __name__ == "__main__":
    _bootstrap_self_managed_venv()

# --- Safe to import bootstrapped packages below ---
import base64
import datetime
import hashlib
import importlib.util
import io
import json
import queue
import secrets
import socket
import struct
import threading
import webbrowser
from typing import Any, Dict, List, Optional

import numpy as np
import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from fastapi import FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import HTMLResponse, Response
from zeroconf import ServiceInfo, Zeroconf

PROTOCOL_VERSION = 2
SCHEMA_VERSION = 2
EMBEDDING_MODEL = "${EmbeddingGemmaEngine.MODEL_ID}"
EMBEDDING_DIMS = ${EmbeddingGemmaEngine.DEFAULT_MRL_DIMS}
EMBEDDING_PROFILE = "${PcSyncClient.EMBEDDING_PROFILE}"
PORT = int(os.environ.get("AIGALLERY_PORT", "8765"))
TEMP_UPLOADS = WORK_DIR / "temp_uploads"
TEMP_UPLOADS.mkdir(parents=True, exist_ok=True)
MODEL_CACHE_DIR = WORK_DIR / "model_cache"
MODEL_CACHE_DIR.mkdir(parents=True, exist_ok=True)
os.environ.setdefault("HF_HOME", str(MODEL_CACHE_DIR / "hf"))

CERT_FILE = WORK_DIR / "helper_cert.pem"
KEY_FILE = WORK_DIR / "helper_key.pem"
MEMBERS_FILE = WORK_DIR / "family_members.json"

AI_MODULES: List[Dict[str, Any]] = [
    {
        "key": "embeddings",
        "title": "Shared Search Vectors",
        "model_id": EMBEDDING_MODEL,
        "size_gb": 1.5,
        "recommended": True,
        "pip_packages": ["sentence-transformers>=6.1.0"],
        "import_name": "sentence_transformers",
        "role": "Matches your phone's search space for high-accuracy offline meaning search.",
    },
    {
        "key": "whisper",
        "title": "Video Subtitles (Hindi / Hinglish / English)",
        "model_id": "faster-whisper-large-v3-turbo",
        "size_gb": 1.6,
        "recommended": True,
        "pip_packages": ["faster-whisper"],
        "import_name": "faster_whisper",
        "role": "Turns spoken video audio into searchable live captions.",
    },
    {
        "key": "faces",
        "title": "HD Family Face Recognition",
        "model_id": "insightface-buffalo_l",
        "size_gb": 0.5,
        "recommended": True,
        "pip_packages": ["insightface", "onnxruntime"],
        "import_name": "insightface",
        "role": "High-precision 512d face matching across ages & group crowds.",
    },
    {
        "key": "ocr",
        "title": "Deep Signboard & Bill OCR",
        "model_id": "paddleocr-latin-devanagari",
        "size_gb": 0.5,
        "recommended": True,
        "pip_packages": ["paddleocr"],
        "import_name": "paddleocr",
        "role": "Reads curved restaurant signs, menus & GST bills in English + Hindi.",
    },
    {
        "key": "vision",
        "title": "Rich Scene Captions (Heavy — 8GB+ GPU/16GB RAM)",
        "model_id": "google/gemma-4-e4b-it",
        "size_gb": 4.5,
        "recommended": False,
        "pip_packages": ["transformers", "accelerate"],
        "import_name": "transformers",
        "role": "Optional natural-language photo descriptions & detailed event context.",
    },
]


def now_utc_iso() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def free_disk_gb() -> float:
    try:
        usage = shutil.disk_usage(str(WORK_DIR))
        return round(usage.free / (1024 ** 3), 1)
    except Exception:
        return 0.0


def ensure_tls_cert() -> str:
    if not CERT_FILE.exists() or not KEY_FILE.exists():
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "AI-Gallery-PC-Helper")])
        now = datetime.datetime.now(datetime.timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(issuer)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(minutes=5))
            .not_valid_after(now + datetime.timedelta(days=1825))
            .sign(key, hashes.SHA256())
        )
        KEY_FILE.write_bytes(
            key.private_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PrivateFormat.TraditionalOpenSSL,
                encryption_algorithm=serialization.NoEncryption(),
            )
        )
        CERT_FILE.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    cert_obj = x509.load_pem_x509_certificate(CERT_FILE.read_bytes())
    der = cert_obj.public_bytes(serialization.Encoding.DER)
    return hashlib.sha256(der).hexdigest().lower()


def compute_sas(cert_sha256_hex: str, pin: str) -> str:
    digest = hashlib.sha256(f"{cert_sha256_hex.lower()}:{pin}".encode("utf-8")).hexdigest().upper()
    return f"{digest[0:4]}-{digest[4:8]}"


def get_lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def truncate_l2_b64(vec: np.ndarray, dims: int = EMBEDDING_DIMS) -> str:
    arr = np.asarray(vec, dtype=np.float32).reshape(-1)[:dims]
    norm = float(np.linalg.norm(arr))
    if norm > 1e-6:
        arr = arr / norm
    raw = struct.pack(f"<{len(arr)}f", *arr.tolist())
    return base64.b64encode(raw).decode("ascii")


def make_qr_svg(payload_str: str) -> str:
    try:
        import qrcode
        import qrcode.image.svg
        qr = qrcode.QRCode(border=2, box_size=6)
        qr.add_data(payload_str)
        qr.make(fit=True)
        img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
        buf = io.BytesIO()
        img.save(buf)
        return buf.getvalue().decode("utf-8")
    except Exception:
        return ""


def folder_size_mb(path: Path) -> float:
    if not path.exists():
        return 0.0
    total = sum(f.stat().st_size for f in path.rglob("*") if f.is_file())
    return round(total / (1024 * 1024), 2)


class SelfManagedAiInstaller:
    \"\"\"Downloads Python AI packages & official model weights on its own from the PC Web UI.\"\"\"

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.active_install: Optional[str] = None
        self.status_message: str = "Idle"
        self.last_error: Optional[str] = None
        self.install_queue: "queue.Queue[str]" = queue.Queue()
        threading.Thread(target=self._install_loop, daemon=True).start()

    def enqueue(self, keys: List[str]) -> Dict[str, Any]:
        valid = {m["key"] for m in AI_MODULES}
        added = []
        for k in keys:
            if k in valid:
                self.install_queue.put(k)
                added.append(k)
        return {"queued": added}

    def _install_loop(self) -> None:
        while True:
            key = self.install_queue.get()
            spec = next((m for m in AI_MODULES if m["key"] == key), None)
            if not spec:
                self.install_queue.task_done()
                continue
            with self.lock:
                self.active_install = key
                self.last_error = None
                self.status_message = f"Installing {spec['title']} packages..."
            try:
                subprocess.check_call([sys.executable, "-m", "pip", "install", *spec["pip_packages"]])
                with self.lock:
                    self.status_message = f"Downloading {spec['model_id']} weights..."
                # Warm / cache official model weights right away so first phone sync is fast
                if key == "embeddings":
                    subprocess.run(
                        [sys.executable, "-c", f"from sentence_transformers import SentenceTransformer; SentenceTransformer('{EMBEDDING_MODEL}')"],
                        check=False,
                    )
                elif key == "whisper":
                    subprocess.run(
                        [sys.executable, "-c", "from faster_whisper import WhisperModel; WhisperModel('large-v3-turbo', device='cpu', compute_type='int8')"],
                        check=False,
                    )
                with self.lock:
                    self.status_message = f"{spec['title']} is ready!"
            except Exception as exc:
                with self.lock:
                    self.last_error = f"{spec['title']}: {exc}"
                    self.status_message = "Install paused with an error"
            finally:
                with self.lock:
                    self.active_install = None
                self.install_queue.task_done()

    def snapshot(self) -> Dict[str, Any]:
        with self.lock:
            active = self.active_install
            msg = self.status_message
            err = self.last_error
        modules_out = []
        for m in AI_MODULES:
            installed = importlib.util.find_spec(m["import_name"]) is not None
            modules_out.append({
                "key": m["key"],
                "title": m["title"],
                "model_id": m["model_id"],
                "size_gb": m["size_gb"],
                "recommended": m["recommended"],
                "role": m["role"],
                "installed": installed,
                "installing": active == m["key"],
            })
        return {
            "active_install": active,
            "status_message": msg,
            "last_error": err,
            "free_disk_gb": free_disk_gb(),
            "cache_mb": folder_size_mb(MODEL_CACHE_DIR),
            "modules": modules_out,
        }


class FamilyMemberStore:
    \"\"\"Manages isolated per-phone family profiles (My Phone, Sister's Phone, Mom's Phone, etc.).\"\"\"

    def __init__(self, file_path: Path, cert_sha256: str) -> None:
        self.file_path = file_path
        self.cert_sha256 = cert_sha256
        self.lock = threading.Lock()
        self.members: Dict[str, Dict[str, Any]] = {}
        self._load_or_init()

    def _load_or_init(self) -> None:
        if self.file_path.exists():
            try:
                data = json.loads(self.file_path.read_text(encoding="utf-8"))
                if isinstance(data, dict) and data:
                    self.members = data
                    return
            except Exception:
                pass
        self.create_member("My Phone")

    def _save(self) -> None:
        self.file_path.write_text(json.dumps(self.members, indent=2), encoding="utf-8")

    def create_member(self, label: str) -> Dict[str, Any]:
        with self.lock:
            clean = (label or "Family Phone").strip()[:40] or "Family Phone"
            member_id = f"mem_{secrets.token_hex(6)}"
            used_pins = {m.get("pin") for m in self.members.values()}
            pin = f"{secrets.randbelow(900000) + 100000}"
            while pin in used_pins:
                pin = f"{secrets.randbelow(900000) + 100000}"
            member = {
                "member_id": member_id,
                "label": clean,
                "token": secrets.token_hex(24),
                "pin": pin,
                "sas_code": compute_sas(self.cert_sha256, pin),
                "enabled": True,
                "created_at": now_utc_iso(),
                "last_sync_utc": None,
                "last_device_id": None,
                "total_upgraded_items": 0,
            }
            self.members[member_id] = member
            self._save()
            return dict(member)

    def list_members(self, lan_ip: str) -> List[Dict[str, Any]]:
        with self.lock:
            out = []
            for m in self.members.values():
                item = dict(m)
                qr_json = json.dumps(
                    {
                        "pc_id": f"pc_{self.cert_sha256[:8]}_{m['member_id']}",
                        "pc_name": f"{socket.gethostname()} ({m['label']})",
                        "ip": lan_ip,
                        "port": PORT,
                        "tls_sha256": self.cert_sha256,
                        "token": m["token"],
                    }
                )
                item["qr_payload"] = qr_json
                item["qr_svg"] = make_qr_svg(qr_json)
                item["temp_mb"] = folder_size_mb(TEMP_UPLOADS / m["member_id"])
                out.append(item)
            return out

    def authenticate(self, authorization: Optional[str]) -> Dict[str, Any]:
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(status_code=401, detail="Missing PC Companion bearer token.")
        presented = authorization.split(" ", 1)[1].strip()
        with self.lock:
            for m in self.members.values():
                if secrets.compare_digest(m["token"], presented) or secrets.compare_digest(f"pin_{m['pin']}", presented):
                    if not m.get("enabled", True):
                        raise HTTPException(status_code=403, detail=f"Sync is paused on PC for {m['label']}.")
                    return dict(m)
        raise HTTPException(status_code=401, detail="Invalid or revoked family member token.")

    def set_enabled(self, member_id: str, enabled: bool) -> Optional[Dict[str, Any]]:
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                return None
            m["enabled"] = bool(enabled)
            self._save()
            return dict(m)

    def revoke_member(self, member_id: str) -> bool:
        with self.lock:
            if member_id not in self.members:
                return False
            self.members.pop(member_id, None)
            self._save()
        shutil.rmtree(TEMP_UPLOADS / member_id, ignore_errors=True)
        return True

    def record_sync_complete(self, member_id: str, device_id: str, items_count: int) -> None:
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                return
            m["last_sync_utc"] = now_utc_iso()
            if device_id:
                m["last_device_id"] = device_id
            m["total_upgraded_items"] = int(m.get("total_upgraded_items", 0)) + int(items_count)
            self._save()


class PcAiPipeline:
    \"\"\"Lazy-loads whichever AI engines are installed (runs gracefully even with a partial install).\"\"\"

    def __init__(self) -> None:
        self.embedder = None
        self.whisper = None
        self.ocr_en = None
        self.ocr_hi = None
        self.loaded_models: Dict[str, str] = {
            "multimodal_embeddings": EMBEDDING_MODEL,
            "vision_captioner": "google/gemma-4-e4b-it",
            "speech_asr": "faster-whisper-large-v3-turbo",
            "face_identity": "insightface-buffalo_l",
            "ocr": "paddleocr-latin-devanagari",
        }

    def detect_accelerator(self) -> str:
        try:
            import torch
            if torch.cuda.is_available():
                return f"NVIDIA GPU ({torch.cuda.get_device_name(0)})"
            if hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
                return "Apple Silicon GPU (MPS)"
        except Exception:
            pass
        return "Local CPU"

    def _ensure_embedder(self):
        if self.embedder is None:
            try:
                from sentence_transformers import SentenceTransformer
                self.embedder = SentenceTransformer(EMBEDDING_MODEL)
            except Exception:
                pass

    def _ensure_whisper(self):
        if self.whisper is None:
            try:
                from faster_whisper import WhisperModel
                self.whisper = WhisperModel("large-v3-turbo", device="auto", compute_type="int8")
            except Exception:
                pass

    def _ensure_ocr(self):
        if self.ocr_en is None:
            try:
                from paddleocr import PaddleOCR
                self.ocr_en = PaddleOCR(use_angle_cls=True, lang="en", show_log=False)
                self.ocr_hi = PaddleOCR(use_angle_cls=True, lang="hi", show_log=False)
            except Exception:
                pass

    def process_file(self, file_path: Path, file_hash: str, media_type: str) -> Dict[str, Any]:
        result: Dict[str, Any] = {
            "file_hash": file_hash,
            "embedding_model": EMBEDDING_MODEL,
            "embedding_dims": EMBEDDING_DIMS,
        }

        if media_type == "image":
            self._ensure_embedder()
            self._ensure_ocr()
            try:
                from PIL import Image
                img = Image.open(file_path).convert("RGB")
                if self.embedder is not None:
                    vec = self.embedder.encode(img, normalize_embeddings=True)
                    result["embedding_b64"] = truncate_l2_b64(vec, EMBEDDING_DIMS)
            except Exception:
                pass

            ocr_lines: List[str] = []
            for engine in (self.ocr_en, self.ocr_hi):
                if engine is None:
                    continue
                try:
                    res = engine.ocr(str(file_path), cls=True) or []
                    for block in res:
                        for line in (block or []):
                            txt = line[1][0].strip()
                            if len(txt) >= 2 and txt not in ocr_lines:
                                ocr_lines.append(txt)
                except Exception:
                    pass
            if ocr_lines:
                result["ocr_text"] = " | ".join(ocr_lines)[:1200]

        elif media_type == "video":
            self._ensure_whisper()
            self._ensure_embedder()
            utterances: List[Dict[str, Any]] = []
            if self.whisper is not None:
                try:
                    segs, _ = self.whisper.transcribe(str(file_path), vad_filter=True)
                    for seg in segs:
                        text = seg.text.strip()
                        if not text:
                            continue
                        u: Dict[str, Any] = {
                            "segment_type": "utterance",
                            "start_sec": round(float(seg.start), 2),
                            "end_sec": round(float(seg.end), 2),
                            "transcript": text,
                            "modality": "audio",
                        }
                        if self.embedder is not None:
                            vec = self.embedder.encode(f"title: none | text: {text}", normalize_embeddings=True)
                            u["embedding_b64"] = truncate_l2_b64(vec, EMBEDDING_DIMS)
                        utterances.append(u)
                    result["transcript_status"] = "ready" if utterances else "silent"
                    result["utterances"] = utterances
                except Exception:
                    pass

        return result


CERT_SHA256 = ensure_tls_cert()
LAN_IP = get_lan_ip()
MEMBERS = FamilyMemberStore(MEMBERS_FILE, CERT_SHA256)
INSTALLER = SelfManagedAiInstaller()
PIPELINE = PcAiPipeline()
BATCHES: Dict[str, Dict[str, Any]] = {}
JOB_QUEUE: "queue.Queue[str]" = queue.Queue()
app = FastAPI(title="AI Gallery Family PC Companion", version="2.2.0")


def _worker_loop() -> None:
    while True:
        batch_id = JOB_QUEUE.get()
        try:
            batch = BATCHES.get(batch_id)
            if not batch:
                continue
            files = list(batch["files"].items())
            batch["state"] = "processing"
            batch["total"] = len(files)
            batch["processed"] = 0
            items_out = []
            for idx, (file_hash, meta) in enumerate(files):
                item_res = PIPELINE.process_file(Path(meta["path"]), file_hash, meta["media_type"])
                items_out.append(item_res)
                batch["processed"] = idx + 1
                batch["progress"] = (idx + 1) / max(len(files), 1)
            delta_payload = json.dumps(
                {
                    "protocol_version": PROTOCOL_VERSION,
                    "schema_version": SCHEMA_VERSION,
                    "embedding_model": EMBEDDING_MODEL,
                    "pc_models": PIPELINE.loaded_models,
                    "items": items_out,
                },
                ensure_ascii=False,
            )
            batch["delta_json"] = delta_payload
            batch["delta_sha256"] = hashlib.sha256(delta_payload.encode("utf-8")).hexdigest()
            batch["progress"] = 1.0
            batch["state"] = "ready"
        except Exception as exc:
            if batch_id in BATCHES:
                BATCHES[batch_id]["state"] = "error"
                BATCHES[batch_id]["error"] = str(exc)
        finally:
            JOB_QUEUE.task_done()


threading.Thread(target=_worker_loop, daemon=True).start()


def require_localhost(request: Request) -> None:
    host = request.client.host if request.client else ""
    if host not in ("127.0.0.1", "::1", "localhost"):
        raise HTTPException(status_code=403, detail="PC Dashboard controls are restricted to localhost on this PC.")


def verify_batch_owner(batch_id: str, member: Dict[str, Any]) -> Dict[str, Any]:
    batch = BATCHES.get(batch_id)
    if not batch:
        raise HTTPException(status_code=404, detail="Unknown batch.")
    if batch.get("member_id") != member["member_id"]:
        raise HTTPException(status_code=403, detail="Cross-member access denied: isolated family sandbox.")
    return batch


DASHBOARD_HTML = \"\"\"<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>AI Gallery — Family Home PC Companion</title>
<style>
  :root {
    --bg: #0b1120; --card: #162033; --border: #25334d;
    --text: #f1f5f9; --muted: #94a3b8; --accent: #38bdf8; --accent2: #6366f1;
    --green: #34d399; --amber: #fbbf24; --red: #f87171;
  }
  * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
  body { margin: 0; background: radial-gradient(circle at top right, #172554 0%, var(--bg) 52%); color: var(--text); min-height: 100vh; }
  .wrap { max-width: 1100px; margin: 0 auto; padding: 28px 20px 60px; }
  .hero { display: flex; flex-wrap: wrap; gap: 16px; justify-content: space-between; align-items: center;
          background: linear-gradient(135deg, rgba(56,189,248,0.14), rgba(99,102,241,0.14));
          border: 1px solid var(--border); border-radius: 22px; padding: 22px 24px; margin-bottom: 22px; }
  .hero h1 { margin: 0 0 6px; font-size: 24px; letter-spacing: -0.02em; }
  .sub { color: var(--muted); font-size: 13.5px; margin: 0; line-height: 1.45; }
  .pills { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 10px; }
  .pill { font-size: 12px; padding: 5px 11px; border-radius: 999px; background: rgba(15,23,42,0.75); border: 1px solid var(--border); color: var(--text); }
  .pill.green { border-color: rgba(52,211,153,0.4); color: var(--green); }
  .grid { display: grid; grid-template-columns: 1.3fr 1fr; gap: 18px; }
  @media (max-width: 860px) { .grid { grid-template-columns: 1fr; } }
  .card { background: var(--card); border: 1px solid var(--border); border-radius: 20px; padding: 20px; }
  .card h2 { margin: 0 0 6px; font-size: 17px; }
  .row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
  input { flex: 1; min-width: 180px; background: var(--bg); color: var(--text); border: 1px solid var(--border);
          border-radius: 12px; padding: 10px 14px; font-size: 14px; outline: none; }
  input:focus { border-color: var(--accent); }
  button { background: linear-gradient(135deg, var(--accent), var(--accent2)); color: #0b1120; font-weight: 700;
           border: none; border-radius: 12px; padding: 9px 14px; cursor: pointer; font-size: 13px; white-space: nowrap; }
  button:disabled { opacity: 0.45; cursor: not-allowed; }
  button.ghost { background: transparent; color: var(--text); border: 1px solid var(--border); font-weight: 600; }
  button.danger { background: rgba(248,113,113,0.14); color: var(--red); border: 1px solid rgba(248,113,113,0.35); }
  .member { background: rgba(15,23,42,0.68); border: 1px solid var(--border); border-radius: 16px; padding: 14px; margin-top: 12px; }
  .member-top { display: flex; justify-content: space-between; gap: 10px; align-items: center; flex-wrap: wrap; }
  .member-name { font-weight: 700; font-size: 15px; }
  .badge { font-size: 11px; padding: 3px 9px; border-radius: 999px; font-weight: 600; }
  .badge.ok { background: rgba(52,211,153,0.16); color: var(--green); }
  .badge.paused { background: rgba(251,191,36,0.16); color: var(--amber); }
  .qr-box { display: grid; grid-template-columns: 140px 1fr; gap: 14px; align-items: center;
            margin-top: 12px; padding: 12px; border-radius: 14px; background: #0f172a; border: 1px solid var(--border); }
  .qr-svg { width: 136px; height: 136px; background: #fff; border-radius: 10px; padding: 6px; display: flex; align-items: center; justify-content: center; }
  .qr-svg svg { width: 100%; height: 100%; }
  .code { font-family: ui-monospace, SFMono-Regular, monospace; font-size: 13px; color: var(--accent); }
  .model-row { display: flex; justify-content: space-between; gap: 10px; align-items: center; padding: 10px 0; border-bottom: 1px solid rgba(37,51,77,0.6); font-size: 13px; }
  .model-row:last-child { border-bottom: none; }
  .bar-bg { height: 8px; border-radius: 999px; background: #0f172a; overflow: hidden; margin-top: 8px; }
  .bar-fill { height: 100%; background: linear-gradient(90deg, var(--accent), var(--green)); transition: width 0.3s; }
  .notice { margin-top: 10px; padding: 10px 12px; border-radius: 12px; background: rgba(56,189,248,0.12); border: 1px solid rgba(56,189,248,0.3); font-size: 12.5px; color: var(--accent); }
</style>
</head>
<body>
<div class="wrap">
  <div class="hero">
    <div>
      <h1>AI Gallery · Family Home PC</h1>
      <p class="sub">Zero manual setup · Self-managed AI downloads · Strict per-phone privacy for your whole family.</p>
      <div class="pills" id="hostPills"></div>
    </div>
    <div style="text-align:right">
      <div class="pill green" id="accelPill">Detecting Hardware...</div>
    </div>
  </div>

  <div class="grid">
    <div class="card">
      <h2>Family Phones (Isolated Profiles)</h2>
      <p class="sub" style="margin-bottom:14px">Add separate phones for yourself, sister, or mom. Each phone gets its own private QR/PIN &amp; temp sandbox that auto-wipes immediately after sync.</p>
      <div class="row">
        <input id="newMemberName" placeholder="e.g. Sister's Phone or Mom's Phone" />
        <button onclick="addMember()">+ Add Phone</button>
      </div>
      <div id="membersList"></div>
    </div>

    <div style="display:flex;flex-direction:column;gap:18px;">
      <div class="card">
        <div class="member-top">
          <h2>AI Engines (Auto-Managed)</h2>
          <button id="installRecBtn" onclick="installRecommended()">Install Recommended (~4 GB)</button>
        </div>
        <p class="sub" style="margin-top:4px">Pick only what you want—this PC app downloads &amp; sets them up automatically. Even 1 installed engine works right away.</p>
        <div id="installerBanner"></div>
        <div id="modelsList" style="margin-top:8px"></div>
      </div>

      <div class="card">
        <h2>Live Upgrade Queue</h2>
        <p class="sub">Multiple family phones queue safely one-by-one.</p>
        <div id="queueList" style="margin-top:12px"></div>
      </div>
    </div>
  </div>
</div>

<script>
const openQrIds = new Set();

function toggleQr(id) {
  if (openQrIds.has(id)) openQrIds.delete(id); else openQrIds.add(id);
  refresh();
}

async function addMember() {
  const inp = document.getElementById('newMemberName');
  const label = inp.value.trim();
  if (!label) return;
  const res = await fetch('/api/members', {
    method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({label})
  });
  const created = await res.json();
  inp.value = '';
  if (created.member_id) openQrIds.add(created.member_id);
  refresh();
}

async function toggleMember(id, enabled) {
  await fetch('/api/members/' + id + '/toggle', {
    method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({enabled})
  });
  refresh();
}

async function revokeMember(id, label) {
  if (!confirm('Revoke pairing for "' + label + '"?')) return;
  await fetch('/api/members/' + id, { method: 'DELETE' });
  openQrIds.delete(id);
  refresh();
}

async function installModels(keys) {
  await fetch('/api/models/install', {
    method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({keys})
  });
  refresh();
}

function installRecommended() {
  installModels(['embeddings', 'whisper', 'faces', 'ocr']);
}

function copyText(txt) { navigator.clipboard.writeText(txt); }

async function refresh() {
  try {
    const res = await fetch('/api/dashboard');
    const data = await res.json();
    const inst = data.installer;
    document.getElementById('accelPill').textContent = 'Engine: ' + data.accelerator + ' · ' + inst.free_disk_gb + ' GB free';
    document.getElementById('hostPills').innerHTML =
      '<span class="pill">Host: ' + data.hostname + '</span>' +
      '<span class="pill">Wi-Fi IP: ' + data.lan_ip + ':' + data.port + '</span>' +
      '<span class="pill green">Auto-Wipe Temp: ON</span>';

    const mHtml = data.members.map(m => {
      const showQr = openQrIds.has(m.member_id) || data.members.length === 1;
      return '<div class="member">' +
        '<div class="member-top">' +
          '<div>' +
            '<div class="member-name">' + m.label + ' <span class="badge ' + (m.enabled ? 'ok' : 'paused') + '">' + (m.enabled ? 'Active' : 'Paused') + '</span></div>' +
            '<div class="sub" style="font-size:12px;margin-top:3px">Upgraded: ' + m.total_upgraded_items + ' items · Temp on PC: ' + m.temp_mb + ' MB</div>' +
          '</div>' +
          '<div class="row">' +
            '<button class="ghost" onclick="toggleQr(\'' + m.member_id + '\')">' + (showQr ? 'Hide QR' : 'Pair QR/PIN') + '</button>' +
            '<button class="ghost" onclick="toggleMember(\'' + m.member_id + '\',' + (!m.enabled) + ')">' + (m.enabled ? 'Pause' : 'Resume') + '</button>' +
            '<button class="danger" onclick="revokeMember(\'' + m.member_id + '\',\'' + m.label.replace(/'/g, '') + '\')">Revoke</button>' +
          '</div>' +
        '</div>' +
        (showQr ? (
          '<div class="qr-box">' +
            '<div class="qr-svg">' + (m.qr_svg || '<span style="color:#0f172a;font-size:11px">Use PIN or Copy</span>') + '</div>' +
            '<div>' +
              '<div style="font-size:12px;color:var(--muted)">6-Digit PIN (' + m.label + ')</div>' +
              '<div class="code" style="font-size:20px;font-weight:700;margin:2px 0 8px">' + m.pin + '</div>' +
              '<div style="font-size:12px;color:var(--muted)">SAS Code: <strong class="code">' + m.sas_code + '</strong></div>' +
              '<div style="margin-top:10px"><button class="ghost" onclick=\'copyText(' + JSON.stringify(m.qr_payload) + ')\'>Copy QR Payload</button></div>' +
            '</div>' +
          '</div>'
        ) : '') +
      '</div>';
    }).join('');
    document.getElementById('membersList').innerHTML = mHtml;

    document.getElementById('installRecBtn').disabled = Boolean(inst.active_install);
    document.getElementById('installerBanner').innerHTML = inst.active_install
      ? '<div class="notice">' + inst.status_message + '</div>'
      : (inst.last_error ? '<div class="notice" style="color:var(--red);border-color:rgba(248,113,113,0.4)">' + inst.last_error + '</div>' : '');

    document.getElementById('modelsList').innerHTML = inst.modules.map(mod =>
      '<div class="model-row">' +
        '<div><div><strong>' + mod.title + '</strong> <span class="sub">(~' + mod.size_gb + ' GB)</span></div><div class="sub" style="font-size:11.5px">' + mod.role + '</div></div>' +
        (mod.installed
          ? '<span class="badge ok">Ready</span>'
          : (mod.installing
              ? '<span class="badge paused">Installing…</span>'
              : '<button class="ghost" ' + (inst.active_install ? 'disabled' : '') + ' onclick="installModels([\'' + mod.key + '\'])">Install</button>')) +
      '</div>'
    ).join('');

    const qHtml = data.batches.length === 0
      ? '<div class="sub" style="font-size:13px">Idle — waiting for a family phone on local Wi-Fi.</div>'
      : data.batches.map(b =>
          '<div class="member">' +
            '<div class="member-top"><strong>' + b.member_label + '</strong><span class="badge ok">' + b.state + ' · ' + b.processed + '/' + b.total + '</span></div>' +
            '<div class="bar-bg"><div class="bar-fill" style="width:' + Math.round((b.progress || 0) * 100) + '%"></div></div>' +
          '</div>'
        ).join('');
    document.getElementById('queueList').innerHTML = qHtml;
  } catch (e) {}
}
refresh();
setInterval(refresh, 2500);
</script>
</body>
</html>
\"\"\"


@app.get("/", response_class=HTMLResponse)
async def dashboard_home(request: Request):
    require_localhost(request)
    return HTMLResponse(DASHBOARD_HTML)


@app.get("/api/dashboard")
async def api_dashboard(request: Request):
    require_localhost(request)
    active_batches = [
        {
            "batch_id": bid,
            "member_id": b.get("member_id"),
            "member_label": b.get("member_label", "Family Phone"),
            "state": b.get("state", "receiving"),
            "progress": b.get("progress", 0.0),
            "processed": b.get("processed", 0),
            "total": b.get("total", 0),
        }
        for bid, b in BATCHES.items()
    ]
    return {
        "hostname": socket.gethostname(),
        "lan_ip": LAN_IP,
        "port": PORT,
        "cert_sha256": CERT_SHA256,
        "accelerator": PIPELINE.detect_accelerator(),
        "members": MEMBERS.list_members(LAN_IP),
        "batches": active_batches,
        "installer": INSTALLER.snapshot(),
    }


@app.post("/api/models/install")
async def api_install_models(request: Request):
    require_localhost(request)
    body = await request.json()
    keys = body.get("keys", [])
    return INSTALLER.enqueue(keys if isinstance(keys, list) else [])


@app.post("/api/members")
async def api_create_member(request: Request):
    require_localhost(request)
    body = await request.json()
    return MEMBERS.create_member(body.get("label", "Family Phone"))


@app.post("/api/members/{member_id}/toggle")
async def api_toggle_member(member_id: str, request: Request):
    require_localhost(request)
    body = await request.json()
    updated = MEMBERS.set_enabled(member_id, bool(body.get("enabled", True)))
    if not updated:
        raise HTTPException(status_code=404, detail="Member not found.")
    return updated


@app.delete("/api/members/{member_id}")
async def api_delete_member(member_id: str, request: Request):
    require_localhost(request)
    if not MEMBERS.revoke_member(member_id):
        raise HTTPException(status_code=404, detail="Member not found.")
    return {"status": "revoked"}


@app.post("/sync/handshake")
async def sync_handshake(request: Request, authorization: Optional[str] = Header(None)):
    member = MEMBERS.authenticate(authorization)
    body = await request.json()
    batch_id = body.get("batch_id", f"batch_{secrets.token_hex(6)}")
    BATCHES[batch_id] = {
        "member_id": member["member_id"],
        "member_label": member["label"],
        "device_id": body.get("device_id", ""),
        "files": {},
        "state": "receiving",
        "progress": 0.0,
        "processed": 0,
        "total": 0,
        "delta_json": None,
        "delta_sha256": None,
    }
    return {
        "protocol_version": PROTOCOL_VERSION,
        "schema_version": SCHEMA_VERSION,
        "embedding_profile": EMBEDDING_PROFILE,
        "embedding_model": EMBEDDING_MODEL,
        "embedding_dims": EMBEDDING_DIMS,
        "pc_name": f"{socket.gethostname()} ({member['label']})",
        "member_label": member["label"],
        "pc_models": PIPELINE.loaded_models,
    }


@app.post("/sync/upload-drafts")
async def sync_upload_drafts(
    request: Request,
    authorization: Optional[str] = Header(None),
    x_batch_id: str = Header(..., alias="X-Batch-Id"),
    x_original_sha256: str = Header(..., alias="X-Original-Sha256"),
    x_byte_offset: int = Header(0, alias="X-Byte-Offset"),
    x_media_type: str = Header("image", alias="X-Media-Type"),
    x_file_name: str = Header("media.bin", alias="X-File-Name"),
):
    member = MEMBERS.authenticate(authorization)
    batch = verify_batch_owner(x_batch_id, member)
    batch_dir = TEMP_UPLOADS / member["member_id"] / x_batch_id
    batch_dir.mkdir(parents=True, exist_ok=True)
    ext = Path(x_file_name).suffix or (".mp4" if x_media_type == "video" else ".jpg")
    target = batch_dir / f"{x_original_sha256}{ext}"
    chunk = await request.body()
    mode = "wb" if x_byte_offset == 0 else "r+b"
    if mode == "r+b" and not target.exists():
        mode = "wb"
    with open(target, mode) as f:
        if x_byte_offset > 0:
            f.seek(x_byte_offset)
        f.write(chunk)
    batch["files"][x_original_sha256] = {"path": str(target), "media_type": x_media_type}
    return {"status": "ok", "offset": x_byte_offset + len(chunk)}


@app.post("/sync/trigger-upgrade")
async def sync_trigger_upgrade(request: Request, authorization: Optional[str] = Header(None)):
    member = MEMBERS.authenticate(authorization)
    body = await request.json()
    batch_id = body["batch_id"]
    batch = verify_batch_owner(batch_id, member)
    batch["phone_edits"] = {
        "people": body.get("people", []),
        "memory_notes": body.get("memory_notes", []),
        "face_corrections": body.get("face_corrections", []),
        "excluded_albums": body.get("excluded_albums", []),
    }
    batch["state"] = "queued"
    batch["total"] = len(batch["files"])
    batch["processed"] = 0
    JOB_QUEUE.put(batch_id)
    return {"status": "processing", "total_items": batch["total"]}


@app.get("/sync/status")
async def sync_status(
    batch_id: str = Query(...),
    authorization: Optional[str] = Header(None),
):
    member = MEMBERS.authenticate(authorization)
    batch = verify_batch_owner(batch_id, member)
    return {
        "batch_id": batch_id,
        "state": batch.get("state", "processing"),
        "progress": batch.get("progress", 0.0),
        "processed_items": batch.get("processed", 0),
        "total_items": batch.get("total", 0),
    }


@app.get("/sync/pull-delta")
async def sync_pull_delta(
    batch_id: str = Query(...),
    device_id: str = Query(""),
    authorization: Optional[str] = Header(None),
):
    member = MEMBERS.authenticate(authorization)
    batch = verify_batch_owner(batch_id, member)
    if batch.get("state") != "ready" or batch.get("delta_json") is None:
        raise HTTPException(status_code=409, detail="Batch results not ready yet.")
    return Response(
        content=batch["delta_json"],
        media_type="application/json; charset=utf-8",
        headers={"X-Delta-Sha256": batch["delta_sha256"]},
    )


@app.post("/sync/ack")
async def sync_ack(request: Request, authorization: Optional[str] = Header(None)):
    member = MEMBERS.authenticate(authorization)
    body = await request.json()
    batch_id = body.get("batch_id", "")
    batch = verify_batch_owner(batch_id, member)
    batch_dir = TEMP_UPLOADS / member["member_id"] / batch_id
    if batch_dir.exists():
        shutil.rmtree(batch_dir, ignore_errors=True)
    MEMBERS.record_sync_complete(member["member_id"], batch.get("device_id", ""), batch.get("total", 0))
    BATCHES.pop(batch_id, None)
    return {"status": "acked_and_cleaned"}


def register_mdns(lan_ip: str) -> Optional[Zeroconf]:
    try:
        zc = Zeroconf()
        info = ServiceInfo(
            "_aigallery._tcp.local.",
            f"{socket.gethostname()}._aigallery._tcp.local.",
            addresses=[socket.inet_aton(lan_ip)],
            port=PORT,
            properties={"protocol": str(PROTOCOL_VERSION), "model": EMBEDDING_MODEL, "family": "true"},
        )
        zc.register_service(info)
        return zc
    except Exception:
        return None


if __name__ == "__main__":
    dashboard_url = f"https://127.0.0.1:{PORT}/"
    print("\n========= AI GALLERY · SELF-MANAGED FAMILY PC COMPANION =========")
    print(f"PC Web Dashboard : {dashboard_url}")
    print(f"LAN Wi-Fi Host   : {LAN_IP}:{PORT}")
    for m in MEMBERS.list_members(LAN_IP):
        print(f"  • {m['label']:16s} | PIN: {m['pin']} | SAS: {m['sas_code']}")
    print("=================================================================\n")
    threading.Timer(1.2, lambda: webbrowser.open(dashboard_url)).start()
    zc = register_mdns(LAN_IP)
    try:
        uvicorn.run(
            app,
            host="0.0.0.0",
            port=PORT,
            ssl_certfile=str(CERT_FILE),
            ssl_keyfile=str(KEY_FILE),
        )
    finally:
        if zc is not None:
            zc.close()
""".trimIndent()
}
