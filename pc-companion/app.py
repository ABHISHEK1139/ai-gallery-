#!/usr/bin/env python3
"""
AI Gallery — Standalone Family Home PC Companion (Protocol v2.2)
================================================================
100% Local Wi-Fi · Zero Cloud · Multi-Family Isolation · PyInstaller Ready

Run from source:
    python app.py

Or build a standalone Windows .exe / macOS / Linux executable:
    See pc-companion/README.md or run build_windows.bat / build_mac_linux.sh
"""

from __future__ import annotations

import os
import platform
import re
import shutil
import subprocess
import sys
import venv
from pathlib import Path

IS_FROZEN = bool(getattr(sys, "frozen", False))
APP_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
WORK_DIR = Path(os.environ.get("AIGALLERY_WORKDIR", Path.home() / ".ai_gallery_pc_helper")).resolve()
WORK_DIR.mkdir(parents=True, exist_ok=True)
VENV_DIR = WORK_DIR / ".venv"
CORE_PACKAGES = [
    "fastapi>=0.115.0",
    "uvicorn[standard]>=0.30.0",
    "cryptography>=43.0.0",
    "zeroconf>=0.132.0",
    "pillow>=10.4.0",
    "numpy>=1.26.0",
    "qrcode>=7.4.2",
]


def _venv_python() -> Path:
    if platform.system() == "Windows":
        return VENV_DIR / "Scripts" / "python.exe"
    return VENV_DIR / "bin" / "python"


def _bootstrap_self_managed_venv() -> None:
    """Auto-creates an isolated .venv when running app.py directly from source."""
    if IS_FROZEN or "--no-venv" in sys.argv or os.environ.get("AIGALLERY_BOOTSTRAPPED") == "1":
        return

    # If the active interpreter already has all core packages, run directly.
    try:
        import cryptography  # noqa: F401
        import fastapi  # noqa: F401
        import numpy  # noqa: F401
        import PIL  # noqa: F401
        import qrcode  # noqa: F401
        import uvicorn  # noqa: F401
        import zeroconf  # noqa: F401
        return
    except ImportError:
        pass

    vpy = _venv_python()
    if not vpy.exists():
        print("[Setup] First launch — creating isolated Python environment...")
        venv.EnvBuilder(with_pip=True).create(str(VENV_DIR))

    probe = [str(vpy), "-c", "import fastapi, uvicorn, cryptography, zeroconf, PIL, numpy, qrcode"]
    if subprocess.run(probe, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0:
        print("[Setup] Installing lightweight PC Companion packages (one-time)...")
        subprocess.check_call([str(vpy), "-m", "pip", "install", "--upgrade", "pip", "-q"])
        subprocess.check_call([str(vpy), "-m", "pip", "install", *CORE_PACKAGES])

    env = dict(os.environ)
    env["AIGALLERY_BOOTSTRAPPED"] = "1"
    print("[Setup] Launching AI Gallery Family PC Companion...")
    os.execve(str(vpy), [str(vpy), str(Path(__file__).resolve()), *sys.argv[1:]], env)


if __name__ == "__main__":
    _bootstrap_self_managed_venv()

# --- Core Runtime Imports ---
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
from urllib.parse import urlparse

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
EMBEDDING_MODEL = "google/embeddinggemma-2"
EMBEDDING_DIMS = 256
EMBEDDING_PROFILE = "embeddinggemma2_740m_mrl256_v2"
PORT = int(os.environ.get("AIGALLERY_PORT", "8765"))

TEMP_UPLOADS = (WORK_DIR / "temp_uploads").resolve()
TEMP_UPLOADS.mkdir(parents=True, exist_ok=True)
MODEL_CACHE_DIR = (WORK_DIR / "model_cache").resolve()
MODEL_CACHE_DIR.mkdir(parents=True, exist_ok=True)
AI_SITE_DIR = (WORK_DIR / "ai_packages").resolve()
AI_SITE_DIR.mkdir(parents=True, exist_ok=True)
if str(AI_SITE_DIR) not in sys.path:
    sys.path.insert(0, str(AI_SITE_DIR))
os.environ.setdefault("HF_HOME", str(MODEL_CACHE_DIR / "hf"))

CERT_FILE = WORK_DIR / "helper_cert.pem"
KEY_FILE = WORK_DIR / "helper_key.pem"
MEMBERS_FILE = WORK_DIR / "family_members.json"
DASHBOARD_FILE = APP_DIR / "dashboard.html"

BATCH_ID_RE = re.compile(r"^[A-Za-z0-9_-]{4,80}$")
SHA256_RE = re.compile(r"^[A-Fa-f0-9]{16,128}$")
MEMBER_ID_RE = re.compile(r"^mem_[a-f0-9]{12}$")
ALLOWED_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif", ".mp4", ".mov", ".mkv", ".webm", ".3gp"}
MAX_UPLOAD_CHUNK_BYTES = 32 * 1024 * 1024  # 32 MB per chunk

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


def _restrict_file_permissions(path: Path) -> None:
    if platform.system() != "Windows":
        try:
            os.chmod(path, 0o600)
        except OSError:
            pass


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
        _restrict_file_permissions(KEY_FILE)
        CERT_FILE.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    cert_obj = x509.load_pem_x509_certificate(CERT_FILE.read_bytes())
    der = cert_obj.public_bytes(serialization.Encoding.DER)
    return hashlib.sha256(der).hexdigest().lower()


def compute_sas(cert_sha256_hex: str, pin: str) -> str:
    digest = hashlib.sha256(f"{cert_sha256_hex.lower()}:{pin}".encode("utf-8")).hexdigest().upper()
    return f"{digest[0:4]}-{digest[4:8]}"


def get_lan_ip() -> str:
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.connect(("8.8.8.8", 80))
        ip = sock.getsockname()[0]
        sock.close()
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


def make_qr_data_uri(payload_str: str) -> str:
    """Generates a safe base64 SVG data URI rendered via <img> (never inline SVG DOM injection)."""
    try:
        import qrcode
        import qrcode.image.svg

        qr = qrcode.QRCode(border=2, box_size=6)
        qr.add_data(payload_str)
        qr.make(fit=True)
        img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
        buf = io.BytesIO()
        img.save(buf)
        b64 = base64.b64encode(buf.getvalue()).decode("ascii")
        return f"data:image/svg+xml;base64,{b64}"
    except Exception:
        return ""


def folder_size_mb(path: Path) -> float:
    if not path.exists():
        return 0.0
    total = sum(f.stat().st_size for f in path.rglob("*") if f.is_file())
    return round(total / (1024 * 1024), 2)


def _find_python_for_pip() -> Optional[str]:
    if not IS_FROZEN:
        return sys.executable
    vpy = _venv_python()
    if vpy.exists():
        return str(vpy)
    for candidate in ("python3", "python"):
        found = shutil.which(candidate)
        if found:
            return found
    return None


class SelfManagedAiInstaller:
    """Installs allowlisted AI engines and downloads official model weights on demand."""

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
            if isinstance(k, str) and k in valid:
                self.install_queue.put(k)
                added.append(k)
        return {"queued": added}

    def clear_cache(self) -> Dict[str, Any]:
        with self.lock:
            if self.active_install is not None:
                raise HTTPException(status_code=409, detail="Cannot clear cache while an install is active.")
        if MODEL_CACHE_DIR.exists():
            shutil.rmtree(MODEL_CACHE_DIR, ignore_errors=True)
            MODEL_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        return {"status": "cleared", "cache_mb": folder_size_mb(MODEL_CACHE_DIR)}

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
                py_exe = _find_python_for_pip()
                if not py_exe:
                    raise RuntimeError(
                        "Python 3.10+ is required on PATH to install optional AI packages from the standalone executable."
                    )
                pip_cmd = [py_exe, "-m", "pip", "install"]
                if IS_FROZEN:
                    pip_cmd.extend(["--target", str(AI_SITE_DIR)])
                pip_cmd.extend(spec["pip_packages"])
                subprocess.check_call(pip_cmd)

                with self.lock:
                    self.status_message = f"Downloading {spec['model_id']} weights..."

                env = dict(os.environ)
                existing_pp = env.get("PYTHONPATH", "")
                env["PYTHONPATH"] = f"{AI_SITE_DIR}{os.pathsep}{existing_pp}" if existing_pp else str(AI_SITE_DIR)

                if key == "embeddings":
                    subprocess.run(
                        [
                            py_exe,
                            "-c",
                            "from sentence_transformers import SentenceTransformer; SentenceTransformer('google/embeddinggemma-2')",
                        ],
                        env=env,
                        check=False,
                    )
                elif key == "whisper":
                    subprocess.run(
                        [
                            py_exe,
                            "-c",
                            "from faster_whisper import WhisperModel; WhisperModel('large-v3-turbo', device='cpu', compute_type='int8')",
                        ],
                        env=env,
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
            modules_out.append(
                {
                    "key": m["key"],
                    "title": m["title"],
                    "model_id": m["model_id"],
                    "size_gb": m["size_gb"],
                    "recommended": m["recommended"],
                    "role": m["role"],
                    "installed": installed,
                    "installing": active == m["key"],
                }
            )
        return {
            "active_install": active,
            "status_message": msg,
            "last_error": err,
            "free_disk_gb": free_disk_gb(),
            "cache_mb": folder_size_mb(MODEL_CACHE_DIR),
            "modules": modules_out,
            "build_mode": "Standalone Executable" if IS_FROZEN else "Python Source",
        }


class FamilyMemberStore:
    """Manages isolated per-phone family profiles (My Phone, Sister's Phone, Mom's Phone)."""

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
        _restrict_file_permissions(self.file_path)

    def create_member(self, label: str) -> Dict[str, Any]:
        with self.lock:
            clean = (str(label or "Family Phone")).strip()[:40] or "Family Phone"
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
                out.append(
                    {
                        "member_id": m["member_id"],
                        "label": m["label"],
                        "pin": m["pin"],
                        "sas_code": m["sas_code"],
                        "enabled": m.get("enabled", True),
                        "created_at": m.get("created_at"),
                        "last_sync_utc": m.get("last_sync_utc"),
                        "total_upgraded_items": int(m.get("total_upgraded_items", 0)),
                        "qr_payload": qr_json,
                        "qr_data_uri": make_qr_data_uri(qr_json),
                        "temp_mb": folder_size_mb(TEMP_UPLOADS / m["member_id"]),
                    }
                )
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
        if not MEMBER_ID_RE.match(member_id):
            return None
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                return None
            m["enabled"] = bool(enabled)
            self._save()
            return dict(m)

    def revoke_member(self, member_id: str) -> bool:
        if not MEMBER_ID_RE.match(member_id):
            return False
        with self.lock:
            if member_id not in self.members:
                return False
            self.members.pop(member_id, None)
            self._save()
        member_temp = (TEMP_UPLOADS / member_id).resolve()
        if str(member_temp).startswith(str(TEMP_UPLOADS) + os.sep):
            shutil.rmtree(member_temp, ignore_errors=True)
        return True

    def record_sync_complete(self, member_id: str, device_id: str, items_count: int) -> None:
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                return
            m["last_sync_utc"] = now_utc_iso()
            if device_id:
                m["last_device_id"] = str(device_id)[:120]
            m["total_upgraded_items"] = int(m.get("total_upgraded_items", 0)) + int(items_count)
            self._save()


class PcAiPipeline:
    """Lazy-loads whichever AI engines are installed (runs gracefully even with a partial install)."""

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

    def _ensure_embedder(self) -> None:
        if self.embedder is None:
            try:
                from sentence_transformers import SentenceTransformer

                self.embedder = SentenceTransformer(EMBEDDING_MODEL)
            except Exception:
                pass

    def _ensure_whisper(self) -> None:
        if self.whisper is None:
            try:
                from faster_whisper import WhisperModel

                self.whisper = WhisperModel("large-v3-turbo", device="auto", compute_type="int8")
            except Exception:
                pass

    def _ensure_ocr(self) -> None:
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


def require_localhost(request: Request, check_origin: bool = False) -> None:
    host = request.client.host if request.client else ""
    if host not in ("127.0.0.1", "::1", "localhost"):
        raise HTTPException(status_code=403, detail="PC Dashboard controls are restricted to localhost on this PC.")
    if check_origin:
        origin = request.headers.get("origin")
        if origin:
            parsed = urlparse(origin)
            if parsed.hostname not in ("127.0.0.1", "localhost", "::1") or parsed.port != PORT:
                raise HTTPException(status_code=403, detail="Cross-origin dashboard request rejected.")


def verify_batch_owner(batch_id: str, member: Dict[str, Any]) -> Dict[str, Any]:
    if not BATCH_ID_RE.match(batch_id):
        raise HTTPException(status_code=400, detail="Invalid batch identifier.")
    batch = BATCHES.get(batch_id)
    if not batch:
        raise HTTPException(status_code=404, detail="Unknown batch.")
    if batch.get("member_id") != member["member_id"]:
        raise HTTPException(status_code=403, detail="Cross-member access denied: isolated family sandbox.")
    return batch


def safe_member_batch_dir(member_id: str, batch_id: str) -> Path:
    if not MEMBER_ID_RE.match(member_id) or not BATCH_ID_RE.match(batch_id):
        raise HTTPException(status_code=400, detail="Invalid sandbox path component.")
    base_dir = (TEMP_UPLOADS / member_id).resolve()
    target_dir = (base_dir / batch_id).resolve()
    if not str(target_dir).startswith(str(base_dir) + os.sep):
        raise HTTPException(status_code=400, detail="Invalid sandbox target directory.")
    return target_dir


@app.get("/", response_class=HTMLResponse)
async def dashboard_home(request: Request):
    require_localhost(request)
    if not DASHBOARD_FILE.exists():
        raise HTTPException(status_code=500, detail="Dashboard UI file missing.")
    return HTMLResponse(DASHBOARD_FILE.read_text(encoding="utf-8"))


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
    require_localhost(request, check_origin=True)
    body = await request.json()
    keys = body.get("keys", [])
    return INSTALLER.enqueue(keys if isinstance(keys, list) else [])


@app.post("/api/cache/clear")
async def api_clear_cache(request: Request):
    require_localhost(request, check_origin=True)
    return INSTALLER.clear_cache()


@app.post("/api/members")
async def api_create_member(request: Request):
    require_localhost(request, check_origin=True)
    body = await request.json()
    return MEMBERS.create_member(body.get("label", "Family Phone"))


@app.post("/api/members/{member_id}/toggle")
async def api_toggle_member(member_id: str, request: Request):
    require_localhost(request, check_origin=True)
    body = await request.json()
    updated = MEMBERS.set_enabled(member_id, bool(body.get("enabled", True)))
    if not updated:
        raise HTTPException(status_code=404, detail="Member not found.")
    return updated


@app.delete("/api/members/{member_id}")
async def api_delete_member(member_id: str, request: Request):
    require_localhost(request, check_origin=True)
    if not MEMBERS.revoke_member(member_id):
        raise HTTPException(status_code=404, detail="Member not found.")
    return {"status": "revoked"}


@app.post("/sync/handshake")
async def sync_handshake(request: Request, authorization: Optional[str] = Header(None)):
    member = MEMBERS.authenticate(authorization)
    body = await request.json()
    raw_batch = str(body.get("batch_id") or f"batch_{secrets.token_hex(6)}")
    batch_id = raw_batch if BATCH_ID_RE.match(raw_batch) else f"batch_{secrets.token_hex(6)}"
    BATCHES[batch_id] = {
        "member_id": member["member_id"],
        "member_label": member["label"],
        "device_id": str(body.get("device_id", ""))[:120],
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
    if not SHA256_RE.match(x_original_sha256):
        raise HTTPException(status_code=400, detail="Invalid file hash format.")
    if x_byte_offset < 0:
        raise HTTPException(status_code=400, detail="Invalid byte offset.")
    media_type = "video" if x_media_type == "video" else "image"

    batch_dir = safe_member_batch_dir(member["member_id"], x_batch_id)
    batch_dir.mkdir(parents=True, exist_ok=True)
    raw_ext = Path(x_file_name).suffix.lower()
    ext = raw_ext if raw_ext in ALLOWED_EXTS else (".mp4" if media_type == "video" else ".jpg")
    target = (batch_dir / f"{x_original_sha256.lower()}{ext}").resolve()
    if not str(target).startswith(str(batch_dir) + os.sep):
        raise HTTPException(status_code=400, detail="Target path outside member sandbox.")

    chunk = await request.body()
    if len(chunk) > MAX_UPLOAD_CHUNK_BYTES:
        raise HTTPException(status_code=413, detail="Upload chunk exceeds limit.")

    mode = "wb" if x_byte_offset == 0 or not target.exists() else "r+b"
    with open(target, mode) as f:
        if x_byte_offset > 0:
            f.seek(x_byte_offset)
        f.write(chunk)
    batch["files"][x_original_sha256.lower()] = {"path": str(target), "media_type": media_type}
    return {"status": "ok", "offset": x_byte_offset + len(chunk)}


@app.post("/sync/trigger-upgrade")
async def sync_trigger_upgrade(request: Request, authorization: Optional[str] = Header(None)):
    member = MEMBERS.authenticate(authorization)
    body = await request.json()
    batch_id = str(body.get("batch_id", ""))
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
    batch_id = str(body.get("batch_id", ""))
    batch = verify_batch_owner(batch_id, member)
    batch_dir = safe_member_batch_dir(member["member_id"], batch_id)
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
    print("\n========= AI GALLERY · STANDALONE FAMILY PC COMPANION =========")
    print(f"PC Web Dashboard : {dashboard_url}")
    print(f"LAN Wi-Fi Host   : {LAN_IP}:{PORT}")
    print(f"Work Directory   : {WORK_DIR}")
    for m in MEMBERS.list_members(LAN_IP):
        print(f"  * {m['label']:16s} | PIN: {m['pin']} | SAS: {m['sas_code']}")
    print("===============================================================\n")
    if "--no-browser" not in sys.argv:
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
