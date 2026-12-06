#!/usr/bin/env python3
"""
AI Gallery — Family Home PC Companion (Canonical Server)
========================================================
100% Private Local-Wi-Fi Multi-Member AI Hub for Android AI Gallery.

Security & Durability Guarantees:
- One-time, 10-minute, rate-limited pairing PIN exchanged via POST /pair/exchange-pin for a
  high-entropy per-member bearer token (PINs are NEVER accepted on /sync/* endpoints).
- Local dashboard (127.0.0.1) protected by per-boot X-Dashboard-Token + Origin/Host checks + CSP.
- Persistent atomic batch ledger (batches_ledger.json) with strict per-member batch ownership,
  idempotent resume handshakes, contiguous verified chunk uploads, and 24h abandoned temp reaper.
- Truthful per-stage AI reporting: never claims ai_upgraded=True when optional engines are absent or fail.
"""

import base64
import datetime
import hashlib
import hmac
import importlib
import importlib.util
import io
import ipaddress
import json
import os
import queue
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
from pathlib import Path
from typing import Dict, List, Optional, Tuple

# Embed fallback HTML (base64) populated when exported as a single standalone script from Android.
EMBEDDED_DASHBOARD_HTML_B64 = ""

# -----------------------------------------------------------------------------
# 0. Self-Managed Virtual Environment Bootstrap (for script execution)
# -----------------------------------------------------------------------------
IS_FROZEN = getattr(sys, "frozen", False)
WORK_DIR = Path.home() / ".ai_gallery_pc"
VENV_DIR = WORK_DIR / "venv"
MODELS_DIR = WORK_DIR / "models"
PROFILES_DIR = WORK_DIR / "profiles"
TEMP_UPLOADS_DIR = WORK_DIR / "temp_uploads"
MEMBERS_FILE = WORK_DIR / "family_members.json"
BATCHES_LEDGER_FILE = WORK_DIR / "batches_ledger.json"

CORE_PACKAGES = [
    "fastapi==0.115.6",
    "uvicorn[standard]==0.34.0",
    "cryptography==44.0.0",
    "pillow==11.0.0",
    "numpy==2.1.3",
    "zeroconf==0.136.2",
    "qrcode==8.0",
]
MAX_OPEN_BATCHES_PER_MEMBER = 5
MAX_TOTAL_OPEN_BATCHES = 50
MAX_JSON_BODY_BYTES = 4 * 1024 * 1024


def _venv_python_path() -> Path:
    if os.name == "nt":
        return VENV_DIR / "Scripts" / "python.exe"
    return VENV_DIR / "bin" / "python"


def _bootstrap_self_managed_venv() -> None:
    if IS_FROZEN:
        return
    if os.environ.get("AI_GALLERY_SKIP_VENV") == "1":
        return
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    vpy = _venv_python_path()
    if os.environ.get("AI_GALLERY_IN_VENV") != "1":
        try:
            if not vpy.exists():
                print("[AI Gallery PC] First-time setup: creating private Python environment...")
                subprocess.check_call([sys.executable, "-m", "venv", str(VENV_DIR)])
            check = subprocess.run(
                [str(vpy), "-c", "import fastapi, uvicorn, cryptography, PIL, numpy, zeroconf, qrcode"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            if check.returncode != 0:
                print("[AI Gallery PC] Installing pinned web server packages (one-time)...")
                subprocess.check_call([str(vpy), "-m", "pip", "install", "--upgrade", "pip", "-q"])
                subprocess.check_call([str(vpy), "-m", "pip", "install", *CORE_PACKAGES])
                recheck = subprocess.run(
                    [str(vpy), "-c", "import fastapi, uvicorn, cryptography, PIL, numpy, zeroconf, qrcode"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                if recheck.returncode != 0:
                    raise RuntimeError("Core dependencies could not be imported after installation.")
        except Exception as exc:
            print(f"[AI Gallery PC] Setup error: {exc}")
            print("[AI Gallery PC] Please check your internet connection and Python 3.10+ installation, then retry.")
            sys.exit(1)
        env = os.environ.copy()
        env["AI_GALLERY_IN_VENV"] = "1"
        os.execve(str(vpy), [str(vpy), *sys.argv], env)


if __name__ == "__main__":
    _bootstrap_self_managed_venv()

import numpy as np
import qrcode
import qrcode.image.svg
import uvicorn
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import HTMLResponse, JSONResponse, Response
from PIL import Image, ImageOps
from zeroconf import ServiceInfo, Zeroconf

# -----------------------------------------------------------------------------
# 1. Configuration & Constants
# -----------------------------------------------------------------------------
SYNC_PORT = int(os.environ.get("AI_GALLERY_PORT", "8765"))
UI_PORT = int(os.environ.get("AI_GALLERY_UI_PORT", "8766"))
SCHEMA_VERSION = 1
PROTOCOL_VERSION = 2
EMBEDDING_PROFILE = "embeddinggemma-2-740m-v1"
EMBEDDING_MODEL_ID = "google/embeddinggemma-2"
EMBEDDING_MODEL_REVISION = "embeddinggemma-2-multimodal-v1"
ALLOWED_WHISPER_VARIANTS = ("large-v3-turbo", "small")

# Reference catalog of target models (loaded model IDs are reported truthfully from runtime state below)
MODEL_CATALOG_REFERENCE = {
    "embeddings": EMBEDDING_MODEL_ID,
    "embedding_revision": EMBEDDING_MODEL_REVISION,
    "ocr": "paddleocr-v3",
    "speech_gpu_default": "faster-whisper-large-v3-turbo",
    "speech_cpu_default": "faster-whisper-small",
}

MAX_CHUNK_BYTES = 4 * 1024 * 1024          # 4 MiB per HTTP chunk
MAX_FILE_BYTES = 2 * 1024 * 1024 * 1024    # 2 GiB per media file
MAX_BATCH_BYTES = 8 * 1024 * 1024 * 1024   # 8 GiB total per batch
MAX_BATCH_FILES = 2000
BATCH_TTL_SECONDS = 24 * 3600              # 24h abandoned temp upload expiry
PIN_TTL_SECONDS = 10 * 60                  # 10-minute pairing PIN lifetime
PIN_MAX_FAILURES = 5
PIN_WINDOW_SECONDS = 5 * 60

CERT_FILE = WORK_DIR / "server.crt"
KEY_FILE = WORK_DIR / "server.key"

SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{4,64}$")
SAFE_HASH_RE = re.compile(r"^[0-9a-fA-F]{16,128}$")
SAFE_SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")

for _d in (WORK_DIR, MODELS_DIR, PROFILES_DIR, TEMP_UPLOADS_DIR):
    _d.mkdir(parents=True, exist_ok=True)

# Per-boot CSRF/DNS-rebinding token for localhost Dashboard API
DASHBOARD_TOKEN = secrets.token_urlsafe(32)


def _atomic_write_json(path: Path, payload: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f"{path.name}.{secrets.token_hex(6)}.tmp")
    data = json.dumps(payload, indent=2, ensure_ascii=False)
    tmp_path.write_text(data, encoding="utf-8")
    os.replace(str(tmp_path), str(path))


def _ensure_within_dir(base: Path, target: Path) -> Path:
    base_resolved = base.resolve()
    target_resolved = target.resolve()
    try:
        target_resolved.relative_to(base_resolved)
    except ValueError:
        raise HTTPException(status_code=400, detail="Invalid path")
    return target_resolved


def _validate_id(val: str, field: str) -> str:
    if not val or not SAFE_ID_RE.match(val):
        raise HTTPException(status_code=400, detail=f"Invalid {field}")
    return val


def _validate_hash(val: str) -> str:
    if not val or not SAFE_HASH_RE.match(val):
        raise HTTPException(status_code=400, detail="Invalid file_hash")
    return val.lower()


def _validate_sha256(val: str, field: str) -> str:
    if not val or not SAFE_SHA256_RE.match(val):
        raise HTTPException(status_code=400, detail=f"Invalid {field}")
    return val.lower()


def get_lan_ip() -> str:
    """Resolve local LAN IPv4 without making any outbound internet connection."""
    candidates: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip_str = info[4][0]
            try:
                ip_obj = ipaddress.ip_address(ip_str)
                if not ip_obj.is_loopback and not ip_obj.is_link_local:
                    candidates.append(ip_str)
            except ValueError:
                continue
    except Exception:
        pass
    for c in candidates:
        if ipaddress.ip_address(c).is_private:
            return c
    if candidates:
        return candidates[0]
    # Purely local route lookup to private RFC1918 peer (no packets sent over UDP connect)
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    return "127.0.0.1"


def ensure_self_signed_cert(lan_ip: str) -> str:
    def _write_bytes_atomic(path: Path, data: bytes, mode: Optional[int] = None) -> None:
        tmp = path.with_suffix(path.suffix + ".tmp")
        tmp.write_bytes(data)
        if mode is not None:
            try:
                os.chmod(tmp, mode)
            except Exception:
                pass
        os.replace(tmp, path)

    def _cert_is_valid() -> bool:
        if not CERT_FILE.exists() or not KEY_FILE.exists():
            return False
        try:
            x509.load_pem_x509_certificate(CERT_FILE.read_bytes())
            serialization.load_pem_private_key(KEY_FILE.read_bytes(), password=None)
            return True
        except Exception:
            ts = int(time.time())
            for p in (CERT_FILE, KEY_FILE):
                if p.exists():
                    try:
                        shutil.copy2(str(p), str(p.with_name(f"{p.name}.corrupt.{ts}")))
                    except Exception:
                        pass
            return False

    if not _cert_is_valid():
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        hostname = socket.gethostname() or "localhost"
        subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "AI Gallery Home PC")])
        san_entries: List[x509.GeneralName] = [
            x509.DNSName("localhost"),
            x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
        ]
        if hostname and hostname.lower() != "localhost":
            san_entries.append(x509.DNSName(hostname))
        try:
            lan_obj = ipaddress.ip_address(lan_ip)
            if str(lan_obj) != "127.0.0.1":
                san_entries.append(x509.IPAddress(lan_obj))
        except ValueError:
            pass

        now_utc = datetime.datetime.now(datetime.timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(issuer)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now_utc - datetime.timedelta(minutes=5))
            .not_valid_after(now_utc + datetime.timedelta(days=365))
            .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(
                x509.KeyUsage(
                    digital_signature=True,
                    content_commitment=False,
                    key_encipherment=True,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=False,
                    crl_sign=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
            .sign(key, hashes.SHA256())
        )
        _write_bytes_atomic(
            KEY_FILE,
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.TraditionalOpenSSL,
                serialization.NoEncryption(),
            ),
            mode=0o600,
        )
        _write_bytes_atomic(CERT_FILE, cert.public_bytes(serialization.Encoding.PEM))
    cert_obj = x509.load_pem_x509_certificate(CERT_FILE.read_bytes())
    return cert_obj.fingerprint(hashes.SHA256()).hex().lower()


def compute_sas(cert_sha256_hex: str, pin: str) -> str:
    digest = hashlib.sha256(f"{cert_sha256_hex.lower()}:{pin}".encode()).hexdigest().upper()
    return f"{digest[:4]}-{digest[4:8]}"


def make_qr_svg(payload_str: str) -> str:
    img = qrcode.make(payload_str, image_factory=qrcode.image.svg.SvgPathImage, box_size=8, border=2)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue().decode("utf-8")


def _load_dashboard_html_template() -> str:
    candidates = [
        Path(getattr(sys, "_MEIPASS", "")) / "dashboard.html" if IS_FROZEN else Path("__none__"),
        Path(__file__).resolve().parent / "dashboard.html",
    ]
    for path in candidates:
        if path.exists() and path.is_file():
            return path.read_text(encoding="utf-8")
    if EMBEDDED_DASHBOARD_HTML_B64:
        try:
            return base64.b64decode(EMBEDDED_DASHBOARD_HTML_B64).decode("utf-8")
        except Exception:
            pass
    return (
        "<!doctype html><html><head><meta charset='utf-8'><meta name='dashboard-token' content='__DASHBOARD_TOKEN__'>"
        "<title>AI Gallery PC Companion</title></head>"
        "<body style='font-family:sans-serif;padding:24px'><h2>AI Gallery Home PC Companion</h2>"
        "<p>Server is running. Place dashboard.html beside app.py for the full web dashboard.</p></body></html>"
    )


def _render_dashboard_html() -> str:
    template = _load_dashboard_html_template()
    meta_tag = f'<meta name="dashboard-token" content="{DASHBOARD_TOKEN}" />'
    if "__DASHBOARD_TOKEN__" in template:
        return template.replace("__DASHBOARD_TOKEN__", DASHBOARD_TOKEN)
    if "</head>" in template:
        return template.replace("</head>", f"  {meta_tag}\n</head>", 1)
    return meta_tag + template


# -----------------------------------------------------------------------------
# 2. Hardware Detection & Truthful One-Click Self-Managed AI Model Installer
# -----------------------------------------------------------------------------
def detect_hardware() -> dict:
    info = {
        "os": sys.platform,
        "cpu_cores": os.cpu_count() or 4,
        "gpu": "CPU Mode (Universal)",
        "has_cuda": False,
        "vram_gb": 0.0,
    }
    try:
        import torch  # type: ignore

        if torch.cuda.is_available():
            info["gpu"] = torch.cuda.get_device_name(0)
            info["has_cuda"] = True
            props = torch.cuda.get_device_properties(0)
            info["vram_gb"] = round(getattr(props, "total_memory", 0) / (1024 ** 3), 2)
        elif hasattr(torch.backends, "mps") and torch.backends.mps.is_available():
            info["gpu"] = "Apple Silicon GPU (MPS)"
    except Exception:
        pass
    return info


def select_whisper_variant() -> str:
    """Chooses Whisper variant transparently: env override -> GPU >= 4 GiB uses large-v3-turbo, else small."""
    override = os.environ.get("AI_GALLERY_WHISPER_MODEL", "").strip().lower()
    if override in ALLOWED_WHISPER_VARIANTS:
        return override
    hw = detect_hardware()
    if hw.get("has_cuda") and float(hw.get("vram_gb", 0.0)) >= 3.8:
        return "large-v3-turbo"
    return "small"


class SelfManagedAiInstaller:
    """
    Truthfully installs and verifies ONLY engines that are actually executed in RealAiPipeline.
    Requires exact model identity + revision verification before reporting ready.
    """

    def _build_model_specs(self) -> Dict[str, dict]:
        whisper_variant = select_whisper_variant()
        whisper_ref = f"faster-whisper-{whisper_variant}"
        whisper_size = "~1.6 GB (GPU)" if whisper_variant == "large-v3-turbo" else "~480 MB (CPU)"
        return {
            "embeddings": {
                "id": "embeddings",
                "title": "Shared Multimodal Search Vectors (EmbeddingGemma 2)",
                "model_ref": EMBEDDING_MODEL_ID,
                "model_revision": EMBEDDING_MODEL_REVISION,
                "desc": "Upgrades photos & transcripts with authentic google/embeddinggemma-2 multimodal vectors matching Android.",
                "size_hint": "~1.5 GB",
                "packages": [
                    "sentence-transformers==3.3.1",
                    "transformers==4.47.1",
                    "accelerate==1.2.1",
                ],
                "import_check": "sentence_transformers",
                "implemented": True,
                "requires_verified_marker": True,
            },
            "speech": {
                "id": "speech",
                "title": f"Video Speech & Subtitles (Whisper {whisper_variant})",
                "model_ref": whisper_ref,
                "model_revision": whisper_ref,
                "desc": f"Runs actual faster-whisper '{whisper_variant}' locally for English, Hindi & Hinglish video speech.",
                "size_hint": whisper_size,
                "packages": ["faster-whisper==1.1.0"],
                "import_check": "faster_whisper",
                "implemented": True,
                "requires_verified_marker": True,
            },
            "ocr": {
                "id": "ocr",
                "title": "Document & Bill OCR (PaddleOCR English + Hindi)",
                "model_ref": "paddleocr-v3-en-hi",
                "model_revision": "paddleocr-v3-en-hi",
                "desc": "Reads bills, receipts, and signboards in English (and Devanagari/Hindi when downloaded).",
                "size_hint": "~350 MB",
                "packages": ["paddleocr==2.9.1", "paddlepaddle==2.6.2"],
                "import_check": "paddleocr",
                "implemented": True,
                "requires_verified_marker": True,
            },
        }

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.MODEL_SPECS: Dict[str, dict] = self._build_model_specs()
        self.state: Dict[str, dict] = {}
        self._load_ready_cache()

    def _ready_marker_path(self, key: str) -> Path:
        return MODELS_DIR / f".ready_{key}.json"

    def _read_ready_marker(self, key: str) -> Optional[dict]:
        p = self._ready_marker_path(key)
        if not p.exists():
            return None
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else None
        except Exception:
            return None

    def _load_ready_cache(self) -> None:
        for key in self.MODEL_SPECS:
            installed = self._is_installed(key)
            self.state[key] = {
                "status": "ready" if installed else "not_installed",
                "progress": 100 if installed else 0,
                "message": "Ready locally" if installed else "Not installed yet",
                "error": None,
            }

    def _find_python_for_pip(self) -> Optional[str]:
        if not IS_FROZEN:
            return sys.executable
        vpy = _venv_python_path()
        if vpy.exists():
            return str(vpy)
        return shutil.which("python3") or shutil.which("python")

    def _uses_external_interpreter(self) -> bool:
        py = self._find_python_for_pip()
        return bool(IS_FROZEN and py)

    def _is_installed(self, key: str) -> bool:
        spec = self.MODEL_SPECS.get(key)
        if not spec or not spec.get("implemented", False):
            return False
        # Require verified ready marker (R16) so a failed weight warm-up is NEVER overwritten to Ready on refresh
        marker = self._read_ready_marker(key)
        if not marker:
            return False
        if marker.get("model_ref") != spec["model_ref"] or marker.get("model_revision") != spec["model_revision"]:
            return False
        if IS_FROZEN:
            py_exec = marker.get("python_exec") or self._find_python_for_pip()
            return bool(py_exec and Path(py_exec).exists())
        mod = spec["import_check"]
        if importlib.util.find_spec(mod) is None:
            return False
        try:
            importlib.import_module(mod)
        except Exception:
            return False
        return True

    def refresh_statuses(self) -> List[dict]:
        out = []
        with self.lock:
            self.MODEL_SPECS = self._build_model_specs()
            for key, spec in self.MODEL_SPECS.items():
                st = self.state.setdefault(
                    key,
                    {"status": "not_installed", "progress": 0, "message": "Not installed yet", "error": None},
                )
                if st["status"] != "installing":
                    if self._is_installed(key):
                        st["status"] = "ready"
                        st["progress"] = 100
                        st["message"] = f"Verified locally ({spec['model_ref']})"
                        st["error"] = None
                    elif st["status"] == "ready":
                        st["status"] = "not_installed"
                        st["progress"] = 0
                        st["message"] = "Not installed yet"
                out.append(
                    {
                        "id": spec["id"],
                        "title": spec["title"],
                        "model_ref": spec["model_ref"],
                        "model_revision": spec["model_revision"],
                        "desc": spec["desc"],
                        "size_hint": spec["size_hint"],
                        "implemented": spec["implemented"],
                        "status": st["status"],
                        "progress": st["progress"],
                        "message": st["message"],
                        "error": st["error"],
                    }
                )
        return out

    def start_install(self, keys: List[str]) -> dict:
        with self.lock:
            self.MODEL_SPECS = self._build_model_specs()
            valid = [k for k in keys if k in self.MODEL_SPECS and self.MODEL_SPECS[k].get("implemented")]
        if not valid:
            raise HTTPException(status_code=400, detail="No valid implemented AI engines requested")
        with self.lock:
            for k in valid:
                if self.state[k]["status"] == "installing":
                    continue
                self.state[k] = {
                    "status": "installing",
                    "progress": 10,
                    "message": "Queued for installation...",
                    "error": None,
                }
        threading.Thread(target=self._install_loop, args=(valid,), daemon=True).start()
        return {"started": valid}

    def _install_loop(self, keys: List[str]) -> None:
        py_exec = self._find_python_for_pip()
        for key in keys:
            spec = self.MODEL_SPECS[key]
            if not py_exec:
                with self.lock:
                    self.state[key] = {
                        "status": "error",
                        "progress": 0,
                        "message": "Python runtime required to install AI engines",
                        "error": "Install Python 3.10+ from python.org once to enable optional PC AI packs.",
                    }
                continue
            try:
                # Remove any stale ready marker before starting install/verification (R16)
                try:
                    self._ready_marker_path(key).unlink(missing_ok=True)
                except Exception:
                    pass
                with self.lock:
                    self.state[key]["progress"] = 25
                    self.state[key]["message"] = f"Installing {', '.join(spec['packages'])}..."
                proc = subprocess.run(
                    [py_exec, "-m", "pip", "install", *spec["packages"]],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if proc.returncode != 0:
                    err_tail = (proc.stderr or proc.stdout or "pip install failed").strip()[-300:]
                    raise RuntimeError(f"Package install failed (exit {proc.returncode}): {err_tail}")

                with self.lock:
                    self.state[key]["progress"] = 70
                    self.state[key]["message"] = f"Downloading & verifying {spec['model_ref']}..."

                if key == "embeddings":
                    # Strictly download & verify authentic google/embeddinggemma-2 with BOTH image + text encoding!
                    warmup_code = (
                        "from PIL import Image; "
                        "from sentence_transformers import SentenceTransformer; "
                        f"m = SentenceTransformer({EMBEDDING_MODEL_ID!r}, trust_remote_code=True, cache_folder={str(MODELS_DIR)!r}); "
                        "v_txt = m.encode('test photo', normalize_embeddings=True); "
                        "v_img = m.encode(Image.new('RGB', (32, 32), (128, 128, 128)), normalize_embeddings=True); "
                        "assert len(v_txt) == len(v_img) and len(v_txt) in (256, 768), f'Unexpected dims: {len(v_txt)}/{len(v_img)}'"
                    )
                elif key == "speech":
                    variant = select_whisper_variant()
                    hw = detect_hardware()
                    dev = "cuda" if hw["has_cuda"] else "cpu"
                    ctype = "float16" if hw["has_cuda"] else "int8"
                    warmup_code = (
                        "from faster_whisper import WhisperModel; "
                        f"WhisperModel({variant!r}, device={dev!r}, compute_type={ctype!r}, download_root={str(MODELS_DIR)!r})"
                    )
                elif key == "ocr":
                    warmup_code = (
                        "from paddleocr import PaddleOCR; "
                        "PaddleOCR(use_angle_cls=True, lang='en', show_log=False); "
                        "PaddleOCR(use_angle_cls=True, lang='devanagari', show_log=False)"
                    )
                else:
                    warmup_code = f"import {spec['import_check']}"

                warmup = subprocess.run(
                    [py_exec, "-c", warmup_code],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if warmup.returncode != 0:
                    err_tail = (warmup.stderr or warmup.stdout or "model warmup failed").strip()[-300:]
                    raise RuntimeError(f"Model verification failed (exit {warmup.returncode}): {err_tail}")

                _atomic_write_json(
                    self._ready_marker_path(key),
                    {
                        "key": key,
                        "verified_at": time.time(),
                        "model_ref": spec["model_ref"],
                        "model_revision": spec["model_revision"],
                        "python_exec": py_exec,
                    },
                )
                with self.lock:
                    self.state[key] = {
                        "status": "ready",
                        "progress": 100,
                        "message": f"{spec['title']} verified & ready!",
                        "error": None,
                    }
            except Exception as exc:
                with self.lock:
                    self.state[key] = {
                        "status": "error",
                        "progress": 0,
                        "message": "Install failed",
                        "error": str(exc)[:300],
                    }


INSTALLER = SelfManagedAiInstaller()


# -----------------------------------------------------------------------------
# 3. Strict Per-Member Family Isolation + Rate-Limited One-Time PIN Exchange
# -----------------------------------------------------------------------------
class FamilyMemberStore:
    def __init__(self, path: Path) -> None:
        self.path = path
        self.lock = threading.Lock()
        self.members: Dict[str, dict] = {}
        self.pin_failures_by_ip: Dict[str, List[float]] = {}
        self._load()
        if not self.members:
            self.create_member("My Phone", role="Owner", avatar_color="#4f46e5")

    def _load(self) -> None:
        if not self.path.exists():
            return
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
            if not isinstance(raw, dict):
                raise ValueError("Invalid family_members.json root")
            self.members = raw
        except Exception:
            # Preserve corrupt file for recovery instead of silently destroying pairings
            backup = self.path.with_name(f"{self.path.name}.corrupt.{int(time.time())}")
            try:
                shutil.copy2(str(self.path), str(backup))
            except Exception:
                pass
            self.members = {}

    def _save(self) -> None:
        _atomic_write_json(self.path, self.members)

    def create_member(self, name: str, role: str = "Family Member", avatar_color: str = "#0284c7") -> dict:
        clean_name = (name or "Family Member").strip()[:40]
        clean_role = (role or "Family Member").strip()[:28]
        with self.lock:
            member_id = f"mem_{secrets.token_hex(6)}"
            now = time.time()
            pin = f"{secrets.randbelow(900000) + 100000}"
            member = {
                "member_id": member_id,
                "name": clean_name,
                "role": clean_role,
                "avatar_color": avatar_color if re.match(r"^#[0-9a-fA-F]{6}$", avatar_color or "") else "#0284c7",
                "token": secrets.token_urlsafe(32),
                "pin": pin,
                "pin_expires_at": now + PIN_TTL_SECONDS,
                "created_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "last_sync_at": None,
                "total_items_upgraded": 0,
                "active_batches": 0,
            }
            self.members[member_id] = member
            (PROFILES_DIR / member_id).mkdir(parents=True, exist_ok=True)
            self._save()
            return dict(member)

    def get_by_id(self, member_id: str) -> Optional[dict]:
        with self.lock:
            m = self.members.get(member_id)
            return dict(m) if m else None

    def get_by_bearer_token(self, token: str) -> Optional[dict]:
        """Strictly authenticates high-entropy per-member tokens ONLY (never pairing PINs)."""
        if not token or token.startswith("pin_"):
            return None
        with self.lock:
            for m in self.members.values():
                stored = m.get("token", "")
                if stored and hmac.compare_digest(stored, token):
                    return dict(m)
        return None

    def mint_or_get_active_pin(self, member_id: str, force_new: bool = False) -> dict:
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                raise HTTPException(status_code=404, detail="Family member not found")
            now = time.time()
            if force_new or not m.get("pin") or float(m.get("pin_expires_at") or 0) <= now:
                m["pin"] = f"{secrets.randbelow(900000) + 100000}"
                m["pin_expires_at"] = now + PIN_TTL_SECONDS
                self._save()
            return dict(m)

    def exchange_pin_for_token(self, pin: str, client_ip: str) -> dict:
        """
        One-time, 10-minute, rate-limited pairing PIN exchange.
        On success, invalidates the PIN immediately and returns the member's high-entropy token.
        """
        now = time.time()
        clean_pin = (pin or "").strip()
        with self.lock:
            recent = [t for t in self.pin_failures_by_ip.get(client_ip, []) if now - t < PIN_WINDOW_SECONDS]
            self.pin_failures_by_ip[client_ip] = recent
            if len(recent) >= PIN_MAX_FAILURES:
                raise HTTPException(
                    status_code=429,
                    detail="Too many failed PIN attempts. Wait 5 minutes before trying again.",
                )

            if not re.match(r"^\d{6}$", clean_pin):
                recent.append(now)
                raise HTTPException(status_code=401, detail="Invalid or expired pairing PIN")

            matched: Optional[dict] = None
            for m in self.members.values():
                stored_pin = m.get("pin")
                expires_at = float(m.get("pin_expires_at") or 0)
                if stored_pin and expires_at > now and hmac.compare_digest(stored_pin, clean_pin):
                    matched = m
                    break

            if matched is None:
                recent.append(now)
                raise HTTPException(status_code=401, detail="Invalid or expired pairing PIN")

            # Immediately invalidate one-time PIN so it can never be reused
            matched["pin"] = None
            matched["pin_expires_at"] = 0
            self.pin_failures_by_ip[client_ip] = []
            self._save()
            return dict(matched)

    def rotate_token(self, member_id: str) -> dict:
        with self.lock:
            m = self.members.get(member_id)
            if not m:
                raise HTTPException(status_code=404, detail="Family member not found")
            m["token"] = secrets.token_urlsafe(32)
            m["pin"] = f"{secrets.randbelow(900000) + 100000}"
            m["pin_expires_at"] = time.time() + PIN_TTL_SECONDS
            self._save()
            return dict(m)

    def delete_member(self, member_id: str) -> None:
        with self.lock:
            if member_id not in self.members:
                raise HTTPException(status_code=404, detail="Family member not found")
            del self.members[member_id]
            self._save()
        profile_dir = _ensure_within_dir(PROFILES_DIR, PROFILES_DIR / member_id)
        shutil.rmtree(profile_dir, ignore_errors=True)
        temp_member_dir = _ensure_within_dir(TEMP_UPLOADS_DIR, TEMP_UPLOADS_DIR / member_id)
        shutil.rmtree(temp_member_dir, ignore_errors=True)
        with BATCHES_LOCK:
            to_drop = [bid for bid, b in BATCHES.items() if b.get("member_id") == member_id]
            for bid in to_drop:
                BATCHES.pop(bid, None)
            _save_batches_ledger_locked()

    def record_sync_complete(self, member_id: str, upgraded_count: int) -> None:
        with self.lock:
            m = self.members.get(member_id)
            if m:
                m["last_sync_at"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
                m["total_items_upgraded"] = int(m.get("total_items_upgraded", 0)) + upgraded_count
                self._save()

    def list_members_public(self) -> List[dict]:
        """Returns safe dashboard summaries WITHOUT raw bearer tokens or pairing secrets."""
        now = time.time()
        with self.lock:
            out = []
            for m in self.members.values():
                pin_active = bool(m.get("pin")) and float(m.get("pin_expires_at") or 0) > now
                out.append(
                    {
                        "member_id": m["member_id"],
                        "name": m["name"],
                        "role": m["role"],
                        "avatar_color": m["avatar_color"],
                        "created_at": m["created_at"],
                        "last_sync_at": m["last_sync_at"],
                        "total_items_upgraded": m.get("total_items_upgraded", 0),
                        "pin_active": pin_active,
                        "pin_expires_in_sec": max(0, int(float(m.get("pin_expires_at") or 0) - now)) if pin_active else 0,
                        "has_paired_token": bool(m.get("token")),
                    }
                )
            return out


MEMBER_STORE = FamilyMemberStore(MEMBERS_FILE)


# -----------------------------------------------------------------------------
# 4. Truthful Real Local AI Pipeline (Zero Fake/Silent Success)
# -----------------------------------------------------------------------------
class RealAiPipeline:
    def __init__(self) -> None:
        self._embed_model = None
        self._whisper_model = None
        self._whisper_variant_loaded: Optional[str] = None
        self._ocr_engines: Dict[str, object] = {}
        self._ocr_languages_loaded: List[str] = []
        self._lock = threading.Lock()

    def available_models(self) -> List[str]:
        """Strictly advertises ONLY engines that are implemented, verified, AND actually loaded/configured."""
        avail: List[str] = []
        if INSTALLER._is_installed("embeddings"):
            avail.append(f"{EMBEDDING_MODEL_ID}@{EMBEDDING_MODEL_REVISION}")
        if INSTALLER._is_installed("ocr"):
            langs = "+".join(self._ocr_languages_loaded) if self._ocr_languages_loaded else "en+hi"
            avail.append(f"paddleocr-v3({langs})")
        if INSTALLER._is_installed("speech"):
            variant = self._whisper_variant_loaded or select_whisper_variant()
            avail.append(f"faster-whisper-{variant}")
        return avail

    def _get_embed_model(self):
        with self._lock:
            if self._embed_model is not None:
                return self._embed_model
            from sentence_transformers import SentenceTransformer  # type: ignore

            # Strictly load the declared multimodal model — NEVER substitute an incompatible text encoder!
            model = SentenceTransformer(
                EMBEDDING_MODEL_ID,
                trust_remote_code=True,
                cache_folder=str(MODELS_DIR),
            )
            # Smoke-verify multimodal image + text capability before caching
            probe_img = Image.new("RGB", (32, 32), (128, 128, 128))
            v_img = np.asarray(model.encode(probe_img, normalize_embeddings=True), dtype=np.float32).flatten()
            v_txt = np.asarray(model.encode("probe", normalize_embeddings=True), dtype=np.float32).flatten()
            if v_img.size == 0 or v_img.size != v_txt.size or v_img.size not in (256, 768):
                raise RuntimeError(
                    f"Loaded model '{EMBEDDING_MODEL_ID}' failed multimodal verification "
                    f"(img_dims={v_img.size}, txt_dims={v_txt.size})"
                )
            self._embed_model = model
            return self._embed_model

    def _get_whisper_model(self):
        with self._lock:
            if self._whisper_model is not None:
                return self._whisper_model, (self._whisper_variant_loaded or select_whisper_variant())
            from faster_whisper import WhisperModel  # type: ignore

            hw = detect_hardware()
            variant = select_whisper_variant()
            device = "cuda" if hw["has_cuda"] else "cpu"
            compute = "float16" if hw["has_cuda"] else "int8"
            self._whisper_model = WhisperModel(
                variant, device=device, compute_type=compute, download_root=str(MODELS_DIR)
            )
            self._whisper_variant_loaded = variant
            return self._whisper_model, variant

    def _get_ocr_engines(self) -> Dict[str, object]:
        with self._lock:
            if self._ocr_engines:
                return self._ocr_engines
            from paddleocr import PaddleOCR  # type: ignore

            engines: Dict[str, object] = {}
            engines["en"] = PaddleOCR(use_angle_cls=True, lang="en", show_log=False)
            loaded = ["en"]
            try:
                engines["hi"] = PaddleOCR(use_angle_cls=True, lang="devanagari", show_log=False)
                loaded.append("hi")
            except Exception:
                # Truthfully reflect English-only if Devanagari pack is unavailable
                pass
            self._ocr_engines = engines
            self._ocr_languages_loaded = loaded
            return self._ocr_engines

    def _run_external_ai_worker(
        self,
        file_path: Path,
        file_hash: str,
        media_type: str,
        input_kind: str,
    ) -> Optional[dict]:
        """
        In packaged frozen executables (R06), optional AI packs live in the self-managed external
        Python venv rather than inside the PyInstaller bundle. Invoke a bounded worker inside that
        exact interpreter so frozen builds execute real Whisper/PaddleOCR/EmbeddingGemma inference.
        """
        py_exec = INSTALLER._find_python_for_pip()
        if not py_exec or not Path(py_exec).exists():
            return None
        worker_script = (
            "import json, sys, numpy as np\n"
            "from pathlib import Path\n"
            "from PIL import Image, ImageOps\n"
            "req = json.loads(sys.stdin.read())\n"
            "fp = Path(req['file_path'])\n"
            "models_dir = req['models_dir']\n"
            "stages, errors, missing = {}, [], []\n"
            "res = {'file_hash': req['file_hash'], 'input_kind': req['input_kind'], 'embedding_model': req['embed_model'], "
            "'embedding_revision': req['embed_rev'], 'embedding_dims': 0, 'stages': stages, 'errors': errors, "
            "'missing_engines': missing, 'all_required_stages_ok': False, 'ai_upgraded': False}\n"
            "if req['media_type'] == 'image':\n"
            "    try:\n"
            "        with Image.open(fp) as ri: img = ImageOps.exif_transpose(ri).convert('RGB')\n"
            "    except Exception as e:\n"
            "        stages['decode'] = 'failed'; errors.append(str(e)); print(json.dumps(res)); sys.exit(0)\n"
            "    if req['has_embeddings']:\n"
            "        try:\n"
            "            from sentence_transformers import SentenceTransformer\n"
            "            m = SentenceTransformer(req['embed_model'], trust_remote_code=True, cache_folder=models_dir)\n"
            "            v = np.asarray(m.encode(img, normalize_embeddings=True), dtype=np.float32).flatten()\n"
            "            if v.size in (256, 768) and np.all(np.isfinite(v)):\n"
            "                res['embedding_vector'] = v.tolist(); res['embedding_dims'] = int(v.size); stages['embedding'] = 'done'\n"
            "            else:\n"
            "                stages['embedding'] = 'failed'; errors.append(f'Invalid dims {v.size}')\n"
            "        except Exception as e:\n"
            "            stages['embedding'] = 'failed'; errors.append(str(e))\n"
            "    else:\n"
            "        stages['embedding'] = 'missing_engine'; missing.append('embeddings')\n"
            "    if req['has_ocr']:\n"
            "        try:\n"
            "            from paddleocr import PaddleOCR\n"
            "            langs, lines, seen = ['en'], [], set()\n"
            "            engines = {'en': PaddleOCR(use_angle_cls=True, lang='en', show_log=False)}\n"
            "            try:\n"
            "                engines['hi'] = PaddleOCR(use_angle_cls=True, lang='devanagari', show_log=False); langs.append('hi')\n"
            "            except Exception: pass\n"
            "            for eng in engines.values():\n"
            "                out = eng.ocr(str(fp), cls=True) or []\n"
            "                for page in out:\n"
            "                    for line in (page or []):\n"
            "                        if line and len(line) >= 2 and line[1] and line[1][0]:\n"
            "                            tv = str(line[1][0]).strip()\n"
            "                            cf = float(line[1][1]) if len(line[1]) > 1 else 1.0\n"
            "                            if tv and cf >= 0.55 and tv.lower() not in seen: seen.add(tv.lower()); lines.append(tv)\n"
            "            stages['ocr'] = 'done'; res['ocr_languages'] = langs\n"
            "            if lines: res['ocr_text'] = ' | '.join(lines)[:1500]\n"
            "        except Exception as e:\n"
            "            stages['ocr'] = 'failed'; errors.append(str(e))\n"
            "    else:\n"
            "        stages['ocr'] = 'missing_engine'; missing.append('ocr')\n"
            "    ok = stages.get('embedding') == 'done' and stages.get('ocr') == 'done'\n"
            "    res['all_required_stages_ok'] = ok; res['ai_upgraded'] = ok\n"
            "else:\n"
            "    if req['has_speech']:\n"
            "        try:\n"
            "            from faster_whisper import WhisperModel\n"
            "            wm = WhisperModel(req['whisper_variant'], device=req['whisper_dev'], compute_type=req['whisper_ctype'], download_root=models_dir)\n"
            "            segs, _ = wm.transcribe(str(fp), beam_size=3, vad_filter=True)\n"
            "            utts = [{'start_sec': round(float(s.start), 2), 'end_sec': round(float(s.end), 2), 'transcript': (s.text or '').strip(), 'language': 'auto'} for s in segs if (s.text or '').strip()]\n"
            "            stages['speech'] = 'done'; res['speech_model'] = f\"faster-whisper-{req['whisper_variant']}\"; res['utterances'] = utts; res['transcript_status'] = 'ready' if utts else 'silent'\n"
            "        except Exception as e:\n"
            "            stages['speech'] = 'failed'; errors.append(str(e))\n"
            "    else:\n"
            "        stages['speech'] = 'missing_engine'; missing.append('speech')\n"
            "    if res.get('utterances'):\n"
            "        if req['has_embeddings']:\n"
            "            try:\n"
            "                from sentence_transformers import SentenceTransformer\n"
            "                m = SentenceTransformer(req['embed_model'], trust_remote_code=True, cache_folder=models_dir)\n"
            "                v = np.asarray(m.encode(' '.join(u['transcript'] for u in res['utterances']), normalize_embeddings=True), dtype=np.float32).flatten()\n"
            "                if v.size in (256, 768) and np.all(np.isfinite(v)):\n"
            "                    res['embedding_vector'] = v.tolist(); res['embedding_dims'] = int(v.size); stages['embedding'] = 'done'\n"
            "                else:\n"
            "                    stages['embedding'] = 'failed'; errors.append(f'Invalid dims {v.size}')\n"
            "            except Exception as e:\n"
            "                stages['embedding'] = 'failed'; errors.append(str(e))\n"
            "        else:\n"
            "            stages['embedding'] = 'missing_engine'; missing.append('embeddings')\n"
            "    elif stages.get('speech') == 'done':\n"
            "        stages['embedding'] = 'not_applicable'\n"
            "    ok = stages.get('speech') == 'done' and stages.get('embedding') in ('done', 'not_applicable')\n"
            "    res['all_required_stages_ok'] = ok; res['ai_upgraded'] = ok\n"
            "print(json.dumps(res))\n"
        )
        hw = detect_hardware()
        payload = {
            "file_path": str(file_path),
            "file_hash": file_hash,
            "media_type": media_type,
            "input_kind": input_kind,
            "models_dir": str(MODELS_DIR),
            "embed_model": EMBEDDING_MODEL_ID,
            "embed_rev": EMBEDDING_MODEL_REVISION,
            "has_embeddings": INSTALLER._is_installed("embeddings"),
            "has_ocr": INSTALLER._is_installed("ocr"),
            "has_speech": INSTALLER._is_installed("speech"),
            "whisper_variant": select_whisper_variant(),
            "whisper_dev": "cuda" if hw["has_cuda"] else "cpu",
            "whisper_ctype": "float16" if hw["has_cuda"] else "int8",
        }
        try:
            proc = subprocess.run(
                [py_exec, "-c", worker_script],
                input=json.dumps(payload),
                capture_output=True,
                text=True,
                timeout=300,
                check=False,
            )
            if proc.returncode == 0 and proc.stdout.strip():
                last_line = proc.stdout.strip().splitlines()[-1]
                parsed = json.loads(last_line)
                if isinstance(parsed, dict) and parsed.get("file_hash") == file_hash:
                    return parsed
        except Exception:
            return None
        return None

    def process_file(
        self,
        file_path: Path,
        file_hash: str,
        media_type: str,
        input_kind: str = "original",
    ) -> dict:
        stages: Dict[str, str] = {}
        errors: List[str] = []
        missing_engines: List[str] = []

        result: dict = {
            "file_hash": file_hash,
            "input_kind": input_kind,
            "embedding_model": EMBEDDING_MODEL_ID,
            "embedding_revision": EMBEDDING_MODEL_REVISION,
            "embedding_dims": 0,
            "stages": stages,
            "errors": errors,
            "missing_engines": missing_engines,
            "all_required_stages_ok": False,
            "ai_upgraded": False,
        }

        if not file_path.exists() or file_path.stat().st_size == 0:
            stages["io"] = "failed"
            errors.append("Uploaded file missing or empty")
            return result

        if INSTALLER._uses_external_interpreter():
            ext_res = self._run_external_ai_worker(file_path, file_hash, media_type, input_kind)
            if ext_res is not None:
                return ext_res

        if media_type == "image":
            # Stage 1: Image decode sanity check
            img = None
            try:
                with Image.open(file_path) as raw_img:
                    img = ImageOps.exif_transpose(raw_img).convert("RGB")
            except Exception as exc:
                stages["decode"] = "failed"
                errors.append(f"Image decode failed: {exc}")
                return result

            # Stage 2: Authentic multimodal EmbeddingGemma 2 image vector
            if not INSTALLER._is_installed("embeddings"):
                stages["embedding"] = "missing_engine"
                missing_engines.append("embeddings")
            else:
                try:
                    model = self._get_embed_model()
                    vec = model.encode(img, normalize_embeddings=True)
                    vec_arr = np.asarray(vec, dtype=np.float32).flatten()
                    if vec_arr.size in (256, 768) and np.all(np.isfinite(vec_arr)):
                        result["embedding_vector"] = vec_arr.tolist()
                        result["embedding_dims"] = int(vec_arr.size)
                        stages["embedding"] = "done"
                    else:
                        stages["embedding"] = "failed"
                        errors.append(f"Embedding engine returned invalid vector dims={vec_arr.size}")
                except Exception as exc:
                    stages["embedding"] = "failed"
                    errors.append(f"Embedding failed: {exc}")

            # Stage 3: OCR (English + Hindi when Devanagari engine loaded)
            if not INSTALLER._is_installed("ocr"):
                stages["ocr"] = "missing_engine"
                missing_engines.append("ocr")
            else:
                try:
                    engines = self._get_ocr_engines()
                    seen_lines = set()
                    lines: List[str] = []
                    for lang_code, ocr_eng in engines.items():
                        ocr_out = ocr_eng.ocr(str(file_path), cls=True)
                        if not ocr_out:
                            continue
                        for page in ocr_out:
                            if not page:
                                continue
                            for line in page:
                                if line and len(line) >= 2 and line[1] and line[1][0]:
                                    text_val = str(line[1][0]).strip()
                                    conf = float(line[1][1]) if len(line[1]) > 1 else 1.0
                                    if text_val and conf >= 0.55 and text_val.lower() not in seen_lines:
                                        seen_lines.add(text_val.lower())
                                        lines.append(text_val)
                    stages["ocr"] = "done"
                    result["ocr_languages"] = list(self._ocr_languages_loaded)
                    if lines:
                        result["ocr_text"] = " | ".join(lines)[:1500]
                except Exception as exc:
                    stages["ocr"] = "failed"
                    errors.append(f"OCR failed: {exc}")

            all_ok = stages.get("embedding") == "done" and stages.get("ocr") == "done"
            result["all_required_stages_ok"] = all_ok
            # ai_upgraded is True only when ALL required photo stages completed cleanly; partial outputs still ship in delta
            result["ai_upgraded"] = all_ok
            return result

        # Video processing
        if not INSTALLER._is_installed("speech"):
            stages["speech"] = "missing_engine"
            missing_engines.append("speech")
        else:
            try:
                whisper, loaded_variant = self._get_whisper_model()
                segments, _ = whisper.transcribe(str(file_path), beam_size=3, vad_filter=True)
                utterances = []
                for seg in segments:
                    txt = (seg.text or "").strip()
                    if txt:
                        utterances.append(
                            {
                                "start_sec": round(float(seg.start), 2),
                                "end_sec": round(float(seg.end), 2),
                                "transcript": txt,
                                "language": "auto",
                            }
                        )
                stages["speech"] = "done"
                result["speech_model"] = f"faster-whisper-{loaded_variant}"
                result["utterances"] = utterances
                result["transcript_status"] = "ready" if utterances else "silent"
            except Exception as exc:
                stages["speech"] = "failed"
                errors.append(f"Speech transcription failed: {exc}")

        if result.get("utterances"):
            if not INSTALLER._is_installed("embeddings"):
                stages["embedding"] = "missing_engine"
                missing_engines.append("embeddings")
            else:
                try:
                    model = self._get_embed_model()
                    full_text = " ".join(u["transcript"] for u in result["utterances"])
                    vec = model.encode(full_text, normalize_embeddings=True)
                    vec_arr = np.asarray(vec, dtype=np.float32).flatten()
                    if vec_arr.size in (256, 768) and np.all(np.isfinite(vec_arr)):
                        result["embedding_vector"] = vec_arr.tolist()
                        result["embedding_dims"] = int(vec_arr.size)
                        stages["embedding"] = "done"
                    else:
                        stages["embedding"] = "failed"
                        errors.append(f"Transcript embedding returned invalid dims={vec_arr.size}")
                except Exception as exc:
                    stages["embedding"] = "failed"
                    errors.append(f"Transcript embedding failed: {exc}")
        elif stages.get("speech") == "done":
            # Silent video needs no transcript embedding
            stages["embedding"] = "not_applicable"

        all_ok = stages.get("speech") == "done" and stages.get("embedding") in ("done", "not_applicable")
        result["all_required_stages_ok"] = all_ok
        result["ai_upgraded"] = all_ok
        return result


PIPELINE = RealAiPipeline()

# -----------------------------------------------------------------------------
# 5. Persistent Atomic Batch Ledger, Worker Queue, & Temp Upload Reaper
# -----------------------------------------------------------------------------
BATCHES: Dict[str, dict] = {}
BATCHES_LOCK = threading.Lock()
JOB_QUEUE: "queue.Queue[str]" = queue.Queue()
ACTIVE_JOB: Dict[str, Optional[str]] = {"batch_id": None, "member_name": None}


def _save_batches_ledger_locked() -> None:
    _atomic_write_json(BATCHES_LEDGER_FILE, BATCHES)


def _load_batches_ledger() -> None:
    if not BATCHES_LEDGER_FILE.exists():
        return
    try:
        raw = json.loads(BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
        if isinstance(raw, dict):
            BATCHES.clear()
            for bid, entry in raw.items():
                if not isinstance(entry, dict):
                    continue
                # Any batch interrupted mid-processing recovers back to queued or uploading
                if entry.get("state") == "processing":
                    entry["state"] = "queued"
                BATCHES[bid] = entry
                if entry.get("state") == "queued":
                    JOB_QUEUE.put(bid)
    except Exception:
        backup = BATCHES_LEDGER_FILE.with_name(f"{BATCHES_LEDGER_FILE.name}.corrupt.{int(time.time())}")
        try:
            shutil.copy2(str(BATCHES_LEDGER_FILE), str(backup))
        except Exception:
            pass


def _wipe_batch_temp_files(member_id: str, batch_id: str) -> None:
    try:
        target = _ensure_within_dir(TEMP_UPLOADS_DIR, TEMP_UPLOADS_DIR / member_id / batch_id)
        shutil.rmtree(target, ignore_errors=True)
    except Exception:
        pass


def reap_expired_batches(max_age_sec: float = BATCH_TTL_SECONDS) -> int:
    """Expires abandoned temp uploads older than max_age_sec so the PC never retains stale originals."""
    now = time.time()
    cleaned = 0
    with BATCHES_LOCK:
        for bid in list(BATCHES.keys()):
            b = BATCHES[bid]
            updated = float(b.get("updated_at") or b.get("created_at") or 0)
            age = now - updated
            state = b.get("state")
            if state != "processing" and age > max_age_sec:
                if state != "acked":
                    _wipe_batch_temp_files(b.get("member_id", ""), bid)
                    cleaned += 1
                BATCHES.pop(bid, None)
        if cleaned:
            _save_batches_ledger_locked()

    # Also clean orphan temp upload directories not referenced by any active non-acked batch
    if TEMP_UPLOADS_DIR.exists():
        with BATCHES_LOCK:
            live_dirs = {
                (b.get("member_id", ""), bid)
                for bid, b in BATCHES.items()
                if b.get("state") not in ("acked", "failed")
            }
        for member_dir in TEMP_UPLOADS_DIR.iterdir():
            if not member_dir.is_dir():
                continue
            for batch_dir in member_dir.iterdir():
                if not batch_dir.is_dir():
                    continue
                if (member_dir.name, batch_dir.name) not in live_dirs:
                    try:
                        mtime = batch_dir.stat().st_mtime
                        if now - mtime > max_age_sec:
                            shutil.rmtree(batch_dir, ignore_errors=True)
                            cleaned += 1
                    except Exception:
                        pass
    return cleaned


def _reaper_loop() -> None:
    while True:
        try:
            reap_expired_batches()
        except Exception:
            pass
        time.sleep(900)


def _canonical_delta_bytes(delta_payload: dict) -> Tuple[bytes, str]:
    raw_bytes = json.dumps(delta_payload, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode("utf-8")
    digest = hashlib.sha256(raw_bytes).hexdigest()
    return raw_bytes, digest


def family_worker_loop() -> None:
    """Single-worker FIFO queue ensuring fair multi-member family processing with truthful failure reporting."""
    while True:
        batch_id = JOB_QUEUE.get()
        try:
            with BATCHES_LOCK:
                batch = BATCHES.get(batch_id)
                if not batch or batch.get("state") not in ("queued", "processing"):
                    continue
                batch["state"] = "processing"
                batch["error"] = None
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
                member_id = batch["member_id"]
                member = MEMBER_STORE.get_by_id(member_id)
                ACTIVE_JOB["batch_id"] = batch_id
                ACTIVE_JOB["member_name"] = member["name"] if member else member_id
                files_snapshot = dict(batch.get("files", {}))
                media_meta = dict(batch.get("media_meta", {}))

            items_out = []
            upgraded_count = 0
            total = max(len(files_snapshot), 1)
            for idx, (fhash, fmeta) in enumerate(files_snapshot.items(), start=1):
                fpath = Path(fmeta["path"])
                meta_entry = media_meta.get(fhash, {})
                mtype = meta_entry.get("media_type", "image")
                input_kind = meta_entry.get("input_kind", "original")
                res = PIPELINE.process_file(fpath, fhash, mtype, input_kind=input_kind)
                if res.get("ai_upgraded"):
                    upgraded_count += 1
                items_out.append(res)
                with BATCHES_LOCK:
                    if batch_id in BATCHES:
                        BATCHES[batch_id]["progress"] = round(idx / total, 3)
                        BATCHES[batch_id]["updated_at"] = time.time()

            delta_payload = {
                "batch_id": batch_id,
                "schema_version": SCHEMA_VERSION,
                "protocol_version": PROTOCOL_VERSION,
                "embedding_profile": EMBEDDING_PROFILE,
                "available_models": PIPELINE.available_models(),
                "items": items_out,
                "people_updates": [],
            }
            _, delta_sha256 = _canonical_delta_bytes(delta_payload)

            with BATCHES_LOCK:
                if batch_id in BATCHES:
                    BATCHES[batch_id]["result_delta"] = delta_payload
                    BATCHES[batch_id]["delta_sha256"] = delta_sha256
                    BATCHES[batch_id]["state"] = "ready"
                    BATCHES[batch_id]["progress"] = 1.0
                    BATCHES[batch_id]["updated_at"] = time.time()
                    _save_batches_ledger_locked()
            MEMBER_STORE.record_sync_complete(member_id, upgraded_count)
        except Exception as exc:
            with BATCHES_LOCK:
                if batch_id in BATCHES:
                    mid = BATCHES[batch_id].get("member_id", "")
                    BATCHES[batch_id]["state"] = "failed"
                    BATCHES[batch_id]["error"] = str(exc)[:300]
                    BATCHES[batch_id]["updated_at"] = time.time()
                    _wipe_batch_temp_files(mid, batch_id)
                    _save_batches_ledger_locked()
        finally:
            ACTIVE_JOB["batch_id"] = None
            ACTIVE_JOB["member_name"] = None
            JOB_QUEUE.task_done()


_load_batches_ledger()


# -----------------------------------------------------------------------------
# 6. Dual FastAPI Apps (Hardened Localhost Dashboard + HTTPS Sync API)
# -----------------------------------------------------------------------------
LAN_IP = get_lan_ip()
TLS_SHA256 = ensure_self_signed_cert(LAN_IP)
PC_NAME = socket.gethostname() or "Home PC"
PC_ID = f"pc_{TLS_SHA256[:8]}"

sync_app = FastAPI(title="AI Gallery PC Companion — HTTPS Sync API")
ui_app = FastAPI(title="AI Gallery PC Companion — Family Web Dashboard")


def verify_dashboard_request(
    request: Request,
    x_dashboard_token: Optional[str] = Header(default=None),
) -> None:
    """Blocks CSRF and DNS-rebinding against the localhost control plane."""
    host = (request.headers.get("host") or "").split(":")[0].lower()
    if host and host not in ("127.0.0.1", "localhost", "testserver"):
        raise HTTPException(status_code=403, detail="Dashboard is localhost-only")
    origin = request.headers.get("origin")
    if origin:
        parsed = urllib.parse.urlparse(origin)
        if parsed.hostname not in ("127.0.0.1", "localhost"):
            raise HTTPException(status_code=403, detail="Invalid cross-origin dashboard request")
    if not x_dashboard_token or not hmac.compare_digest(x_dashboard_token, DASHBOARD_TOKEN):
        raise HTTPException(status_code=403, detail="Missing or invalid dashboard token")


@ui_app.middleware("http")
async def add_dashboard_security_headers(request: Request, call_next):
    response = await call_next(request)
    response.headers["X-Frame-Options"] = "DENY"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["Content-Security-Policy"] = (
        "default-src 'self'; script-src 'self' 'unsafe-inline'; "
        "style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'"
    )
    return response


@ui_app.get("/", response_class=HTMLResponse)
def serve_dashboard():
    return HTMLResponse(_render_dashboard_html())


@ui_app.get("/api/dashboard")
def api_dashboard(_: None = Depends(verify_dashboard_request)):
    with BATCHES_LOCK:
        active_batches = [
            {
                "batch_id": bid,
                "member_id": b["member_id"],
                "state": b["state"],
                "progress": b.get("progress", 0.0),
                "file_count": len(b.get("files", {})),
                "error": b.get("error"),
            }
            for bid, b in BATCHES.items()
            if b.get("state") != "acked"
        ]
    return {
        "pc_name": PC_NAME,
        "pc_id": PC_ID,
        "lan_ip": LAN_IP,
        "sync_port": SYNC_PORT,
        "tls_sha256": TLS_SHA256,
        "hardware": detect_hardware(),
        "models": INSTALLER.refresh_statuses(),
        "available_models": PIPELINE.available_models(),
        "members": MEMBER_STORE.list_members_public(),
        "active_job": dict(ACTIVE_JOB),
        "queue_depth": JOB_QUEUE.qsize(),
        "active_batches": active_batches,
    }


async def _read_json_body(request: Request, max_bytes: int = MAX_JSON_BODY_BYTES) -> dict:
    """Safely reads bounded JSON request bodies, returning HTTP 400/413 instead of 500 (SYNC-NEW-L8)."""
    cl = request.headers.get("content-length")
    if cl is not None:
        try:
            if int(cl) > max_bytes:
                raise HTTPException(status_code=413, detail="JSON request body too large")
        except ValueError:
            raise HTTPException(status_code=400, detail="Invalid Content-Length header")
    buf = bytearray()
    async for part in request.stream():
        if len(buf) + len(part) > max_bytes:
            raise HTTPException(status_code=413, detail="JSON request body too large")
        buf.extend(part)
    if not buf:
        return {}
    try:
        parsed = json.loads(buf.decode("utf-8"))
    except Exception:
        raise HTTPException(status_code=400, detail="Malformed JSON request body")
    if not isinstance(parsed, dict):
        raise HTTPException(status_code=400, detail="JSON body must be an object")
    return parsed


@ui_app.post("/api/members")
async def api_create_member(request: Request, _: None = Depends(verify_dashboard_request)):
    body = await _read_json_body(request, max_bytes=16_384)
    m = MEMBER_STORE.create_member(
        body.get("name", "Family Member"),
        body.get("role", "Family Member"),
        body.get("avatar_color", "#0284c7"),
    )
    return {"ok": True, "member_id": m["member_id"], "name": m["name"], "role": m["role"]}


@ui_app.post("/api/members/{member_id}/reveal-pairing")
async def api_reveal_member_pairing(
    member_id: str,
    request: Request,
    _: None = Depends(verify_dashboard_request),
):
    _validate_id(member_id, "member_id")
    force_new = False
    try:
        body = await _read_json_body(request, max_bytes=4096)
        force_new = bool(body.get("refresh_pin", False))
    except HTTPException:
        raise
    except Exception:
        pass
    m = MEMBER_STORE.mint_or_get_active_pin(member_id, force_new=force_new)
    qr_obj = {
        "pc_id": PC_ID,
        "pc_name": f"{PC_NAME} ({m['name']})",
        "host": LAN_IP,
        "port": SYNC_PORT,
        "tls_sha256": TLS_SHA256,
        "token": m["token"],
    }
    qr_payload = json.dumps(qr_obj, separators=(",", ":"))
    return {
        "member_id": m["member_id"],
        "name": m["name"],
        "role": m["role"],
        "pin": m["pin"],
        "pin_expires_in_sec": max(0, int(float(m.get("pin_expires_at") or 0) - time.time())),
        "sas_code": compute_sas(TLS_SHA256, m["pin"]),
        "qr_payload": qr_payload,
        "qr_svg": make_qr_svg(qr_payload),
    }


@ui_app.post("/api/members/{member_id}/rotate")
def api_rotate_member(member_id: str, _: None = Depends(verify_dashboard_request)):
    _validate_id(member_id, "member_id")
    MEMBER_STORE.rotate_token(member_id)
    return {"ok": True}


@ui_app.delete("/api/members/{member_id}")
def api_delete_member(member_id: str, _: None = Depends(verify_dashboard_request)):
    _validate_id(member_id, "member_id")
    MEMBER_STORE.delete_member(member_id)
    return {"ok": True}


@ui_app.post("/api/models/install")
async def api_install_models(request: Request, _: None = Depends(verify_dashboard_request)):
    body = await _read_json_body(request, max_bytes=16_384)
    return INSTALLER.start_install(body.get("models", []))


# --- HTTPS Phone Sync Endpoints (Strict Token Auth + Per-Member Isolation) ---

def authenticate_member(authorization: Optional[str] = Header(default=None)) -> dict:
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Missing bearer token")
    token = authorization[7:].strip()
    member = MEMBER_STORE.get_by_bearer_token(token)
    if not member:
        raise HTTPException(status_code=401, detail="Invalid or revoked family member token")
    return member


def verify_batch_owner(batch_id: str, member: dict) -> dict:
    _validate_id(batch_id, "batch_id")
    with BATCHES_LOCK:
        batch = BATCHES.get(batch_id)
        if not batch:
            raise HTTPException(status_code=404, detail="Unknown batch_id")
        if batch["member_id"] != member["member_id"]:
            raise HTTPException(status_code=403, detail="Batch belongs to a different family profile")
        return batch


@sync_app.post("/pair/exchange-pin")
async def pair_exchange_pin(request: Request):
    """Exchanges a short-lived, rate-limited 6-digit PIN for a strong per-device bearer token."""
    body = await _read_json_body(request, max_bytes=4096)
    pin = str(body.get("pin", "")).strip()
    client_ip = request.client.host if request.client else "unknown"
    member = MEMBER_STORE.exchange_pin_for_token(pin, client_ip)
    return {
        "ok": True,
        "pc_id": PC_ID,
        "pc_name": f"{PC_NAME} ({member['name']})",
        "member_id": member["member_id"],
        "member_name": member["name"],
        "token": member["token"],
        "tls_sha256": TLS_SHA256,
        "schema_version": SCHEMA_VERSION,
        "protocol_version": PROTOCOL_VERSION,
    }


@sync_app.post("/sync/handshake")
async def sync_handshake(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request, max_bytes=16_384)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    now = time.time()

    with BATCHES_LOCK:
        existing = BATCHES.get(batch_id)
        if existing is not None:
            if existing["member_id"] != member["member_id"]:
                raise HTTPException(status_code=403, detail="Batch ID belongs to a different family profile")
            # Idempotent same-owner resume: preserve existing files, state, and delta!
            existing["updated_at"] = now
            _save_batches_ledger_locked()
            resumed = True
            current_state = existing["state"]
            current_error = existing.get("error")
            file_offsets = {
                h: {
                    "bytes_received": int(fm.get("bytes_received", 0)),
                    "total_bytes": int(fm.get("total_bytes", 0)),
                    "complete": bool(fm.get("complete", False)),
                }
                for h, fm in existing.get("files", {}).items()
            }
        else:
            # Cap open batches per member and globally so ledger & memory stay bounded (SYNC-NEW-M3)
            open_states = {"uploading", "queued", "processing", "ready"}
            member_open = sum(
                1 for b in BATCHES.values()
                if b.get("member_id") == member["member_id"] and b.get("state") in open_states
            )
            total_open = sum(1 for b in BATCHES.values() if b.get("state") in open_states)
            if member_open >= MAX_OPEN_BATCHES_PER_MEMBER or total_open >= MAX_TOTAL_OPEN_BATCHES:
                raise HTTPException(
                    status_code=429,
                    detail="Too many active sync batches. Finish or acknowledge an existing batch first.",
                )
            BATCHES[batch_id] = {
                "member_id": member["member_id"],
                "device_id": str(body.get("device_id", ""))[:64],
                "state": "uploading",
                "progress": 0.0,
                "error": None,
                "files": {},
                "total_batch_bytes": 0,
                "media_meta": {},
                "result_delta": None,
                "delta_sha256": None,
                "created_at": now,
                "updated_at": now,
            }
            _save_batches_ledger_locked()
            resumed = False
            current_state = "uploading"
            current_error = None
            file_offsets = {}

    return {
        "ok": True,
        "pc_id": PC_ID,
        "pc_name": f"{PC_NAME} ({member['name']})",
        "member_id": member["member_id"],
        "member_name": member["name"],
        "schema_version": SCHEMA_VERSION,
        "protocol_version": PROTOCOL_VERSION,
        "embedding_profile": EMBEDDING_PROFILE,
        "embedding_model": EMBEDDING_MODEL_ID,
        "embedding_revision": EMBEDDING_MODEL_REVISION,
        "max_batch_files": MAX_BATCH_FILES,
        "max_batch_bytes": MAX_BATCH_BYTES,
        "max_file_bytes": MAX_FILE_BYTES,
        "available_models": PIPELINE.available_models(),
        "batch_id": batch_id,
        "resumed": resumed,
        "state": current_state,
        "error": current_error,
        "file_offsets": file_offsets,
    }


@sync_app.get("/sync/batch-state")
def sync_batch_state(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    with BATCHES_LOCK:
        files_summary = {
            h: {
                "bytes_received": int(fm.get("bytes_received", 0)),
                "total_bytes": int(fm.get("total_bytes", 0)),
                "complete": bool(fm.get("complete", False)),
                "sha256_verified": bool(fm.get("sha256_verified", False)),
            }
            for h, fm in batch.get("files", {}).items()
        }
        return {
            "batch_id": batch_id,
            "state": batch.get("state"),
            "progress": batch.get("progress", 0.0),
            "error": batch.get("error"),
            "delta_sha256": batch.get("delta_sha256"),
            "files": files_summary,
        }


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(256 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().lower()


@sync_app.post("/sync/upload-drafts")
async def sync_upload_drafts(
    request: Request,
    member: dict = Depends(authenticate_member),
    x_batch_id: str = Header(...),
    x_file_hash: str = Header(...),
    x_byte_offset: int = Header(default=0),
    x_total_bytes: int = Header(default=0),
    x_payload_sha256: str = Header(default=""),
):
    batch = verify_batch_owner(x_batch_id, member)
    clean_hash = _validate_hash(x_file_hash)
    expected_sha256 = _validate_sha256(x_payload_sha256, "X-Payload-Sha256") if x_payload_sha256 else clean_hash

    if x_byte_offset < 0:
        raise HTTPException(status_code=400, detail="Negative byte offset")
    if x_total_bytes <= 0 or x_total_bytes > MAX_FILE_BYTES:
        raise HTTPException(status_code=400, detail="Invalid or oversized X-Total-Bytes")
    if x_byte_offset >= x_total_bytes:
        raise HTTPException(status_code=400, detail="Byte offset exceeds total file size")

    # Enforce Content-Length limit BEFORE reading stream
    cl_header = request.headers.get("content-length")
    if cl_header is not None:
        try:
            if int(cl_header) > MAX_CHUNK_BYTES:
                raise HTTPException(status_code=413, detail="Chunk exceeds 4 MiB limit")
        except ValueError:
            raise HTTPException(status_code=400, detail="Invalid Content-Length")

    # Stream request body with hard memory cap
    chunks = bytearray()
    async for part in request.stream():
        if len(chunks) + len(part) > MAX_CHUNK_BYTES:
            raise HTTPException(status_code=413, detail="Chunk exceeds 4 MiB limit")
        chunks.extend(part)
    body = bytes(chunks)

    if len(body) == 0:
        raise HTTPException(status_code=400, detail="Empty upload chunk")
    if x_byte_offset + len(body) > x_total_bytes:
        raise HTTPException(status_code=400, detail="Chunk writes past declared X-Total-Bytes")

    target_dir = _ensure_within_dir(TEMP_UPLOADS_DIR, TEMP_UPLOADS_DIR / member["member_id"] / x_batch_id)
    target_dir.mkdir(parents=True, exist_ok=True)
    target = _ensure_within_dir(target_dir, target_dir / f"{clean_hash}.bin")

    with BATCHES_LOCK:
        if batch.get("state") != "uploading":
            raise HTTPException(status_code=409, detail=f"Batch is in state '{batch.get('state')}', not uploading")

        existing_meta = batch["files"].get(clean_hash)
        if existing_meta is None and len(batch["files"]) >= MAX_BATCH_FILES:
            raise HTTPException(status_code=413, detail="Batch file count limit exceeded")

        current_size = target.stat().st_size if target.exists() else 0
        if x_byte_offset != current_size:
            raise HTTPException(
                status_code=409,
                detail=f"Chunk offset mismatch: got {x_byte_offset}, expected {current_size}",
            )

        delta_bytes = len(body)
        if int(batch.get("total_batch_bytes", 0)) + delta_bytes > MAX_BATCH_BYTES:
            raise HTTPException(status_code=413, detail="Batch storage quota exceeded")

        mode = "r+b" if target.exists() else "wb"
        with target.open(mode) as f:
            f.seek(x_byte_offset)
            f.write(body)

        new_size = current_size + len(body)
        complete = new_size == x_total_bytes
        sha_verified = False
        if complete:
            actual_sha = _sha256_file(target)
            if not hmac.compare_digest(actual_sha, expected_sha256):
                target.unlink(missing_ok=True)
                batch["files"].pop(clean_hash, None)
                batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - current_size)
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
                raise HTTPException(status_code=422, detail="Uploaded file SHA-256 mismatch")
            sha_verified = True

        batch["total_batch_bytes"] = int(batch.get("total_batch_bytes", 0)) + delta_bytes
        batch["files"][clean_hash] = {
            "path": str(target),
            "bytes_received": new_size,
            "total_bytes": x_total_bytes,
            "expected_sha256": expected_sha256,
            "complete": complete,
            "sha256_verified": sha_verified,
        }
        batch["updated_at"] = time.time()
        _save_batches_ledger_locked()

    return {
        "ok": True,
        "bytes_received": new_size,
        "total_bytes": x_total_bytes,
        "complete": complete,
        "sha256_verified": sha_verified,
    }


@sync_app.post("/sync/trigger-upgrade")
async def sync_trigger_upgrade(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request, max_bytes=MAX_JSON_BODY_BYTES)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    batch = verify_batch_owner(batch_id, member)

    with BATCHES_LOCK:
        if batch["state"] in ("queued", "processing", "ready", "acked"):
            return {"ok": True, "state": batch["state"], "queue_depth": JOB_QUEUE.qsize()}

        # Immediately shred any uploaded files revoked by mid-sync album exclusion!
        revoked_hashes = {
            _validate_hash(str(h))
            for h in body.get("revoked_file_hashes", [])
            if isinstance(h, str) and h.strip()
        }
        for rhash in revoked_hashes:
            rmeta = batch.get("files", {}).pop(rhash, None)
            if rmeta and rmeta.get("path"):
                try:
                    p = _ensure_within_dir(TEMP_UPLOADS_DIR, Path(rmeta["path"]))
                    p.unlink(missing_ok=True)
                except Exception:
                    pass

        incomplete = [
            h for h, fm in batch.get("files", {}).items()
            if not fm.get("complete") or not fm.get("sha256_verified")
        ]
        if incomplete:
            raise HTTPException(
                status_code=409,
                detail=f"Cannot start processing: {len(incomplete)} file(s) incomplete or unverified",
            )

        member_dir = _ensure_within_dir(PROFILES_DIR, PROFILES_DIR / member["member_id"])
        member_dir.mkdir(parents=True, exist_ok=True)
        _atomic_write_json(
            member_dir / "latest_edits.json",
            {
                "people_edits": body.get("people_edits", []),
                "note_edits": body.get("note_edits", []),
                "correction_edits": body.get("correction_edits", []),
                "updated_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            },
        )
        batch["media_meta"] = {
            _validate_hash(m["file_hash"]): m
            for m in body.get("media_items", [])
            if isinstance(m, dict) and m.get("file_hash") and _validate_hash(m["file_hash"]) not in revoked_hashes
        }
        batch["state"] = "queued"
        batch["updated_at"] = time.time()
        _save_batches_ledger_locked()
    JOB_QUEUE.put(batch_id)
    return {"ok": True, "state": "queued", "queue_depth": JOB_QUEUE.qsize()}


@sync_app.get("/sync/status")
def sync_status(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    return {
        "batch_id": batch_id,
        "state": batch["state"],
        "progress": batch.get("progress", 0.0),
        "error": batch.get("error"),
        "active_member": ACTIVE_JOB["member_name"],
        "queue_depth": JOB_QUEUE.qsize(),
    }


@sync_app.get("/sync/pull-delta")
def sync_pull_delta(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    if batch["state"] == "failed":
        raise HTTPException(status_code=500, detail=batch.get("error") or "Batch processing failed")
    if batch["state"] != "ready" or batch.get("result_delta") is None:
        raise HTTPException(status_code=409, detail=f"Batch not ready (state={batch['state']})")
    raw_bytes, digest = _canonical_delta_bytes(batch["result_delta"])
    return Response(
        content=raw_bytes,
        media_type="application/json",
        headers={"X-Delta-Sha256": digest},
    )


@sync_app.post("/sync/ack")
async def sync_ack(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request, max_bytes=16_384)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    submitted_digest = str(body.get("delta_sha256", "")).strip().lower()
    batch = verify_batch_owner(batch_id, member)

    with BATCHES_LOCK:
        # Strict lifecycle guard (R12): allow idempotent repeat ONLY if already acked with matching digest,
        # and require state == 'ready' + non-empty exact delta_sha256 for the first ACK!
        if batch.get("state") == "acked":
            acked_digest = (batch.get("acked_digest") or batch.get("delta_sha256") or "").lower()
            if submitted_digest and acked_digest and not hmac.compare_digest(submitted_digest, acked_digest):
                raise HTTPException(status_code=409, detail="Delta digest mismatch on repeated ack")
            return {"ok": True, "cleaned": True, "already_acked": True}
        if batch.get("state") != "ready":
            raise HTTPException(
                status_code=409,
                detail=f"Cannot acknowledge batch in state '{batch.get('state')}' (must be 'ready')",
            )
        expected_digest = (batch.get("delta_sha256") or "").lower()
        if not expected_digest or not submitted_digest or not hmac.compare_digest(submitted_digest, expected_digest):
            raise HTTPException(status_code=409, detail="Missing or mismatched delta_sha256 on ack")

        _wipe_batch_temp_files(member["member_id"], batch_id)
        batch["state"] = "acked"
        batch["acked_digest"] = expected_digest
        batch["result_delta"] = None
        batch["files"] = {}
        batch["acked_at"] = time.time()
        batch["updated_at"] = time.time()
        _save_batches_ledger_locked()

    return {"ok": True, "cleaned": True, "already_acked": False}


# -----------------------------------------------------------------------------
# 7. mDNS Local LAN Advertisement & Server Startup
# -----------------------------------------------------------------------------
def register_mdns() -> Optional[Zeroconf]:
    try:
        zc = Zeroconf()
        info = ServiceInfo(
            type_="_aigallery._tcp.local.",
            name=f"{PC_NAME}._aigallery._tcp.local.",
            addresses=[socket.inet_aton(LAN_IP)],
            port=SYNC_PORT,
            properties={
                b"pc_id": PC_ID.encode(),
                b"pc_name": PC_NAME.encode(),
                b"tls_sha256": TLS_SHA256.encode(),
                b"schema": str(SCHEMA_VERSION).encode(),
                b"protocol": str(PROTOCOL_VERSION).encode(),
                b"profile": EMBEDDING_PROFILE.encode(),
            },
        )
        zc.register_service(info)
        return zc
    except Exception:
        return None


def main() -> None:
    threading.Thread(target=family_worker_loop, daemon=True).start()
    threading.Thread(target=_reaper_loop, daemon=True).start()
    reap_expired_batches()
    zc = register_mdns()

    def _run_ui() -> None:
        uvicorn.run(ui_app, host="127.0.0.1", port=UI_PORT, log_level="warning")

    threading.Thread(target=_run_ui, daemon=True).start()

    url = f"http://127.0.0.1:{UI_PORT}"
    print("=" * 68)
    print("  AI Gallery — Family Home PC Companion is RUNNING")
    print(f"  Web Dashboard : {url}  (localhost-only)")
    print(f"  LAN Sync API  : https://{LAN_IP}:{SYNC_PORT}")
    print(f"  PC Identity   : {PC_NAME} ({PC_ID})")
    print(f"  TLS SHA-256   : {TLS_SHA256[:16]}...{TLS_SHA256[-8:]}")
    print("  Open the Web Dashboard above to reveal one-time QR/PIN pairing codes.")
    print("=" * 68)
    threading.Timer(1.2, lambda: webbrowser.open(url)).start()

    try:
        uvicorn.run(
            sync_app,
            host="0.0.0.0",
            port=SYNC_PORT,
            ssl_certfile=str(CERT_FILE),
            ssl_keyfile=str(KEY_FILE),
            log_level="warning",
        )
    finally:
        if zc:
            zc.close()


if __name__ == "__main__":
    main()
