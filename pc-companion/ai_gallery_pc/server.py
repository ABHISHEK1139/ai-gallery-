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

from ai_gallery_pc.store import PcStore
from ai_gallery_pc.engine import PcEngine, StageRunner, query_free_vram_mib
from ai_gallery_pc.upload_buffer import snapshot as buffer_snapshot, batch_reservation, file_reservation
from ai_gallery_pc.scheduling import media_policy
from ai_gallery_pc.telemetry import configure_telemetry, emit_event, get_recent_events, telemetry_paths

# Embed fallback HTML (base64) populated when exported as a single standalone script from Android.
EMBEDDED_DASHBOARD_HTML_B64 = ""

# -----------------------------------------------------------------------------
# 0. Self-Managed Virtual Environment Bootstrap (for script execution)
# -----------------------------------------------------------------------------
IS_FROZEN = getattr(sys, "frozen", False)
WORK_DIR = Path(os.environ.get("AI_GALLERY_DATA_DIR", str(Path.home() / ".ai_gallery_pc_standalone")))
VENV_DIR = WORK_DIR / "venv"
MODELS_DIR = Path(os.environ.get("AI_GALLERY_MODELS_DIR", str(WORK_DIR / "models")))
PROFILES_DIR = WORK_DIR / "profiles"
TEMP_UPLOADS_DIR = WORK_DIR / "temp_uploads"
MEMBERS_FILE = WORK_DIR / "family_members.json"
BATCHES_LEDGER_FILE = WORK_DIR / "batches_ledger.json"

CORE_PACKAGES = [
    "fastapi==0.115.6",
    "uvicorn[standard]==0.34.0",
    "cryptography==44.0.0",
    "pillow==11.0.0",
    "numpy==1.26.4",
    "zeroconf==0.136.2",
    "qrcode==8.0",
]
MAX_OPEN_BATCHES_PER_MEMBER = 16
MAX_TOTAL_OPEN_BATCHES = 50
MAX_JSON_BODY_BYTES = 4 * 1024 * 1024
READY_BATCH_TTL_SECONDS = 72 * 3600
AUTH_MAX_FAILURES = 20
AUTH_WINDOW_SECONDS = 5 * 60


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
from fastapi.responses import HTMLResponse, Response
from PIL import Image, ImageOps
from zeroconf import ServiceInfo, Zeroconf

# -----------------------------------------------------------------------------
# 1. Configuration & Constants
# -----------------------------------------------------------------------------
SYNC_PORT = int(os.environ.get("AI_GALLERY_PORT", "8765"))
UI_PORT = int(os.environ.get("AI_GALLERY_UI_PORT", "8766"))
SCHEMA_VERSION = 2
PROTOCOL_VERSION = 3
EMBEDDING_PROFILE = "embeddinggemma-2-740m-v1"
EMBEDDING_MODEL_ID = "google/embeddinggemma-2"
EMBEDDING_MODEL_REVISION = "embeddinggemma-2-multimodal-v1"
EMBEDDING_MODEL_HUB_REVISION = "f9972ac22e696a105c482202646979e33e4b5a1e"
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
UPLOAD_BUFFER_GIB = int(os.environ.get("AI_GALLERY_UPLOAD_BUFFER_GIB", "2"))
if UPLOAD_BUFFER_GIB not in (1, 2):
    raise ValueError("AI_GALLERY_UPLOAD_BUFFER_GIB must be 1 or 2")
UPLOAD_BUFFER_BYTES = UPLOAD_BUFFER_GIB * 1024 ** 3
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
_MAX_RATE_LIMIT_IPS = 2048


def _prune_rate_limit_map(
    store: Dict[str, List[float]],
    now: float,
    window_seconds: float,
    max_entries: int = _MAX_RATE_LIMIT_IPS,
) -> None:
    """Evicts expired IP buckets and enforces an upper bound to prevent unbounded memory growth."""
    expired_keys = [
        ip for ip, timestamps in store.items()
        if not any(now - t < window_seconds for t in timestamps)
    ]
    for ip in expired_keys:
        store.pop(ip, None)
    if len(store) > max_entries:
        overflow = len(store) - max_entries
        oldest_ips = sorted(
            store.keys(),
            key=lambda ip: max(store[ip]) if store[ip] else 0.0,
        )[:overflow]
        for ip in oldest_ips:
            store.pop(ip, None)


def _atomic_write_json(path: Path, payload: object, mode: Optional[int] = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f"{path.name}.{secrets.token_hex(6)}.tmp")
    data = json.dumps(payload, indent=2, ensure_ascii=False)
    try:
        tmp_path.write_text(data, encoding="utf-8")
        if mode is not None and os.name != "nt":
            try:
                os.chmod(str(tmp_path), mode)
            except OSError:
                pass
        for attempt in range(5):
            try:
                os.replace(str(tmp_path), str(path))
                return
            except PermissionError:
                if attempt == 4:
                    raise
                time.sleep(0.05 * (attempt + 1))
    except Exception:
        try:
            tmp_path.unlink(missing_ok=True)
        except Exception:
            pass
        raise


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(256 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().lower()


def _ensure_within_dir(base: Path, target: Path) -> Path:
    base_resolved = base.resolve()
    target_resolved = target.resolve()
    try:
        target_resolved.relative_to(base_resolved)
    except ValueError:
        raise HTTPException(status_code=400, detail="Invalid path")
    return target_resolved


def _validate_id(val: str, field: str) -> str:
    if not isinstance(val, str) or not val or not SAFE_ID_RE.match(val):
        raise HTTPException(status_code=400, detail=f"Invalid {field}")
    return val


def _validate_hash(val: str) -> str:
    if not isinstance(val, str) or not val or not SAFE_HASH_RE.match(val):
        raise HTTPException(status_code=400, detail="Invalid file_hash")
    return val.lower()


def _validate_sha256(val: str, field: str) -> str:
    if not isinstance(val, str) or not val or not SAFE_SHA256_RE.match(val):
        raise HTTPException(status_code=400, detail=f"Invalid {field}")
    return val.lower()


def _optional_json_list(body: dict, key: str, detail: str) -> list:
    val = body.get(key)
    if val is None:
        return []
    if not isinstance(val, list):
        raise HTTPException(status_code=400, detail=detail)
    return val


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
            cert_loaded = x509.load_pem_x509_certificate(CERT_FILE.read_bytes())
            serialization.load_pem_private_key(KEY_FILE.read_bytes(), password=None)
            now_check = datetime.datetime.now(datetime.timezone.utc)
            not_after = getattr(cert_loaded, "not_valid_after_utc", None)
            if not_after is None:
                not_after = cert_loaded.not_valid_after.replace(tzinfo=datetime.timezone.utc)
            if not_after <= now_check:
                ts = int(time.time())
                for p in (CERT_FILE, KEY_FILE):
                    try:
                        shutil.copy2(str(p), str(p.with_name(f"{p.name}.expired.{ts}")))
                    except Exception:
                        pass
                return False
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
            .not_valid_after(now_utc + datetime.timedelta(days=3650))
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
        Path(getattr(sys, "_MEIPASS", "")) / "ui/dashboard.html" if IS_FROZEN else Path("__none__"),
        Path(__file__).resolve().parent.parent / "ui/dashboard.html",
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


def _render_dashboard_html(csp_nonce: Optional[str] = None) -> str:
    template = _load_dashboard_html_template()
    meta_tag = f'<meta name="dashboard-token" content="{DASHBOARD_TOKEN}" />'
    if "__DASHBOARD_TOKEN__" in template:
        html = template.replace("__DASHBOARD_TOKEN__", DASHBOARD_TOKEN)
    elif "</head>" in template:
        html = template.replace("</head>", f"  {meta_tag}\n</head>", 1)
    else:
        html = meta_tag + template
    if csp_nonce:
        html = re.sub(
            r"<script(?![^>]*\bnonce=)",
            f'<script nonce="{csp_nonce}"',
            html,
            flags=re.IGNORECASE,
        )
    return html


# -----------------------------------------------------------------------------
# 2. Hardware Detection & Truthful One-Click Self-Managed AI Model Installer
# -----------------------------------------------------------------------------
_HW_CACHE: Dict[str, object] = {"ts": 0.0, "info": None}
_HW_CACHE_LOCK = threading.Lock()


def _discover_system_python_310() -> Optional[str]:
    """Finds a real system Python >= 3.10 interpreter, skipping Windows Store WindowsApps stubs."""
    candidates: List[List[str]] = []
    for name in ("python3", "python"):
        found = shutil.which(name)
        if found:
            candidates.append([found])
    if os.name == "nt":
        py_launcher = shutil.which("py")
        if py_launcher:
            candidates.append([py_launcher, "-3"])
    for cmd in candidates:
        if "windowsapps" in str(cmd[0]).lower():
            continue
        try:
            probe = subprocess.run(
                [*cmd, "-c", "import sys; assert sys.version_info >= (3, 10); print(sys.executable)"],
                capture_output=True,
                text=True,
                timeout=8,
                check=False,
            )
            if probe.returncode == 0:
                resolved = (probe.stdout or "").strip().splitlines()
                if resolved and Path(resolved[-1]).exists() and "windowsapps" not in resolved[-1].lower():
                    return resolved[-1]
        except Exception:
            continue
    return None


def _ensure_frozen_ai_venv() -> Optional[str]:
    """Creates or returns the managed AI venv when running from a PyInstaller frozen executable."""
    vpy = _venv_python_path()
    if vpy.exists():
        return str(vpy)
    sys_py = _discover_system_python_310()
    if not sys_py:
        return None
    try:
        WORK_DIR.mkdir(parents=True, exist_ok=True)
        subprocess.check_call([sys_py, "-m", "venv", str(VENV_DIR)])
        if vpy.exists():
            subprocess.run(
                [str(vpy), "-m", "pip", "install", "--upgrade", "pip", "-q"],
                capture_output=True,
                text=True,
                check=False,
            )
            subprocess.run(
                [str(vpy), "-m", "pip", "install", "numpy==1.26.4", "pillow==11.0.0"],
                capture_output=True,
                text=True,
                check=False,
            )
            return str(vpy)
    except Exception:
        return None
    return None


def detect_hardware() -> dict:
    now = time.time()
    with _HW_CACHE_LOCK:
        cached_info = _HW_CACHE.get("info")
        if cached_info is not None and now - float(_HW_CACHE.get("ts") or 0.0) < 60.0:
            return dict(cached_info)  # type: ignore[arg-type]

    info = {
        "os": sys.platform,
        "cpu_cores": os.cpu_count() or 4,
        "gpu": "CPU Mode (Universal)",
        "has_cuda": False,
        "vram_gb": 0.0,
    }
    if IS_FROZEN:
        vpy = _venv_python_path()
        if vpy.exists():
            try:
                probe_code = (
                    "import json, torch; "
                    "cuda = torch.cuda.is_available(); "
                    "mps = hasattr(torch.backends, 'mps') and torch.backends.mps.is_available(); "
                    "gpu = torch.cuda.get_device_name(0) if cuda else ('Apple Silicon GPU (MPS)' if mps else 'CPU Mode (Universal)'); "
                    "vram = round(getattr(torch.cuda.get_device_properties(0), 'total_memory', 0) / (1024**3), 2) if cuda else 0.0; "
                    "print(json.dumps({'gpu': gpu, 'has_cuda': bool(cuda), 'vram_gb': float(vram)}))"
                )
                res = subprocess.run(
                    [str(vpy), "-c", probe_code],
                    capture_output=True,
                    text=True,
                    timeout=10,
                    check=False,
                )
                if res.returncode == 0 and res.stdout.strip():
                    parsed = json.loads(res.stdout.strip().splitlines()[-1])
                    info["gpu"] = str(parsed.get("gpu", info["gpu"]))
                    info["has_cuda"] = bool(parsed.get("has_cuda", False))
                    info["vram_gb"] = float(parsed.get("vram_gb", 0.0))
            except Exception:
                pass
    else:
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

    # llama.cpp and CTranslate2 can use CUDA even when the PyTorch wheel is CPU-only.
    if not info["has_cuda"]:
        try:
            probe = subprocess.run(["nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"],
                capture_output=True, text=True, timeout=5, check=False,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if probe.returncode == 0 and probe.stdout.strip():
                name, memory = probe.stdout.splitlines()[0].rsplit(",", 1)
                info.update(gpu=name.strip(), has_cuda=True, vram_gb=round(float(memory.strip()) / 1024, 2))
        except (OSError, ValueError, subprocess.TimeoutExpired):
            pass
    with _HW_CACHE_LOCK:
        _HW_CACHE["ts"] = now
        _HW_CACHE["info"] = dict(info)
    return info


def select_whisper_variant() -> str:
    """Use the requested turbo model on CPU or CUDA, with an explicit developer override."""
    override = os.environ.get("AI_GALLERY_WHISPER_MODEL", "").strip().lower()
    if override in ALLOWED_WHISPER_VARIANTS:
        return override
    return "large-v3-turbo"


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
                "desc": "Produces pinned EmbeddingGemma 2 image and text vectors. Android compatibility must be verified during integration.",
                "size_hint": "~1.5 GB",
                "packages": [
                    "numpy==1.26.4",
                    "pillow==11.0.0",
                    "sentence-transformers==6.3.0",
                    "transformers==5.26.0",
                    "accelerate==1.6.0",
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
                "packages": ["numpy==1.26.4", "faster-whisper==1.1.0"],
                "import_check": "faster_whisper",
                "implemented": True,
                "requires_verified_marker": True,
            },
            "ocr": {
                "id": "ocr",
                "title": "Document & Bill OCR (PaddleOCR English + Hindi)",
                "model_ref": "PP-OCRv5-en-hi",
                "model_revision": "PP-OCRv5-en-hi-v1",
                "desc": "Reads bills, receipts, and signboards in English and Hindi.",
                "size_hint": "~100 MB",
                "packages": ["numpy==1.26.4", "pillow==11.0.0", "paddleocr==3.3.2", "paddlepaddle==3.2.2"],
                "import_check": "paddleocr",
                "implemented": True,
                "requires_verified_marker": True,
            },
            "prepare": {
                "id": "prepare", "title": "Photo & video preparation", "model_ref": "ffmpeg-adaptive-scenes",
                "model_revision": "ffmpeg-adaptive-scenes-v1", "desc": "Reads original video timestamps and samples scenes, including silent clips.",
                "size_hint": "~90 MB", "packages": ["imageio-ffmpeg==0.8.2", "opencv-python-headless==4.10.0.84", "scenedetect==0.6.7", "av==16.0.1"],
                "import_check": "scenedetect", "implemented": True, "requires_verified_marker": True,
            },
            "faces": {
                "id": "faces", "title": "People in photos & videos", "model_ref": "insightface-antelopev2",
                "model_revision": "insightface-antelopev2-v1", "desc": "Detects faces, groups PC People and records timed appearances. Names come from phone confirmations.",
                "size_hint": "~280 MB", "packages": ["numpy==1.26.4", "opencv-python-headless==4.10.0.84", "onnxruntime==1.23.2"],
                "import_check": "onnxruntime", "implemented": True, "requires_verified_marker": True,
            },
            "captions": {
                "id": "captions", "title": "Scenes & actions · Qwen", "model_ref": "qwen3.5:0.8b",
                "model_revision": "qwen-ollama-vision-v2", "desc": "Describes visible scenes and actions in photos and timestamped video frames. Thinking is disabled.",
                "size_hint": "~1.3 GB (local Q8_0 build)", "packages": ["pillow==11.0.0"],
                "import_check": "PIL", "implemented": True, "requires_verified_marker": True,
            },
        }

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self._install_lock = threading.Lock()
        self._frozen_probe_cache: Dict[Tuple[str, str, float], bool] = {}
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
        return _discover_system_python_310()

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
        mod = spec["import_check"]
        if IS_FROZEN or (marker.get("python_exec") and Path(marker["python_exec"]).resolve() != Path(sys.executable).resolve()):
            py_exec = marker.get("python_exec") or self._find_python_for_pip()
            if not py_exec or not Path(py_exec).exists():
                return False
            marker_ts = float(marker.get("verified_at") or 0.0)
            cache_key = (str(py_exec), mod, marker_ts)
            if cache_key in self._frozen_probe_cache:
                return self._frozen_probe_cache[cache_key]
            try:
                probe = subprocess.run(
                    [str(py_exec), "-c", f"import importlib.util, sys; sys.exit(0 if importlib.util.find_spec({mod!r}) else 1)"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    timeout=10,
                    check=False,
                )
                ok = probe.returncode == 0
            except Exception:
                ok = False
            self._frozen_probe_cache[cache_key] = ok
            return ok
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

    def start_install(self, keys: List[str], force: bool = False) -> dict:
        if not isinstance(keys, list):
            raise HTTPException(status_code=400, detail="models must be a list")
        with self.lock:
            self.MODEL_SPECS = self._build_model_specs()
            valid = [k for k in keys if isinstance(k, str) and k in self.MODEL_SPECS and self.MODEL_SPECS[k].get("implemented")]
        if not valid:
            raise HTTPException(status_code=400, detail="No valid implemented AI engines requested")
        to_install: List[str] = []
        with self.lock:
            for k in valid:
                if self.state[k]["status"] == "installing":
                    continue
                if not force and self._is_installed(k):
                    continue
                self.state[k] = {
                    "status": "installing",
                    "progress": 10,
                    "message": "Queued for installation...",
                    "error": None,
                }
                to_install.append(k)
        if to_install:
            threading.Thread(target=self._install_loop, args=(to_install,), daemon=True).start()
        return {"started": to_install}

    def _install_loop(self, keys: List[str]) -> None:
        with self._install_lock:
            self._install_loop_locked(keys)

    def _install_loop_locked(self, keys: List[str]) -> None:
        py_exec = _ensure_frozen_ai_venv() if IS_FROZEN else self._find_python_for_pip()
        for key in keys:
            spec = self.MODEL_SPECS[key]
            if not py_exec:
                with self.lock:
                    self.state[key] = {
                        "status": "error",
                        "progress": 0,
                        "message": "Python 3.10+ runtime required to install AI engines",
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
                    # Strictly download & verify authentic google/embeddinggemma-2 with BOTH image + text encoding (no trust_remote_code)
                    warmup_code = (
                        "from PIL import Image; "
                        "from sentence_transformers import SentenceTransformer; "
                        f"m = SentenceTransformer({EMBEDDING_MODEL_ID!r}, cache_folder={str(MODELS_DIR)!r}, revision={EMBEDDING_MODEL_HUB_REVISION!r}); "
                        "v_txt = m.encode('title: none | text: test photo', normalize_embeddings=True); "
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
                        "PaddleOCR(ocr_version='PP-OCRv5', lang='en', device='cpu'); "
                        "PaddleOCR(ocr_version='PP-OCRv5', lang='hi', device='cpu')"
                    )
                elif key == "prepare":
                    warmup_code = "import cv2, scenedetect, av, imageio_ffmpeg; assert imageio_ffmpeg.get_ffmpeg_exe()"
                elif key == "faces":
                    warmup_code = (
                        "import sys; "
                        f"sys.path.insert(0, {str(Path(__file__).parent.parent)!r}); "
                        "from ai_gallery_pc.face_onnx import AntelopeFaces; import numpy as np; "
                        f"m=AntelopeFaces({str(MODELS_DIR / 'models' / 'antelopev2')!r}); "
                        "m.get(np.zeros((112,112,3), dtype=np.uint8))"
                    )
                elif key == "captions":
                    # Verify an image request through the same adapter used for media jobs.
                    runner = _pc_engine().runner
                    with __import__("tempfile").TemporaryDirectory(dir=WORK_DIR) as temporary:
                        scratch = Path(temporary)
                        image_path = scratch / "probe.jpg"
                        Image.new("RGB", (32, 32), "gray").save(image_path)
                        runner.run("captions", {"prepared": {"frames": [{"path": str(image_path), "timestamp_sec": None, "shot_id": 0}]}}, scratch)
                    warmup_code = "pass"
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
        _atomic_write_json(self.path, self.members, mode=0o600)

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
            _prune_rate_limit_map(self.pin_failures_by_ip, now, PIN_WINDOW_SECONDS)
            recent = [t for t in self.pin_failures_by_ip.get(client_ip, []) if now - t < PIN_WINDOW_SECONDS]
            if len(recent) >= PIN_MAX_FAILURES:
                self.pin_failures_by_ip[client_ip] = recent
                raise HTTPException(
                    status_code=429,
                    detail="Too many failed PIN attempts. Wait 5 minutes before trying again.",
                )

            if not re.match(r"^\d{6}$", clean_pin):
                recent.append(now)
                self.pin_failures_by_ip[client_ip] = recent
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
                self.pin_failures_by_ip[client_ip] = recent
                raise HTTPException(status_code=401, detail="Invalid or expired pairing PIN")

            # Immediately invalidate one-time PIN so it can never be reused
            matched["pin"] = None
            matched["pin_expires_at"] = 0
            self.pin_failures_by_ip.pop(client_ip, None)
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
        with BATCHES_LOCK:
            to_drop = [bid for bid, b in BATCHES.items() if b.get("member_id") == member_id]
            for bid in to_drop:
                batch = BATCHES[bid]
                batch["revoked_hashes"] = sorted(set(batch.get("revoked_hashes", [])) | set(batch.get("files", {})) | set(batch.get("media_meta", {})))
                batch.update(state="cleanup_pending", result_delta=None, delta_sha256=None, updated_at=time.time())
                cleaned, error = (False, "Waiting for active upload") if batch.get("active_uploads") else _wipe_batch_temp_files(member_id, bid)
                if cleaned:
                    BATCHES.pop(bid, None)
                    DELTA_BYTES_CACHE.pop(bid, None)
                    _clear_batch_upload_locks_locked(bid)
                else:
                    batch["cleanup_error"] = error
            _save_batches_ledger_locked()
        PC_STORE.forget_library(member_id)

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
        self._ext_worker_lock = threading.Lock()
        self._ext_worker_proc: Optional[subprocess.Popen] = None
        self._ext_worker_py: Optional[str] = None
        self._ext_worker_out_q: Optional["queue.Queue[Optional[str]]"] = None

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
        for key in ("prepare", "faces", "captions"):
            if INSTALLER._is_installed(key):
                avail.append(INSTALLER.MODEL_SPECS[key]["model_ref"])
        return avail

    def process_pc_file(self, library_id, file_path, file_hash, media_type, input_kind, metadata, authorized):
        return _pc_engine().process(library_id, file_path, file_hash, media_type, input_kind, metadata, authorized)

    def process_pc_batch(self, library_id, items, on_complete=None, on_stage_progress=None):
        return _pc_engine().process_many(library_id, items, on_complete, on_stage_progress)

    def _get_embed_model(self):
        with self._lock:
            if self._embed_model is not None:
                return self._embed_model
            from sentence_transformers import SentenceTransformer  # type: ignore

            # Strictly load the declared multimodal model without trust_remote_code
            model = SentenceTransformer(
                EMBEDDING_MODEL_ID,
                cache_folder=str(MODELS_DIR),
                revision=EMBEDDING_MODEL_HUB_REVISION,
            )
            # Smoke-verify multimodal image + text capability before caching
            probe_img = Image.new("RGB", (32, 32), (128, 128, 128))
            v_img = np.asarray(model.encode(probe_img, normalize_embeddings=True), dtype=np.float32).flatten()
            v_txt = np.asarray(model.encode("title: none | text: probe", normalize_embeddings=True), dtype=np.float32).flatten()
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

    @staticmethod
    def _build_external_worker_loop_script() -> str:
        return (
            "import contextlib, json, sys, numpy as np\n"
            "from pathlib import Path\n"
            "from PIL import Image, ImageOps\n"
            "_cache = {'embed': None, 'embed_key': None, 'ocr': None, 'ocr_langs': [], 'whisper': None, 'whisper_key': None}\n"
            "def _get_embed(model_id, models_dir, revision=None):\n"
            "    key = (model_id, revision)\n"
            "    if _cache['embed'] is None or _cache['embed_key'] != key:\n"
            "        from sentence_transformers import SentenceTransformer\n"
            "        _cache['embed'] = SentenceTransformer(model_id, cache_folder=models_dir, revision=revision)\n"
            "        _cache['embed_key'] = key\n"
            "    return _cache['embed']\n"
            "def _get_ocr():\n"
            "    if _cache['ocr'] is None:\n"
            "        from paddleocr import PaddleOCR\n"
            "        engines, langs = {'en': PaddleOCR(use_angle_cls=True, lang='en', show_log=False)}, ['en']\n"
            "        try:\n"
            "            engines['hi'] = PaddleOCR(use_angle_cls=True, lang='devanagari', show_log=False); langs.append('hi')\n"
            "        except Exception:\n"
            "            pass\n"
            "        _cache['ocr'] = engines; _cache['ocr_langs'] = langs\n"
            "    return _cache['ocr'], _cache['ocr_langs']\n"
            "def _get_whisper(variant, dev, ctype, models_dir):\n"
            "    key = (variant, dev, ctype)\n"
            "    if _cache['whisper'] is None or _cache['whisper_key'] != key:\n"
            "        from faster_whisper import WhisperModel\n"
            "        _cache['whisper'] = WhisperModel(variant, device=dev, compute_type=ctype, download_root=models_dir)\n"
            "        _cache['whisper_key'] = key\n"
            "    return _cache['whisper']\n"
            "def _handle(req):\n"
            "    fp = Path(req['file_path']); models_dir = req['models_dir']\n"
            "    stages, errors, missing = {}, [], []\n"
            "    res = {'file_hash': req['file_hash'], 'input_kind': req['input_kind'], 'embedding_model': req['embed_model'], "
            "'embedding_revision': req['embed_rev'], 'embedding_dims': 0, 'stages': stages, 'errors': errors, "
            "'missing_engines': missing, 'all_required_stages_ok': False, 'ai_upgraded': False}\n"
            "    if req['media_type'] == 'image':\n"
            "        try:\n"
            "            with Image.open(fp) as ri: img = ImageOps.exif_transpose(ri).convert('RGB')\n"
            "        except Exception as e:\n"
            "            stages['decode'] = 'failed'; errors.append(str(e)); return res\n"
            "        if req['has_embeddings']:\n"
            "            try:\n"
            "                m = _get_embed(req['embed_model'], models_dir, req.get('embed_hub_rev'))\n"
            "                v = np.asarray(m.encode(img, normalize_embeddings=True), dtype=np.float32).flatten()\n"
            "                if v.size in (256, 768) and np.all(np.isfinite(v)):\n"
            "                    res['embedding_vector'] = v.tolist(); res['embedding_dims'] = int(v.size); stages['embedding'] = 'done'\n"
            "                else:\n"
            "                    stages['embedding'] = 'failed'; errors.append(f'Invalid dims {v.size}')\n"
            "            except Exception as e:\n"
            "                stages['embedding'] = 'failed'; errors.append(str(e))\n"
            "        else:\n"
            "            stages['embedding'] = 'missing_engine'; missing.append('embeddings')\n"
            "        if req['has_ocr']:\n"
            "            try:\n"
            "                engines, langs = _get_ocr()\n"
            "                lines, seen = [], set()\n"
            "                for eng in engines.values():\n"
            "                    out = eng.ocr(str(fp), cls=True) or []\n"
            "                    for page in out:\n"
            "                        for line in (page or []):\n"
            "                            if line and len(line) >= 2 and line[1] and line[1][0]:\n"
            "                                tv = str(line[1][0]).strip()\n"
            "                                cf = float(line[1][1]) if len(line[1]) > 1 else 1.0\n"
            "                                if tv and cf >= 0.55 and tv.lower() not in seen: seen.add(tv.lower()); lines.append(tv)\n"
            "                stages['ocr'] = 'done'; res['ocr_languages'] = langs\n"
            "                if lines: res['ocr_text'] = ' | '.join(lines)[:1500]\n"
            "            except Exception as e:\n"
            "                stages['ocr'] = 'failed'; errors.append(str(e))\n"
            "        else:\n"
            "            stages['ocr'] = 'missing_engine'; missing.append('ocr')\n"
            "        ok = stages.get('embedding') == 'done' and stages.get('ocr') == 'done'\n"
            "        res['all_required_stages_ok'] = ok; res['ai_upgraded'] = ok\n"
            "        return res\n"
            "    if req['has_speech']:\n"
            "        try:\n"
            "            wm = _get_whisper(req['whisper_variant'], req['whisper_dev'], req['whisper_ctype'], models_dir)\n"
            "            segs, _ = wm.transcribe(str(fp), beam_size=3, vad_filter=True)\n"
            "            utts = [{'start_sec': round(float(s.start), 2), 'end_sec': round(float(s.end), 2), 'transcript': (s.text or '').strip(), 'language': 'auto'} for s in segs if (s.text or '').strip()]\n"
            "            stages['speech'] = 'done'; res['speech_model'] = f\"faster-whisper-{req['whisper_variant']}\"\n"
            "            res['utterances'] = utts; res['transcript_total_count'] = len(utts); res['transcript_truncated'] = False\n"
            "            res['transcript_status'] = 'ready' if utts else 'silent'\n"
            "        except Exception as e:\n"
            "            stages['speech'] = 'failed'; errors.append(str(e))\n"
            "    else:\n"
            "        stages['speech'] = 'missing_engine'; missing.append('speech')\n"
            "    if res.get('utterances'):\n"
            "        if req['has_embeddings']:\n"
            "            try:\n"
            "                m = _get_embed(req['embed_model'], models_dir, req.get('embed_hub_rev'))\n"
            "                doc_text = 'title: none | text: ' + ' '.join(u['transcript'] for u in res['utterances'])\n"
            "                v = np.asarray(m.encode(doc_text, normalize_embeddings=True), dtype=np.float32).flatten()\n"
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
            "    return res\n"
            "real_stdout = sys.stdout\n"
            "for raw_line in sys.stdin:\n"
            "    raw_line = raw_line.strip()\n"
            "    if not raw_line: continue\n"
            "    with contextlib.redirect_stdout(sys.stderr):\n"
            "        req = json.loads(raw_line)\n"
            "        out = _handle(req)\n"
            "    real_stdout.write(json.dumps(out) + '\\n')\n"
            "    real_stdout.flush()\n"
        )

    def _kill_external_worker_locked(self) -> None:
        proc = self._ext_worker_proc
        self._ext_worker_proc = None
        self._ext_worker_py = None
        self._ext_worker_out_q = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def _ensure_external_worker_locked(self, py_exec: str) -> Tuple[subprocess.Popen, "queue.Queue[Optional[str]]"]:
        if (
            self._ext_worker_proc is not None
            and self._ext_worker_proc.poll() is None
            and self._ext_worker_py == py_exec
            and self._ext_worker_out_q is not None
        ):
            return self._ext_worker_proc, self._ext_worker_out_q

        self._kill_external_worker_locked()
        proc = subprocess.Popen(
            [py_exec, "-u", "-c", self._build_external_worker_loop_script()],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            bufsize=1,
        )
        out_q: "queue.Queue[Optional[str]]" = queue.Queue()

        def _reader(stream, q_ref) -> None:
            try:
                for line in stream:
                    q_ref.put(line)
            finally:
                q_ref.put(None)

        threading.Thread(target=_reader, args=(proc.stdout, out_q), daemon=True).start()
        self._ext_worker_proc = proc
        self._ext_worker_py = py_exec
        self._ext_worker_out_q = out_q
        return proc, out_q

    @staticmethod
    def _compute_worker_timeout_sec(file_path: Path, media_type: str) -> int:
        if media_type == "image":
            return 300
        try:
            size_mb = file_path.stat().st_size / (1024 * 1024)
        except Exception:
            size_mb = 50.0
        # Generous scale-aware video budget (15 min minimum up to 60 min for long recordings on slower CPUs)
        return int(min(3600, max(900, int(size_mb * 4) + 600)))

    def _run_external_ai_worker(
        self,
        file_path: Path,
        file_hash: str,
        media_type: str,
        input_kind: str,
    ) -> dict:
        """
        In packaged frozen executables (R06), optional AI packs live in the self-managed external
        Python venv. Uses a persistent line-delimited JSON worker process so models stay warm across
        the entire batch and distinguishes timeouts/crashes from missing engines (never silently
        falling back to an unequipped main interpreter!).
        """
        py_exec = INSTALLER._find_python_for_pip()
        if not py_exec or not Path(py_exec).exists():
            missing = ["embeddings", "ocr"] if media_type == "image" else ["speech", "embeddings"]
            stages = {k: "missing_engine" for k in (["embedding", "ocr"] if media_type == "image" else ["speech", "embedding"])}
            return {
                "file_hash": file_hash,
                "input_kind": input_kind,
                "embedding_model": EMBEDDING_MODEL_ID,
                "embedding_revision": EMBEDDING_MODEL_REVISION,
                "embedding_dims": 0,
                "stages": stages,
                "errors": ["External AI Python runtime not installed yet"],
                "missing_engines": missing,
                "all_required_stages_ok": False,
                "ai_upgraded": False,
            }

        hw = detect_hardware()
        payload = {
            "file_path": str(file_path),
            "file_hash": file_hash,
            "media_type": media_type,
            "input_kind": input_kind,
            "models_dir": str(MODELS_DIR),
            "embed_model": EMBEDDING_MODEL_ID,
            "embed_rev": EMBEDDING_MODEL_REVISION,
            "embed_hub_rev": EMBEDDING_MODEL_HUB_REVISION,
            "has_embeddings": INSTALLER._is_installed("embeddings"),
            "has_ocr": INSTALLER._is_installed("ocr"),
            "has_speech": INSTALLER._is_installed("speech"),
            "whisper_variant": select_whisper_variant(),
            "whisper_dev": "cuda" if hw["has_cuda"] else "cpu",
            "whisper_ctype": "float16" if hw["has_cuda"] else "int8",
        }
        timeout_sec = self._compute_worker_timeout_sec(file_path, media_type)

        with self._ext_worker_lock:
            try:
                proc, out_q = self._ensure_external_worker_locked(py_exec)
                assert proc.stdin is not None
                proc.stdin.write(json.dumps(payload) + "\n")
                proc.stdin.flush()
                raw_line = out_q.get(timeout=timeout_sec)
                if raw_line is None:
                    self._kill_external_worker_locked()
                    raise RuntimeError("External AI worker exited unexpectedly")
                parsed = json.loads(raw_line.strip())
                if isinstance(parsed, dict) and parsed.get("file_hash") == file_hash:
                    return parsed
                raise RuntimeError("External AI worker returned malformed result")
            except queue.Empty:
                self._kill_external_worker_locked()
                stage_names = ["embedding", "ocr"] if media_type == "image" else ["speech", "embedding"]
                return {
                    "file_hash": file_hash,
                    "input_kind": input_kind,
                    "embedding_model": EMBEDDING_MODEL_ID,
                    "embedding_revision": EMBEDDING_MODEL_REVISION,
                    "embedding_dims": 0,
                    "stages": {s: "failed" for s in stage_names},
                    "errors": [f"worker_timeout: AI processing exceeded {timeout_sec}s limit"],
                    "missing_engines": [],
                    "worker_timed_out": True,
                    "all_required_stages_ok": False,
                    "ai_upgraded": False,
                }
            except Exception as exc:
                self._kill_external_worker_locked()
                stage_names = ["embedding", "ocr"] if media_type == "image" else ["speech", "embedding"]
                return {
                    "file_hash": file_hash,
                    "input_kind": input_kind,
                    "embedding_model": EMBEDDING_MODEL_ID,
                    "embedding_revision": EMBEDDING_MODEL_REVISION,
                    "embedding_dims": 0,
                    "stages": {s: "failed" for s in stage_names},
                    "errors": [f"worker_error: {exc}"],
                    "missing_engines": [],
                    "all_required_stages_ok": False,
                    "ai_upgraded": False,
                }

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
            return self._run_external_ai_worker(file_path, file_hash, media_type, input_kind)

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
                result["transcript_total_count"] = len(utterances)
                result["transcript_truncated"] = False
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
                    vec = model.encode(f"title: none | text: {full_text}", normalize_embeddings=True)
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
PC_STORE = PcStore(WORK_DIR / "pc_index.sqlite3")


def _pc_engine():
    configure_telemetry(WORK_DIR)
    config_path = WORK_DIR / "pipeline_settings.json"
    config = json.loads(config_path.read_text(encoding="utf-8-sig")) if config_path.exists() else {}
    return PcEngine(PC_STORE, StageRunner(INSTALLER._find_python_for_pip() or sys.executable, MODELS_DIR, config))


def _embedding_profile(dimensions=None):
    if dimensions is None:
        dimensions = int(_pc_engine().runner.config.get("embedding_dimensions", 768))
    return EMBEDDING_PROFILE if dimensions == 768 else f"{EMBEDDING_PROFILE}-mrl{dimensions}"

# -----------------------------------------------------------------------------
# 5. Persistent Atomic Batch Ledger, Worker Queue, & Temp Upload Reaper
# -----------------------------------------------------------------------------
BATCHES: Dict[str, dict] = {}
BATCHES_LOCK = threading.Lock()
UPLOAD_FILE_LOCKS: Dict[Tuple[str, str], threading.Lock] = {}
DELTA_BYTES_CACHE: Dict[str, Tuple[str, bytes]] = {}
JOB_QUEUE: "queue.Queue[str]" = queue.Queue()
ACTIVE_JOB: Dict[str, Optional[str]] = {"batch_id": None, "member_name": None}


def _get_upload_file_lock(batch_id: str, file_hash: str) -> threading.Lock:
    with BATCHES_LOCK:
        key = (batch_id, file_hash)
        lk = UPLOAD_FILE_LOCKS.get(key)
        if lk is None:
            lk = threading.Lock()
            UPLOAD_FILE_LOCKS[key] = lk
        return lk


def _clear_batch_upload_locks_locked(batch_id: str) -> None:
    for key in [k for k in UPLOAD_FILE_LOCKS if k[0] == batch_id]:
        UPLOAD_FILE_LOCKS.pop(key, None)


def _save_batches_ledger_locked() -> None:
    _atomic_write_json(BATCHES_LEDGER_FILE, BATCHES)


SELF_HEAL_STATS = {
    "db_health": "ok",
    "wal_checkpointed": False,
    "recovered_tasks": 0,
    "recovered_batches": 0,
    "reaped_batches": 0,
    "last_reap_at": None,
}


def _self_healing_snapshot() -> dict:
    gpu_fallbacks = 0
    worker_respawns = 0
    try:
        runner = _pc_engine().runner
        gpu_fallbacks = int(getattr(runner, "gpu_fallback_count", 0))
        worker_respawns = int(getattr(runner, "worker_respawn_count", 0))
    except Exception:
        pass
    return {
        **SELF_HEAL_STATS,
        "gpu_fallbacks": gpu_fallbacks,
        "worker_respawns": worker_respawns,
    }


def _load_batches_ledger() -> None:
    if not BATCHES_LEDGER_FILE.exists():
        return
    try:
        raw = json.loads(BATCHES_LEDGER_FILE.read_text(encoding="utf-8-sig"))
        if isinstance(raw, dict):
            BATCHES.clear()
            dirty = False
            for bid, entry in raw.items():
                if not isinstance(entry, dict):
                    continue
                # Threads from the previous process cannot still own an upload.
                if entry.get("active_uploads"):
                    dirty = True
                entry["active_uploads"] = 0
                if entry.get("state") == "processing":
                    entry["state"] = "queued"
                    entry["updated_at"] = time.time()
                    SELF_HEAL_STATS["recovered_batches"] += 1
                    dirty = True
                if entry.get("state") == "ready" and (not isinstance(entry.get("result_delta"), dict) or not entry.get("delta_sha256")):
                    mid = entry.get("member_id", "")
                    cleaned, clean_err = _wipe_batch_temp_files(mid, bid)
                    _wipe_batch_staged_edits(mid, bid)
                    entry["error"] = entry.get("error") or "Missing result delta after restart"
                    SELF_HEAL_STATS["recovered_batches"] += 1
                    entry["result_delta"] = None
                    entry["delta_sha256"] = None
                    if cleaned:
                        entry["state"] = "failed"
                        entry["files"] = {}
                        entry["cleanup_files"] = {}
                        entry["total_batch_bytes"] = 0
                    else:
                        entry["state"] = "cleanup_pending"
                        entry["cleanup_error"] = clean_err
                    dirty = True
                # Clean up orphaned batches for deleted members regardless of state
                if not MEMBER_STORE.get_by_id(entry.get("member_id", "")):
                    mid = entry.get("member_id", "")
                    _wipe_batch_temp_files(mid, bid)
                    _wipe_batch_staged_edits(mid, bid)
                    dirty = True
                    continue
                # Verify uploaded files still exist and match ledger bytes after unexpected PC restart
                if entry.get("state") in ("uploading", "queued"):
                    # Drop abandoned empty probe_* handshakes on startup so they never pile up toward 429 limits.
                    if str(bid).startswith("probe_") and entry.get("state") == "uploading" and not (entry.get("files") or {}):
                        dirty = True
                        continue
                    files_map = entry.get("files") or {}
                    has_missing_or_short = False
                    recomputed_bytes = 0
                    for fhash, fmeta in list(files_map.items()):
                        if not isinstance(fmeta, dict):
                            continue
                        fp_str = fmeta.get("path")
                        fp = Path(fp_str) if fp_str else None
                        actual_size = fp.stat().st_size if (fp and fp.exists() and fp.is_file()) else 0
                        expected_rec = int(fmeta.get("bytes_received", 0))
                        expected_total = int(fmeta.get("total_bytes", 0))
                        expected_sha = str(fmeta.get("expected_sha256") or "").strip().lower()
                        is_oversized = expected_total > 0 and actual_size > expected_total
                        is_complete_size_mismatch = bool(fmeta.get("complete")) and expected_total > 0 and actual_size != expected_total
                        if is_oversized or is_complete_size_mismatch:
                            if fp and fp.exists():
                                try:
                                    fp.unlink(missing_ok=True)
                                except Exception:
                                    pass
                            actual_size = 0
                            fmeta["bytes_received"] = 0
                            fmeta["complete"] = False
                            fmeta["sha256_verified"] = False
                            has_missing_or_short = True
                            dirty = True
                        elif actual_size == expected_total and expected_total > 0 and expected_sha and fp:
                            # A crash can happen after the final fsync and before the ledger
                            # commit. Verify those bytes instead of returning an unusable
                            # offset at EOF with complete=false.
                            try:
                                valid_hash = hmac.compare_digest(_sha256_file(fp), expected_sha)
                            except OSError:
                                valid_hash = False
                            if not valid_hash:
                                try:
                                    fp.unlink(missing_ok=True)
                                    actual_size = 0
                                except OSError:
                                    pass
                            if fmeta.get("complete") != valid_hash or fmeta.get("sha256_verified") != valid_hash or expected_rec != actual_size:
                                dirty = True
                            fmeta.update(bytes_received=actual_size, complete=valid_hash, sha256_verified=valid_hash)
                            has_missing_or_short |= not valid_hash
                        elif actual_size != expected_rec:
                            fmeta["bytes_received"] = actual_size
                            fmeta["complete"] = False
                            fmeta["sha256_verified"] = False
                            has_missing_or_short = True
                            dirty = True
                        elif not fmeta.get("complete") or not fmeta.get("sha256_verified"):
                            has_missing_or_short = True
                        elif expected_sha and fp and fp.exists():
                            try:
                                if not hmac.compare_digest(_sha256_file(fp), expected_sha):
                                    fp.unlink(missing_ok=True)
                                    actual_size = 0
                                    fmeta["bytes_received"] = 0
                                    fmeta["complete"] = False
                                    fmeta["sha256_verified"] = False
                                    has_missing_or_short = True
                                    dirty = True
                            except Exception:
                                fmeta["bytes_received"] = 0
                                fmeta["complete"] = False
                                fmeta["sha256_verified"] = False
                                has_missing_or_short = True
                                dirty = True
                        recomputed_bytes += actual_size
                    entry["total_batch_bytes"] = recomputed_bytes
                    if entry.get("state") == "queued" and has_missing_or_short:
                        entry["state"] = "uploading"
                        dirty = True
                BATCHES[bid] = entry
                if entry.get("state") == "queued":
                    JOB_QUEUE.put(bid)
            if dirty:
                _save_batches_ledger_locked()
    except Exception:
        BATCHES.clear()
        backup = BATCHES_LEDGER_FILE.with_name(f"{BATCHES_LEDGER_FILE.name}.corrupt.{int(time.time())}")
        try:
            shutil.copy2(str(BATCHES_LEDGER_FILE), str(backup))
        except Exception:
            pass
    if TEMP_UPLOADS_DIR.exists():
        for scratch_dir in TEMP_UPLOADS_DIR.glob("*/*/analysis_*"):
            if scratch_dir.is_dir():
                shutil.rmtree(scratch_dir, ignore_errors=True)


def _wipe_batch_staged_edits(member_id: str, batch_id: str) -> None:
    try:
        staged = _ensure_within_dir(PROFILES_DIR, PROFILES_DIR / member_id / f"staged_edits_{batch_id}")
        if staged.exists():
            shutil.rmtree(staged, ignore_errors=True)
    except Exception:
        pass


def _wipe_batch_temp_files(member_id: str, batch_id: str) -> Tuple[bool, Optional[str]]:
    """
    Deletes a batch's temporary upload directory with brief retries for transient Windows file locks
    and EXPLICITLY verifies that the directory no longer exists on disk before reporting success.
    """
    try:
        target = _ensure_within_dir(TEMP_UPLOADS_DIR, TEMP_UPLOADS_DIR / member_id / batch_id)
    except Exception as exc:
        return False, f"Invalid batch path: {exc}"

    if not target.exists():
        return True, None

    last_err: Optional[str] = None
    for attempt in range(3):
        try:
            def _handle_readonly(func, path_str, _exc_info):
                try:
                    os.chmod(path_str, 0o700)
                    func(path_str)
                except Exception:
                    pass

            shutil.rmtree(target, onerror=_handle_readonly)
        except Exception as exc:
            last_err = str(exc)
        if not target.exists():
            return True, None
        time.sleep(0.15 * (attempt + 1))

    return False, last_err or f"Temporary upload directory still exists: {target}"


def reap_expired_batches(max_age_sec: float = BATCH_TTL_SECONDS) -> int:
    """Expires abandoned temp uploads and retries any pending cleanup batches so PC never retains originals."""
    now = time.time()
    cleaned = 0
    ledger_dirty = False
    with BATCHES_LOCK:
        for bid in list(BATCHES.keys()):
            b = BATCHES[bid]
            updated = float(b.get("updated_at") or b.get("created_at") or 0)
            age = now - updated
            state = b.get("state")
            if b.get("active_uploads"):
                continue
            if not b.get("active_uploads"):
                for fhash, meta in list(b.get("cleanup_files", {}).items()):
                    try:
                        target = _ensure_within_dir(TEMP_UPLOADS_DIR, Path(meta["path"]))
                        target.unlink(missing_ok=True)
                    except OSError:
                        continue
                    b["cleanup_files"].pop(fhash, None)
                    b["total_batch_bytes"] = max(0, int(b.get("total_batch_bytes", 0)) - int(meta.get("bytes_received", 0)))
                    ledger_dirty = True
            if state == "cleanup_pending":
                ok, err = _wipe_batch_temp_files(b.get("member_id", ""), bid)
                _wipe_batch_staged_edits(b.get("member_id", ""), bid)
                if ok:
                    if not MEMBER_STORE.get_by_id(b.get("member_id", "")):
                        BATCHES.pop(bid, None)
                        DELTA_BYTES_CACHE.pop(bid, None)
                        _clear_batch_upload_locks_locked(bid)
                        cleaned += 1
                        ledger_dirty = True
                        continue
                    was_acked_cleanup = bool(b.get("delta_sha256")) and not b.get("error")
                    b["state"] = "acked" if was_acked_cleanup else "failed"
                    b["files"] = {}
                    b["cleanup_files"] = {}
                    b["total_batch_bytes"] = 0
                    b["result_delta"] = None
                    b["cleanup_error"] = None
                    if was_acked_cleanup:
                        b["acked_at"] = now
                    b["updated_at"] = now
                    if was_acked_cleanup and b.get("delta_sha256"):
                        PC_STORE.record_receipt(b["member_id"], bid, b["delta_sha256"], cleaned=True)
                    _clear_batch_upload_locks_locked(bid)
                    cleaned += 1
                    ledger_dirty = True
                else:
                    b["cleanup_error"] = err
                    ledger_dirty = True
                continue
            effective_ttl = READY_BATCH_TTL_SECONDS if (state == "ready" and max_age_sec == BATCH_TTL_SECONDS) else max_age_sec
            if state not in ("queued", "processing") and int(b.get("active_uploads", 0)) <= 0 and age > effective_ttl:
                if state != "acked":
                    ok, err = _wipe_batch_temp_files(b.get("member_id", ""), bid)
                    _wipe_batch_staged_edits(b.get("member_id", ""), bid)
                    if ok:
                        cleaned += 1
                        BATCHES.pop(bid, None)
                        DELTA_BYTES_CACHE.pop(bid, None)
                        _clear_batch_upload_locks_locked(bid)
                        ledger_dirty = True
                    else:
                        b["state"] = "cleanup_pending"
                        b["cleanup_error"] = err
                        ledger_dirty = True
                else:
                    BATCHES.pop(bid, None)
                    DELTA_BYTES_CACHE.pop(bid, None)
                    _clear_batch_upload_locks_locked(bid)
                    ledger_dirty = True
        if ledger_dirty:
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
                            shutil.rmtree(batch_dir, ignore_errors=False)
                            if not batch_dir.exists():
                                cleaned += 1
                    except Exception:
                        pass
    return cleaned


def _reaper_loop() -> None:
    while True:
        try:
            reaped = reap_expired_batches()
            SELF_HEAL_STATS["reaped_batches"] += int(reaped or 0)
            SELF_HEAL_STATS["last_reap_at"] = time.time()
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
                media_meta_explicit = bool(batch.get("media_meta_explicit", bool(media_meta)))

            items_out = []
            upgraded_count = 0
            work = []
            for idx, (fhash, fmeta) in enumerate(files_snapshot.items(), start=1):
                if media_meta_explicit and fhash not in media_meta:
                    continue
                with BATCHES_LOCK:
                    cur_b = BATCHES.get(batch_id)
                    if cur_b is None or not MEMBER_STORE.get_by_id(member_id) or fhash in set(cur_b.get("revoked_hashes") or []):
                        continue
                    PC_STORE.authorize(member_id, fhash, media_meta.get(fhash, {}))
                fpath = Path(fmeta["path"])
                meta_entry = media_meta.get(fhash, {})
                mtype = meta_entry.get("media_type", "image")
                input_kind = meta_entry.get("input_kind") or fmeta.get("input_kind") or "original"
                def still_authorized(file_hash=fhash):
                    with BATCHES_LOCK:
                        current = BATCHES.get(batch_id)
                        return bool(MEMBER_STORE.get_by_id(member_id) and current and file_hash not in current.get("revoked_hashes", []))
                work.append(dict(file_path=fpath, file_hash=fhash, media_type=mtype, input_kind=input_kind,
                    metadata=meta_entry, authorized=still_authorized))
            batch_t0 = time.perf_counter()
            last_tel_stage = None
            last_tel_prog = -1.0
            emit_event(
                "batch_start",
                work_dir=WORK_DIR,
                batch_id=batch_id,
                member_id=member_id,
                total_items=len(work),
                images=sum(1 for w in work if w["media_type"] == "image"),
                videos=sum(1 for w in work if w["media_type"] == "video"),
                vram_free_mib=query_free_vram_mib(),
            )
            total = max(len(work), 1)
            if hasattr(PIPELINE, "process_pc_batch"):
                completed_files = 0
                def progress(result):
                    nonlocal completed_files
                    completed_files += 1
                    with BATCHES_LOCK:
                        current = BATCHES.get(batch_id)
                        if current:
                            current.update(
                                progress=round(completed_files / total, 3),
                                completed_items=completed_files,
                                total_items=len(work),
                                updated_at=time.time(),
                            )
                def stage_progress_cb(active_stage, stage_fractions, done_count, total_count):
                    nonlocal last_tel_stage, last_tel_prog
                    weighted = (
                        0.12 * float(stage_fractions.get("prepare", 0.0))
                        + 0.18 * float(stage_fractions.get("faces", 0.0))
                        + 0.28 * float(stage_fractions.get("captions", 0.0))
                        + 0.14 * float(stage_fractions.get("ocr", 0.0))
                        + 0.12 * float(stage_fractions.get("speech", 0.0))
                        + 0.16 * float(stage_fractions.get("embedding", 0.0))
                    )
                    next_prog = 0.0
                    with BATCHES_LOCK:
                        current = BATCHES.get(batch_id)
                        if current:
                            prev_prog = float(current.get("progress") or 0.0)
                            next_prog = round(max(prev_prog, min(0.99, weighted)), 3)
                            current.update(
                                progress=next_prog,
                                current_stage=active_stage,
                                completed_items=done_count,
                                total_items=total_count,
                                stage_progress={
                                    **stage_fractions,
                                    "people": stage_fractions.get("faces", 0.0),
                                    "scenes": stage_fractions.get("captions", 0.0),
                                    "text": stage_fractions.get("ocr", 0.0),
                                    "subtitles": stage_fractions.get("speech", 0.0),
                                },
                                updated_at=time.time(),
                            )
                    if active_stage != last_tel_stage or (next_prog - last_tel_prog) >= 0.25:
                        last_tel_stage = active_stage
                        last_tel_prog = next_prog
                        emit_event(
                            "batch_stage_progress",
                            work_dir=WORK_DIR,
                            batch_id=batch_id,
                            active_stage=active_stage,
                            progress=next_prog,
                            completed_items=done_count,
                            total_items=total_count,
                            vram_free_mib=query_free_vram_mib(),
                        )
                try:
                    processed = PIPELINE.process_pc_batch(member_id, work, progress, stage_progress_cb)
                except TypeError:
                    processed = PIPELINE.process_pc_batch(member_id, work, progress)
            else:
                processed = []
                for item in work:
                    if hasattr(PIPELINE, "process_pc_file"):
                        processed.append(PIPELINE.process_pc_file(member_id, **item))
                    else:
                        processed.append(PIPELINE.process_file(item["file_path"], item["file_hash"], item["media_type"], input_kind=item["input_kind"]))
            for idx, res in enumerate(processed, start=1):
                fhash = res["file_hash"]
                with BATCHES_LOCK:
                    cur_b = BATCHES.get(batch_id)
                    if cur_b is not None and fhash not in set(cur_b.get("revoked_hashes") or []):
                        if res.get("ai_upgraded"):
                            upgraded_count += 1
                        items_out.append(res)
                    if cur_b is not None:
                        cur_b["progress"] = round(idx / total, 3)
                        cur_b["completed_items"] = idx
                        cur_b["total_items"] = len(work)
                        cur_b["updated_at"] = time.time()

            with BATCHES_LOCK:
                if batch_id in BATCHES and not MEMBER_STORE.get_by_id(member_id):
                    _wipe_batch_temp_files(member_id, batch_id)
                    _wipe_batch_staged_edits(member_id, batch_id)
                    BATCHES.pop(batch_id, None)
                    DELTA_BYTES_CACHE.pop(batch_id, None)
                    _clear_batch_upload_locks_locked(batch_id)
                    _save_batches_ledger_locked()
                elif batch_id in BATCHES and MEMBER_STORE.get_by_id(member_id):
                    revoked_set = set(BATCHES[batch_id].get("revoked_hashes") or [])
                    filtered_items = [it for it in items_out if it.get("file_hash") not in revoked_set]
                    dimensions = {it.get("stage_results", {}).get("embedding", {}).get("dimensions") for it in filtered_items}
                    dimensions.discard(None)
                    if len(dimensions) > 1:
                        raise RuntimeError("Batch results contain incompatible embedding dimensions")
                    result_dimensions = next(iter(dimensions), int(_pc_engine().runner.config.get("embedding_dimensions", 768)))
                    delta_payload = {
                        "batch_id": batch_id,
                        "schema_version": SCHEMA_VERSION,
                        "protocol_version": PROTOCOL_VERSION,
                        "embedding_profile": _embedding_profile(result_dimensions),
                        "embedding_model": EMBEDDING_MODEL_ID,
                        "embedding_revision": EMBEDDING_MODEL_REVISION,
                        "embedding_hub_revision": EMBEDDING_MODEL_HUB_REVISION,
                        "embedding_dimensions": result_dimensions,
                        "embedding_normalization": "l2",
                        "available_models": PIPELINE.available_models(),
                        "items": filtered_items,
                        "people_updates": PC_STORE.people_updates(member_id, {it["file_hash"] for it in filtered_items}),
                        "result_contract": "pc-stages-v1",
                    }
                    raw_delta_bytes, delta_sha256 = _canonical_delta_bytes(delta_payload)
                    BATCHES[batch_id]["result_delta"] = delta_payload
                    BATCHES[batch_id]["delta_sha256"] = delta_sha256
                    DELTA_BYTES_CACHE[batch_id] = (delta_sha256, raw_delta_bytes)
                    BATCHES[batch_id]["state"] = "ready"
                    BATCHES[batch_id]["progress"] = 1.0
                    BATCHES[batch_id]["stage_progress"] = {
                        "prepare": 1.0, "faces": 1.0, "captions": 1.0, "ocr": 1.0, "speech": 1.0, "embedding": 1.0,
                        "people": 1.0, "scenes": 1.0, "text": 1.0, "subtitles": 1.0,
                    }
                    BATCHES[batch_id]["updated_at"] = time.time()
                    _save_batches_ledger_locked()
                    emit_event(
                        "batch_ready",
                        work_dir=WORK_DIR,
                        batch_id=batch_id,
                        member_id=member_id,
                        elapsed_sec=round(time.perf_counter() - batch_t0, 4),
                        items_count=len(filtered_items),
                        upgraded_count=upgraded_count,
                        delta_bytes=len(raw_delta_bytes),
                        vram_free_mib=query_free_vram_mib(),
                    )
            MEMBER_STORE.record_sync_complete(member_id, upgraded_count)
        except Exception as exc:
            emit_event(
                "batch_failed",
                level="ERROR",
                work_dir=WORK_DIR,
                batch_id=batch_id,
                error=str(exc)[:300],
            )
            try:
                with BATCHES_LOCK:
                    DELTA_BYTES_CACHE.pop(batch_id, None)
                    if batch_id in BATCHES:
                        mid = BATCHES[batch_id].get("member_id", "")
                        BATCHES[batch_id]["state"] = "failed"
                        BATCHES[batch_id]["error"] = str(exc)[:300]
                        BATCHES[batch_id]["result_delta"] = None
                        BATCHES[batch_id]["delta_sha256"] = None
                        BATCHES[batch_id]["updated_at"] = time.time()
                        cleaned, clean_err = _wipe_batch_temp_files(mid, batch_id)
                        _wipe_batch_staged_edits(mid, batch_id)
                        if not cleaned:
                            BATCHES[batch_id]["cleanup_error"] = clean_err
                            BATCHES[batch_id]["state"] = "cleanup_pending"
                        else:
                            BATCHES[batch_id]["files"] = {}
                            BATCHES[batch_id]["cleanup_files"] = {}
                            BATCHES[batch_id]["total_batch_bytes"] = 0
                        _clear_batch_upload_locks_locked(batch_id)
                        _save_batches_ledger_locked()
            except Exception:
                pass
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


@sync_app.get("/health")
def backend_health():
    return {"status": "ok", "service": "ai-gallery-pc-backend", "protocol_version": PROTOCOL_VERSION,
        "schema_version": SCHEMA_VERSION, "processing_location": "pc_only"}


def _extract_hostname(host_header: str) -> str:
    raw = (host_header or "").strip().lower()
    if not raw:
        return ""
    if raw.startswith("["):
        end = raw.find("]")
        return raw[1:end] if end > 0 else raw
    return raw.split(":")[0]


def verify_dashboard_request(
    request: Request,
    x_dashboard_token: Optional[str] = Header(default=None),
) -> None:
    """Blocks CSRF and DNS-rebinding against the localhost control plane (IPv4 + IPv6 ::1)."""
    host = _extract_hostname(request.headers.get("host") or "")
    allowed_hosts = {"127.0.0.1", "localhost", "::1"}
    if os.environ.get("AI_GALLERY_TEST_MODE") == "1" or "PYTEST_CURRENT_TEST" in os.environ:
        allowed_hosts.add("testserver")
    if host and host not in allowed_hosts:
        raise HTTPException(status_code=403, detail="Dashboard is localhost-only")
    origin = request.headers.get("origin")
    if origin:
        parsed = urllib.parse.urlparse(origin)
        if parsed.hostname not in ("127.0.0.1", "localhost", "::1"):
            raise HTTPException(status_code=403, detail="Invalid cross-origin dashboard request")
    if not x_dashboard_token or not hmac.compare_digest(x_dashboard_token, DASHBOARD_TOKEN):
        raise HTTPException(status_code=403, detail="Missing or invalid dashboard token")


@ui_app.middleware("http")
async def add_dashboard_security_headers(request: Request, call_next):
    csp_nonce = secrets.token_urlsafe(16)
    request.state.csp_nonce = csp_nonce
    response = await call_next(request)
    response.headers["X-Frame-Options"] = "DENY"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["Content-Security-Policy"] = (
        f"default-src 'self'; script-src 'self' 'nonce-{csp_nonce}'; "
        "style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'"
    )
    return response


@ui_app.get("/", response_class=HTMLResponse)
def serve_dashboard(request: Request):
    csp_nonce = getattr(request.state, "csp_nonce", None)
    return HTMLResponse(_render_dashboard_html(csp_nonce=csp_nonce))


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
                "source": b.get("source", "phone"),
            }
            for bid, b in BATCHES.items()
            if b.get("state") != "acked"
        ]
    return {
        "pc_name": PC_NAME,
        "pc_id": PC_ID,
        "lan_ip": get_lan_ip(),
        "sync_port": SYNC_PORT,
        "tls_sha256": TLS_SHA256,
        "hardware": detect_hardware(),
        "models": INSTALLER.refresh_statuses(),
        "available_models": PIPELINE.available_models(),
        "members": MEMBER_STORE.list_members_public(),
        "active_job": dict(ACTIVE_JOB),
        "queue_depth": JOB_QUEUE.qsize(),
        "upload_buffer": _upload_buffer_status(),
        "active_batches": active_batches,
        "processing_location": "pc_only",
        "task_history": PC_STORE.summary(),
        "self_healing": _self_healing_snapshot(),
        "data_directory": str(WORK_DIR),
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
        "host": get_lan_ip(),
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
    models_raw = body.get("models")
    if models_raw is None:
        models_raw = []
    if not isinstance(models_raw, list):
        raise HTTPException(status_code=400, detail="models must be a list")
    return INSTALLER.start_install(models_raw, force=bool(body.get("force", False)))


@ui_app.get("/api/settings")
def api_settings(_: None = Depends(verify_dashboard_request)):
    return _pc_engine().runner.config


@ui_app.get("/api/telemetry")
def api_telemetry(limit: int = 200, _: None = Depends(verify_dashboard_request)):
    return {
        "paths": telemetry_paths(WORK_DIR),
        "vram_free_mib": query_free_vram_mib(),
        "events": get_recent_events(limit=limit, work_dir=WORK_DIR),
    }


@ui_app.post("/api/settings")
async def api_save_settings(request: Request, _: None = Depends(verify_dashboard_request)):
    body = await _read_json_body(request, max_bytes=16_384)
    integer_settings = {"embedding_dimensions": (256, 768), "embedding_batch_size": range(1, 17),
        "embedding_cpu_threads": range(1, 33), "stage_group_items": range(1, 33),
        "image_group_items": range(1, 129), "video_group_items": range(1, 9),
        "caption_num_ctx": (1024, 2048, 4096, 8192), "face_cpu_threads": range(1, 33),
        "ocr_cpu_threads": range(1, 33), "ocr_det_batch_size": range(1, 17),
        "ocr_gpu_threshold": range(1, 501)}
    bool_settings = ("caption_managed", "ocr_mkldnn", "face_track_reuse", "heterogeneous_pipeline")
    float_settings = {"ocr_hi_cascade_thresh": (0.0, 1.0), "ocr_frame_dedup_mae": (0.0, 32.0)}
    allowed = {"caption_backend", "caption_endpoint", "caption_model", "caption_revision",
        "face_weights_revision", "speech_device", "stage_python", "cuda_dll_directories",
        "caption_runtime", "embedding_device", "ocr_text_gate", "ocr_device", "ocr_gpu_python",
        "gpu_co_residency", *bool_settings, *integer_settings, *float_settings}
    simple = {k: v for k, v in body.items()
        if k not in ("stage_python", "cuda_dll_directories", "ocr_gpu_python", *bool_settings, *integer_settings, *float_settings)}
    interpreters = body.get("stage_python", {})
    dll_paths = body.get("cuda_dll_directories", [])
    ocr_gpu_py = body.get("ocr_gpu_python")
    if isinstance(ocr_gpu_py, str) and not ocr_gpu_py.strip():
        ocr_gpu_py = None
        body = {**body, "ocr_gpu_python": None}
    if (set(body) - allowed or any(not isinstance(v, str) or len(v) > 512 for v in simple.values())
            or not isinstance(interpreters, dict) or set(interpreters) - {"prepare", "faces", "captions", "ocr", "speech", "embedding"}
            or any(not isinstance(p, str) or len(p) > 1024 or not Path(p).is_file() for p in interpreters.values())
            or (ocr_gpu_py is not None and (not isinstance(ocr_gpu_py, str) or len(ocr_gpu_py) > 1024 or not Path(ocr_gpu_py).is_file()))
            or not isinstance(dll_paths, list) or len(dll_paths) > 10
            or any(not isinstance(p, str) or len(p) > 1024 or not Path(p).is_dir() for p in dll_paths)
            or any(key in body and not isinstance(body[key], bool) for key in bool_settings)
            or any(key in body and (type(body[key]) is not int or body[key] not in values) for key, values in integer_settings.items())
            or any(key in body and body[key] is not None and (isinstance(body[key], bool) or not isinstance(body[key], (int, float)) or not (lo <= float(body[key]) <= hi)) for key, (lo, hi) in float_settings.items())
            or body.get("speech_device", "cpu") not in ("cpu", "cuda")
            or body.get("embedding_device", "cpu") not in ("cpu", "cuda")
            or body.get("ocr_text_gate", "off") not in ("off", "caption", "qwen_primary")
            or body.get("ocr_device", "auto") not in ("auto", "cpu", "gpu", "cuda")
            or body.get("gpu_co_residency", "auto") not in ("auto", "serial", "pair", "all")
            or body.get("caption_backend", "llamacpp") not in ("llamacpp", "ollama")):
        raise HTTPException(status_code=400, detail="Invalid pipeline settings")
    endpoint = urllib.parse.urlparse(body.get("caption_endpoint", "http://127.0.0.1:8080/v1/chat/completions"))
    if endpoint.scheme != "http" or endpoint.hostname not in ("localhost", "127.0.0.1", "::1"):
        raise HTTPException(status_code=400, detail="Use a local HTTP caption server")
    with BATCHES_LOCK:
        if ACTIVE_JOB.get("batch_id"):
            raise HTTPException(status_code=409, detail="Wait for the current job before changing models")
        _atomic_write_json(WORK_DIR / "pipeline_settings.json", body)
        INSTALLER._ready_marker_path("captions").unlink(missing_ok=True)
    return {"ok": True}


@ui_app.get("/api/libraries/{member_id}")
def api_library(member_id: str, _: None = Depends(verify_dashboard_request)):
    if not MEMBER_STORE.get_by_id(member_id):
        raise HTTPException(status_code=404, detail="Unknown library")
    return {"people": PC_STORE.people_updates(member_id), "tasks": PC_STORE.recent_tasks(member_id), "summary": PC_STORE.summary(member_id)}


@ui_app.get("/api/libraries/{member_id}/search")
def api_pc_search(member_id: str, q: str, _: None = Depends(verify_dashboard_request)):
    return {"items": PC_STORE.search(member_id, q[:1000])}


@ui_app.post("/api/local-jobs")
async def api_local_job(request: Request, _: None = Depends(verify_dashboard_request)):
    """Explicit local test inputs use the same worker, stage history, delta and cleanup as phone uploads."""
    body = await _read_json_body(request)
    member_id = body.get("member_id")
    if not isinstance(member_id, str) or not MEMBER_STORE.get_by_id(member_id):
        raise HTTPException(status_code=400, detail="Select a library")
    paths = body.get("paths")
    if not isinstance(paths, list) or not 1 <= len(paths) <= 100 or any(not isinstance(p, str) for p in paths):
        raise HTTPException(status_code=400, detail="Provide 1–100 explicit photo or video file paths")
    accepted = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".mp4", ".mov", ".mkv", ".avi"}
    inputs, total = [], 0
    for raw in paths:
        path = Path(raw).expanduser().resolve()
        if not path.is_file() or path.suffix.lower() not in accepted:
            raise HTTPException(status_code=400, detail=f"Unsupported or missing media: {path.name}")
        size = path.stat().st_size
        total += size
        if not 0 < size <= min(MAX_FILE_BYTES, UPLOAD_BUFFER_BYTES) or total > min(MAX_BATCH_BYTES, UPLOAD_BUFFER_BYTES):
            raise HTTPException(status_code=413, detail="Local test input exceeds the media budget")
        inputs.append(path)
    batch_id = "local_" + secrets.token_hex(8)
    directory = TEMP_UPLOADS_DIR / member_id / batch_id
    files, media = {}, {}
    with BATCHES_LOCK:
        capacity = buffer_snapshot(BATCHES, UPLOAD_BUFFER_BYTES)
        if total > capacity["available_bytes"]:
            raise HTTPException(status_code=429, headers={"Retry-After": "2"}, detail={"code": "upload_buffer_full", "upload_buffer": capacity})
        if sum(b.get("state") in ("uploading", "queued", "processing", "ready") for b in BATCHES.values()) >= MAX_TOTAL_OPEN_BATCHES:
            raise HTTPException(status_code=429, detail="Finish an active job first")
        BATCHES[batch_id] = {"member_id": member_id, "state": "uploading", "files": {},
            "total_batch_bytes": total, "active_uploads": 1, "source": "local_test",
            "created_at": time.time(), "updated_at": time.time()}
        _save_batches_ledger_locked()
    try:
        directory.mkdir(parents=True)
        for path in inputs:
            file_hash = _sha256_file(path)
            target = directory / (file_hash + ".bin")
            shutil.copyfile(path, target)
            # Detect a source changing between hashing and copying.
            if _sha256_file(target) != file_hash:
                raise HTTPException(status_code=409, detail="A source changed during copying; retry")
            files[file_hash] = {"path": str(target), "bytes_received": target.stat().st_size,
                "total_bytes": target.stat().st_size, "expected_sha256": file_hash,
                "input_kind": "original", "complete": True, "sha256_verified": True}
            media[file_hash] = {"file_hash": file_hash, "media_type": "video" if path.suffix.lower() in {".mp4", ".mov", ".mkv", ".avi"} else "image", "input_kind": "original"}
        with BATCHES_LOCK:
            if sum(b.get("state") in ("uploading", "queued", "processing", "ready") for b in BATCHES.values()) >= MAX_TOTAL_OPEN_BATCHES:
                raise HTTPException(status_code=429, detail="Finish an active job first")
            BATCHES[batch_id] = {"member_id": member_id, "device_id": "local-test", "state": "queued",
                "files": files, "media_meta": media, "media_meta_explicit": True,
                "total_batch_bytes": sum(f["total_bytes"] for f in files.values()), "revoked_hashes": [],
                "created_at": time.time(), "updated_at": time.time(), "source": "local_test"}
            _save_batches_ledger_locked()
    except Exception:
        cleaned, error = _wipe_batch_temp_files(member_id, batch_id)
        with BATCHES_LOCK:
            if cleaned:
                BATCHES.pop(batch_id, None)
            else:
                BATCHES[batch_id].update(state="cleanup_pending", active_uploads=0, cleanup_error=error)
            _save_batches_ledger_locked()
        raise
    JOB_QUEUE.put(batch_id)
    return {"batch_id": batch_id, "state": "queued"}


@ui_app.get("/api/jobs/{batch_id}/result")
def api_local_result(batch_id: str, _: None = Depends(verify_dashboard_request)):
    with BATCHES_LOCK:
        batch = BATCHES.get(batch_id)
        if not batch or batch.get("state") != "ready":
            raise HTTPException(status_code=409, detail="Result is not ready")
        data, digest = _canonical_delta_bytes(batch["result_delta"])
    return Response(data, media_type="application/json", headers={"X-Delta-Sha256": digest,
        "Content-Disposition": 'attachment; filename="pc-result.json"'})


@ui_app.post("/api/jobs/{batch_id}/clear")
def api_clear_local_job(batch_id: str, _: None = Depends(verify_dashboard_request)):
    with BATCHES_LOCK:
        batch = BATCHES.get(batch_id)
        if not batch or batch.get("source") != "local_test" or batch.get("state") not in ("ready", "failed", "cleanup_pending"):
            raise HTTPException(status_code=409, detail="Only completed local test jobs can be cleared here")
        ok, error = _wipe_batch_temp_files(batch["member_id"], batch_id)
        batch.update(state="acked" if ok else "cleanup_pending", cleanup_error=error, updated_at=time.time())
        if ok:
            batch.update(files={}, cleanup_files={}, result_delta=None, total_batch_bytes=0)
        _save_batches_ledger_locked()
    return {"cleaned": ok, "error": error}


# --- HTTPS Phone Sync Endpoints (Strict Token Auth + Per-Member Isolation) ---

_AUTH_FAILURES_LOCK = threading.Lock()
_AUTH_FAILURES_BY_IP: Dict[str, List[float]] = {}


def authenticate_member(
    request: Request,
    authorization: Optional[str] = Header(default=None),
) -> dict:
    client_ip = request.client.host if request.client else "unknown"
    now = time.time()
    with _AUTH_FAILURES_LOCK:
        _prune_rate_limit_map(_AUTH_FAILURES_BY_IP, now, AUTH_WINDOW_SECONDS)
        recent = [t for t in _AUTH_FAILURES_BY_IP.get(client_ip, []) if now - t < AUTH_WINDOW_SECONDS]
        if recent:
            _AUTH_FAILURES_BY_IP[client_ip] = recent
        else:
            _AUTH_FAILURES_BY_IP.pop(client_ip, None)
        if len(recent) >= AUTH_MAX_FAILURES:
            raise HTTPException(status_code=429, detail="Too many failed authentication attempts. Wait 5 minutes.")

    if not authorization or not authorization.startswith("Bearer "):
        with _AUTH_FAILURES_LOCK:
            _AUTH_FAILURES_BY_IP.setdefault(client_ip, []).append(now)
        raise HTTPException(status_code=401, detail="Missing bearer token")
    token = authorization[7:].strip()
    member = MEMBER_STORE.get_by_bearer_token(token)
    if not member:
        with _AUTH_FAILURES_LOCK:
            _AUTH_FAILURES_BY_IP.setdefault(client_ip, []).append(now)
        raise HTTPException(status_code=401, detail="Invalid or revoked family member token")
    with _AUTH_FAILURES_LOCK:
        _AUTH_FAILURES_BY_IP.pop(client_ip, None)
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


def _prune_stale_probe_batches_locked(member_id: Optional[str] = None, exclude_batch_id: Optional[str] = None, max_age_sec: float = 60.0) -> int:
    """Reclaims abandoned empty probe_* uploading stubs so retries never exhaust MAX_OPEN_BATCHES_PER_MEMBER."""
    now = time.time()
    removed = 0
    for bid in list(BATCHES.keys()):
        if bid == exclude_batch_id or not str(bid).startswith("probe_"):
            continue
        b = BATCHES.get(bid)
        if not isinstance(b, dict):
            continue
        if member_id is not None and b.get("member_id") != member_id:
            continue
        if (
            b.get("state") == "uploading"
            and not (b.get("files") or {})
            and int(b.get("active_uploads", 0)) == 0
            and (now - float(b.get("updated_at") or b.get("created_at") or 0.0)) >= max_age_sec
        ):
            BATCHES.pop(bid, None)
            DELTA_BYTES_CACHE.pop(bid, None)
            _clear_batch_upload_locks_locked(bid)
            removed += 1
    if removed:
        _save_batches_ledger_locked()
    return removed


@sync_app.post("/sync/handshake")
async def sync_handshake(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request, max_bytes=16_384)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    if "protocol_version" in body and body["protocol_version"] != PROTOCOL_VERSION:
        raise HTTPException(status_code=409, detail="PC-only result contract requires protocol 3")
    now = time.time()

    with BATCHES_LOCK:
        _prune_stale_probe_batches_locked(member_id=member["member_id"], exclude_batch_id=batch_id)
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
                    "expected_sha256": str(fm.get("expected_sha256", "")),
                    "complete": bool(fm.get("complete", False)),
                    "input_kind": str(fm.get("input_kind", "original")),
                }
                for h, fm in existing.get("files", {}).items()
            }
        else:
            # Cap open batches per member and globally so ledger & memory stay bounded (SYNC-NEW-M3)
            open_states = {"uploading", "queued", "processing", "ready", "cleanup_pending"}
            member_open = sum(
                1 for b in BATCHES.values()
                if b.get("member_id") == member["member_id"] and b.get("state") in open_states
            )
            total_open = sum(1 for b in BATCHES.values() if b.get("state") in open_states)
            if member_open >= MAX_OPEN_BATCHES_PER_MEMBER or total_open >= MAX_TOTAL_OPEN_BATCHES:
                if _prune_stale_probe_batches_locked(member_id=member["member_id"], exclude_batch_id=batch_id, max_age_sec=1.0):
                    member_open = sum(
                        1 for b in BATCHES.values()
                        if b.get("member_id") == member["member_id"] and b.get("state") in open_states
                    )
                    total_open = sum(1 for b in BATCHES.values() if b.get("state") in open_states)
            if member_open >= MAX_OPEN_BATCHES_PER_MEMBER or total_open >= MAX_TOTAL_OPEN_BATCHES:
                raise HTTPException(
                    status_code=429,
                    headers={"Retry-After": "2"},
                    detail="Too many active sync batches. Finish or acknowledge an existing batch first.",
                )
            BATCHES[batch_id] = {
                "member_id": member["member_id"],
                "device_id": str(body.get("device_id", ""))[:64],
                "state": "uploading",
                "progress": 0.0,
                "error": None,
                "files": {},
                "revoked_hashes": [],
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
        "embedding_profile": _embedding_profile(),
        "embedding_model": EMBEDDING_MODEL_ID,
        "embedding_revision": EMBEDDING_MODEL_REVISION,
        "embedding_hub_revision": EMBEDDING_MODEL_HUB_REVISION,
        "embedding_dimensions": int(_pc_engine().runner.config.get("embedding_dimensions", 768)),
        "embedding_normalization": "l2",
        "max_batch_files": MAX_BATCH_FILES,
        "max_batch_bytes": min(MAX_BATCH_BYTES, UPLOAD_BUFFER_BYTES),
        "max_file_bytes": min(MAX_FILE_BYTES, UPLOAD_BUFFER_BYTES),
        "max_chunk_bytes": MAX_CHUNK_BYTES,
        "max_open_batches_per_member": MAX_OPEN_BATCHES_PER_MEMBER,
        "upload_buffer": _upload_buffer_status(),
        "available_models": PIPELINE.available_models(),
        "media_scheduling": {**media_policy(_pc_engine().runner.config),
            "image_batch_bytes": min(256 * 1024 ** 2, UPLOAD_BUFFER_BYTES // 8),
            "video_batch_bytes": min(1024 ** 3, UPLOAD_BUFFER_BYTES // 2)},
        "oversized_media": {"strategy": "lossless_video_segments", "whole_file_reservation": True,
            "segment_input_kind": "original_segment", "reassemble_original_on_pc": False,
            "segment_target_bytes": min(256 * 1024 ** 2, UPLOAD_BUFFER_BYTES // 4),
            "requires_packet_and_decoded_frame_verification": True, "boundary_context_parity": False},
        "batch_id": batch_id,
        "resumed": resumed,
        "state": current_state,
        "error": current_error,
        "file_offsets": file_offsets,
        "library_id": member["member_id"],
        "processing_location": "pc_only",
        "identity_sync": {"identity_version": PC_STORE.identity_version(member["member_id"]),
            "inventory_endpoint": "/sync/identity-state", "phone_owns_people": True,
            "reference_photos_per_person": 15, "reference_target_is_required_minimum": False,
            "metadata_before_media": True, "raw_face_vectors_accepted": False},
        "capabilities": ["stage_history_v1", "people_observations_v1", "identity_decisions_v1", "timestamped_visual_v1", "durable_receipts_v1", "upload_buffer_v1", "pipelined_batches_v1", "media_groups_v1", "video_segments_v1", "identity_state_v1", "observation_identity_v1"],
        "self_healing": _self_healing_snapshot(),
    }


@sync_app.get("/sync/batch-state")
def sync_batch_state(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    with BATCHES_LOCK:
        files_summary = {
            h: {
                "bytes_received": int(fm.get("bytes_received", 0)),
                "total_bytes": int(fm.get("total_bytes", 0)),
                "expected_sha256": str(fm.get("expected_sha256", "")),
                "complete": bool(fm.get("complete", False)),
                "sha256_verified": bool(fm.get("sha256_verified", False)),
                "input_kind": str(fm.get("input_kind", "original")),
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


@sync_app.post("/sync/plan")
async def sync_plan(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request)
    items = _optional_json_list(body, "media_items", "media_items must be a list")
    if len(items) > 20000:
        raise HTTPException(status_code=413, detail="Plan at most 20,000 items per request")
    for item in items:
        if not isinstance(item, dict):
            raise HTTPException(status_code=400, detail="Invalid media item")
        item["file_hash"] = _validate_hash(item.get("file_hash"))
        if item.get("input_kind") == "original_segment":
            from ai_gallery_pc.video_segments import validate_segment
            try:
                validate_segment(item)
            except ValueError as exc:
                raise HTTPException(status_code=400, detail=str(exc))
    return {"library_id": member["member_id"], "items": _pc_engine().plan(member["member_id"], items)}


@sync_app.get("/sync/people")
def sync_people(member: dict = Depends(authenticate_member)):
    return {"library_id": member["member_id"], "people_updates": PC_STORE.people_updates(member["member_id"])}


@sync_app.get("/sync/identity-state")
def sync_identity_state(entity: str = "people", after_id: str = "", limit: int = 200,
        expected_version: Optional[int] = None, member: dict = Depends(authenticate_member)):
    """Page current phone snapshots and authorized PC observations, without signatures."""
    if entity not in ("people", "decisions", "observations") or not 1 <= limit <= 500 or len(after_id) > 128:
        raise HTTPException(status_code=400, detail="Invalid identity inventory page")
    try:
        return PC_STORE.identity_state(member["member_id"], entity, after_id, limit, expected_version)
    except ValueError as exc:
        raise HTTPException(status_code=409, detail={"code": "identity_state_changed", "message": str(exc)})


def _upload_buffer_status():
    with BATCHES_LOCK:
        return buffer_snapshot(BATCHES, UPLOAD_BUFFER_BYTES)


@sync_app.get("/sync/buffer")
def sync_buffer(member: dict = Depends(authenticate_member)):
    """Shared capacity only; never exposes another phone's files, names or batch IDs."""
    return _upload_buffer_status()


@sync_app.post("/sync/identity-decisions")
async def sync_identity_decisions(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request)
    people = _optional_json_list(body, "people_edits", "people_edits must be a list")
    decisions = _optional_json_list(body, "decisions", "decisions must be a list")
    try:
        applied = PC_STORE.apply_edits(member["member_id"], people, decisions)
    except (ValueError, TypeError) as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    return {"ok": True, "applied": applied, "people_updates": PC_STORE.people_updates(member["member_id"])}


@sync_app.post("/sync/upload-drafts")
async def sync_upload_drafts(
    request: Request,
    member: dict = Depends(authenticate_member),
    x_batch_id: str = Header(...),
    x_file_hash: str = Header(...),
    x_byte_offset: int = Header(default=0),
    x_total_bytes: int = Header(default=0),
    x_payload_sha256: str = Header(default=""),
    x_input_kind: str = Header(default="original"),
    x_source_file_hash: str = Header(default=""),
):
    batch = verify_batch_owner(x_batch_id, member)
    clean_hash = _validate_hash(x_file_hash)
    clean_input_kind = str(x_input_kind).strip().lower()
    if clean_input_kind not in ("original", "proxy_720p", "original_segment"):
        raise HTTPException(status_code=400, detail="Invalid X-Input-Kind")
    source_hash = _validate_hash(x_source_file_hash) if clean_input_kind == "original_segment" else None
    expected_sha256 = _validate_sha256(x_payload_sha256, "X-Payload-Sha256") if x_payload_sha256 else clean_hash
    if clean_input_kind in ("original", "original_segment") and expected_sha256 != clean_hash:
        raise HTTPException(status_code=400, detail="Original payload SHA-256 must equal original file_hash")

    if x_byte_offset < 0:
        raise HTTPException(status_code=400, detail="Negative byte offset")
    if x_total_bytes <= 0:
        raise HTTPException(status_code=400, detail="Invalid X-Total-Bytes")
    if x_total_bytes > min(MAX_FILE_BYTES, UPLOAD_BUFFER_BYTES):
        raise HTTPException(status_code=413, detail={"code": "file_exceeds_buffer",
            "max_file_bytes": min(MAX_FILE_BYTES, UPLOAD_BUFFER_BYTES), "retryable": False,
            "action": "split_video_losslessly_or_supply_explicit_analysis_proxy",
            "message": "Network chunks do not reduce the whole-file reservation; upload independently decodable video segments"})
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

    # Disk writes, fsync, hashing and per-file locks must not block the network event loop.
    from starlette.concurrency import run_in_threadpool
    return await run_in_threadpool(_store_upload_chunk, batch, member, x_batch_id, clean_hash,
        clean_input_kind, expected_sha256, x_byte_offset, x_total_bytes, body, source_hash)


def _store_upload_chunk(batch, member, x_batch_id, clean_hash, clean_input_kind,
        expected_sha256, x_byte_offset, x_total_bytes, body, source_hash=None):

    target_dir = _ensure_within_dir(TEMP_UPLOADS_DIR, TEMP_UPLOADS_DIR / member["member_id"] / x_batch_id)
    target_dir.mkdir(parents=True, exist_ok=True)
    target = _ensure_within_dir(target_dir, target_dir / f"{clean_hash}.bin")

    file_lock = _get_upload_file_lock(x_batch_id, clean_hash)
    with file_lock:
        delta_bytes = len(body)
        reserved_delta = 0
        with BATCHES_LOCK:
            if BATCHES.get(x_batch_id) is not batch or not MEMBER_STORE.get_by_id(member["member_id"]):
                raise HTTPException(status_code=409, detail="Batch or pairing was revoked")
            if batch.get("state") != "uploading":
                raise HTTPException(status_code=409, detail=f"Batch is in state '{batch.get('state')}', not uploading")
            if {clean_hash, source_hash} & set(batch.get("revoked_hashes") or []):
                raise HTTPException(status_code=409, detail="File hash was revoked for this batch")

            existing_meta = batch["files"].get(clean_hash)
            if existing_meta is None and len(batch["files"]) >= MAX_BATCH_FILES:
                raise HTTPException(status_code=413, detail="Batch file count limit exceeded")

            current_size = target.stat().st_size if target.exists() else 0
            previous_reservation = file_reservation(existing_meta or {})
            incoming_reservation = max(x_total_bytes, current_size)
            if batch_reservation(batch) - previous_reservation + incoming_reservation > min(MAX_BATCH_BYTES, UPLOAD_BUFFER_BYTES):
                raise HTTPException(status_code=413, detail={"code": "batch_exceeds_buffer", "message": "Split media into smaller batches and trigger each batch as soon as it is uploaded"})
            capacity = buffer_snapshot(BATCHES, UPLOAD_BUFFER_BYTES)
            additional = max(0, incoming_reservation - previous_reservation)
            if additional > capacity["available_bytes"]:
                raise HTTPException(status_code=429, headers={"Retry-After": "2"}, detail={
                    "code": "upload_buffer_full", "message": "Keep draining ready results and acknowledgments while waiting for capacity", "upload_buffer": capacity})
            if additional and shutil.disk_usage(TEMP_UPLOADS_DIR).free < additional + 512 * 1024 ** 2 + capacity["reserved_bytes"] - capacity["received_bytes"]:
                raise HTTPException(status_code=507, headers={"Retry-After": "10"}, detail={"code": "disk_space_low", "message": "Free disk space for media and inference scratch files"})
            if x_byte_offset == 0 and (current_size > 0 or existing_meta is not None):
                # Clean restart from byte 0 (e.g. rebuilt proxy or mismatched resume metadata)
                target.unlink(missing_ok=True)
                batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - current_size)
                batch["files"].pop(clean_hash, None)
                existing_meta = None
                current_size = 0
            elif x_byte_offset > 0:
                if existing_meta is not None:
                    prev_total = int(existing_meta.get("total_bytes", 0))
                    prev_sha = str(existing_meta.get("expected_sha256", "")).lower()
                    prev_kind = str(existing_meta.get("input_kind", "original"))
                    if prev_total != x_total_bytes or (prev_sha and prev_sha != expected_sha256) or prev_kind != clean_input_kind or existing_meta.get("source_file_hash") != source_hash:
                        raise HTTPException(
                            status_code=409,
                            detail="Upload metadata changed mid-file; restart from X-Byte-Offset: 0",
                        )
                if x_byte_offset != current_size:
                    raise HTTPException(
                        status_code=409,
                        detail=f"Chunk offset mismatch: got {x_byte_offset}, expected {current_size}",
                    )

            if int(batch.get("total_batch_bytes", 0)) + delta_bytes > MAX_BATCH_BYTES:
                raise HTTPException(status_code=413, detail="Batch storage quota exceeded")

            prev_total_batch_bytes = int(batch.get("total_batch_bytes", 0))
            batch["total_batch_bytes"] = prev_total_batch_bytes + delta_bytes
            reserved_delta = delta_bytes
            # Reserve the whole file durably on chunk 0 so partial files can finish even if buffer fills.
            is_new_reservation = (x_byte_offset == 0 or existing_meta is None)
            batch["files"][clean_hash] = {"path": str(target), "bytes_received": current_size,
                "total_bytes": x_total_bytes, "expected_sha256": expected_sha256,
                "input_kind": clean_input_kind, "source_file_hash": source_hash, "complete": False, "sha256_verified": False}
            if is_new_reservation:
                try:
                    _save_batches_ledger_locked()
                except Exception:
                    batch["total_batch_bytes"] = prev_total_batch_bytes
                    if existing_meta is not None:
                        batch["files"][clean_hash] = existing_meta
                    else:
                        batch["files"].pop(clean_hash, None)
                    raise
            batch["active_uploads"] = int(batch.get("active_uploads", 0)) + 1

        try:
            mode = "r+b" if target.exists() else "wb"
            new_size = current_size + delta_bytes
            complete = new_size == x_total_bytes
            with target.open(mode) as f:
                f.seek(x_byte_offset)
                f.write(body)
                f.flush()
                if complete:
                    try:
                        os.fsync(f.fileno())
                    except Exception:
                        pass

            sha_verified = False
            actual_sha = ""
            if complete:
                actual_sha = _sha256_file(target)
                sha_verified = hmac.compare_digest(actual_sha, expected_sha256)
        except Exception:
            with BATCHES_LOCK:
                batch["active_uploads"] = max(0, int(batch.get("active_uploads", 1)) - 1)
                actual_size = target.stat().st_size if target.exists() else 0
                batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - reserved_delta + actual_size - current_size)
                if clean_hash in batch.get("files", {}):
                    batch["files"][clean_hash]["bytes_received"] = actual_size
                _sweep_batch_cleanup_files_locked(batch)
                _save_batches_ledger_locked()
            raise

        with BATCHES_LOCK:
            batch["active_uploads"] = max(0, int(batch.get("active_uploads", 1)) - 1)
            if batch.get("state") != "uploading" or ({clean_hash, source_hash} & set(batch.get("revoked_hashes") or [])):
                _discard_upload_locked(batch, clean_hash, target, new_size)
                _sweep_batch_cleanup_files_locked(batch)
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
                raise HTTPException(status_code=409, detail="Batch upload aborted or file revoked during transfer")

            if complete and not sha_verified:
                _discard_upload_locked(batch, clean_hash, target, new_size)
                _sweep_batch_cleanup_files_locked(batch)
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
                raise HTTPException(status_code=422, detail="Uploaded file SHA-256 mismatch")

            batch["files"][clean_hash] = {
                "path": str(target),
                "bytes_received": new_size,
                "total_bytes": x_total_bytes,
                "expected_sha256": expected_sha256,
                "input_kind": clean_input_kind,
                "source_file_hash": source_hash,
                "complete": complete,
                "sha256_verified": sha_verified,
            }
            swept_cleanup = _sweep_batch_cleanup_files_locked(batch)
            batch["updated_at"] = time.time()
            if complete or is_new_reservation or swept_cleanup:
                _save_batches_ledger_locked()

    return {
        "ok": True,
        "bytes_received": new_size,
        "total_bytes": x_total_bytes,
        "input_kind": clean_input_kind,
        "complete": complete,
        "sha256_verified": sha_verified,
        "upload_buffer": _upload_buffer_status(),
    }


def _discard_upload_locked(batch, file_hash, target, received):
    meta = batch.get("files", {}).pop(file_hash, None) or batch.get("cleanup_files", {}).get(file_hash, {})
    meta.update(path=str(target), bytes_received=received)
    try:
        target.unlink(missing_ok=True)
    except OSError:
        batch.setdefault("cleanup_files", {})[file_hash] = meta
    else:
        batch.get("cleanup_files", {}).pop(file_hash, None)
        batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - received)


def _sweep_batch_cleanup_files_locked(batch: dict) -> int:
    """Reclaim deferred revoked upload files as soon as no upload write is in flight."""
    if int(batch.get("active_uploads", 0)) > 0:
        return 0
    cleanup_map = batch.get("cleanup_files")
    if not isinstance(cleanup_map, dict) or not cleanup_map:
        return 0
    swept = 0
    for fhash, fmeta in list(cleanup_map.items()):
        raw_path = fmeta.get("path") if isinstance(fmeta, dict) else None
        unlinked = True
        if raw_path:
            try:
                _ensure_within_dir(TEMP_UPLOADS_DIR, Path(raw_path)).unlink(missing_ok=True)
            except Exception:
                unlinked = False
        if unlinked:
            cleanup_map.pop(fhash, None)
            received = int(fmeta.get("bytes_received", 0)) if isinstance(fmeta, dict) else 0
            batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - received)
            swept += 1
    return swept


def _revoke_hashes_from_batch_locked(batch: dict, hashes: List[str]) -> int:
    revoked_set = set(batch.get("revoked_hashes") or [])
    removed_count = 0
    for raw_h in hashes:
        if not isinstance(raw_h, str) or not raw_h.strip():
            continue
        rhash = _validate_hash(raw_h.strip())
        revoked_set.add(rhash)
        rmeta = batch.get("files", {}).pop(rhash, None)
        if rmeta:
            removed_count += 1
            # An admitted write owns the path until it finishes. Its finalizer
            # checks revocation and removes the bytes before releasing capacity.
            deleted = not batch.get("active_uploads")
            if rmeta.get("path"):
                try:
                    p = _ensure_within_dir(TEMP_UPLOADS_DIR, Path(rmeta["path"]))
                    if deleted:
                        p.unlink(missing_ok=True)
                except Exception:
                    deleted = False
            if deleted:
                batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - int(rmeta.get("bytes_received", 0)))
            else:
                batch.setdefault("cleanup_files", {})[rhash] = rmeta
        if isinstance(batch.get("media_meta"), dict):
            batch["media_meta"].pop(rhash, None)
    batch["revoked_hashes"] = sorted(revoked_set)
    PC_STORE.revoke(batch["member_id"], revoked_set)
    # If delta was already produced (state == 'ready'), strip revoked items & refresh delta SHA-256
    delta = batch.get("result_delta")
    if isinstance(delta, dict) and isinstance(delta.get("items"), list):
        orig_len = len(delta["items"])
        delta["items"] = [it for it in delta["items"] if str(it.get("file_hash", "")).lower() not in revoked_set]
        delta["people_updates"] = PC_STORE.people_updates(batch["member_id"], {it["file_hash"] for it in delta["items"]})
        if len(delta["items"]) != orig_len:
            new_raw, new_digest = _canonical_delta_bytes(delta)
            batch["delta_sha256"] = new_digest
            for bid_key, b_val in BATCHES.items():
                if b_val is batch:
                    DELTA_BYTES_CACHE[bid_key] = (new_digest, new_raw)
                    break
    return removed_count


def _revoke_library_hashes_locked(member_id: str, hashes):
    # Exclusions & external deletions apply across the paired library and every active batch.
    clean_hashes = {_validate_hash(h.strip()) for h in hashes if isinstance(h, str) and h.strip()}
    if not clean_hashes:
        return 0
    expanded = clean_hashes | PC_STORE.source_segments(member_id, clean_hashes)
    for other in BATCHES.values():
        if other.get("member_id") != member_id:
            continue
        expanded.update(h for h, meta in other.get("files", {}).items() if meta.get("source_file_hash") in clean_hashes)
        expanded.update(h for h, meta in other.get("media_meta", {}).items()
            if isinstance(meta.get("video_segment"), dict) and meta["video_segment"].get("source_file_hash") in clean_hashes)
    PC_STORE.revoke(member_id, expanded)
    removed = 0
    for other in BATCHES.values():
        if other.get("member_id") == member_id:
            removed += _revoke_hashes_from_batch_locked(other, expanded)
    return max(removed, len(expanded))


def _revoke_library_items_locked(batch, hashes):
    return _revoke_library_hashes_locked(batch["member_id"], hashes)


@sync_app.post("/sync/revoke-items")
async def sync_revoke_items(request: Request, member: dict = Depends(authenticate_member)):
    """Immediately shreds revoked/deleted media across the paired library and any active batches (batch_id optional)."""
    body = await _read_json_body(request, max_bytes=MAX_JSON_BODY_BYTES)
    raw_batch_id = str(body.get("batch_id") or "").strip()
    hashes_raw = body.get("file_hashes")
    if hashes_raw is None:
        hashes_raw = []
    if not isinstance(hashes_raw, list):
        raise HTTPException(status_code=400, detail="file_hashes must be a list")

    batch = None
    if raw_batch_id:
        _validate_id(raw_batch_id, "batch_id")
        with BATCHES_LOCK:
            existing = BATCHES.get(raw_batch_id)
            if existing is not None:
                if existing["member_id"] != member["member_id"]:
                    raise HTTPException(status_code=403, detail="Batch belongs to a different family profile")
                batch = existing

    with BATCHES_LOCK:
        removed = _revoke_library_hashes_locked(member["member_id"], hashes_raw)
        now = time.time()
        if batch is not None:
            batch["updated_at"] = now
        _save_batches_ledger_locked()
    return {"ok": True, "batch_id": raw_batch_id or None, "revoked_count": removed}


@sync_app.post("/sync/upload-edits")
async def sync_upload_edits(request: Request, member: dict = Depends(authenticate_member)):
    """Receives bounded edit pages (people, notes, face corrections) so large libraries never hit 4 MiB JSON limits."""
    body = await _read_json_body(request, max_bytes=MAX_JSON_BODY_BYTES)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    raw_page_index = body.get("page_index", 0)
    raw_page_total = body.get("page_total", 1)
    if isinstance(raw_page_index, bool) or isinstance(raw_page_total, bool):
        raise HTTPException(status_code=400, detail="Invalid edit page bounds")
    try:
        page_index = int(raw_page_index)
        page_total = int(raw_page_total)
    except (TypeError, ValueError):
        raise HTTPException(status_code=400, detail="Invalid edit page bounds")
    if page_total < 1 or page_index < 0 or page_index >= page_total or page_total > 10_000:
        raise HTTPException(status_code=400, detail="Invalid edit page bounds")
    batch = verify_batch_owner(batch_id, member)

    people_edits = _optional_json_list(body, "people_edits", "Edit collections must be lists")
    note_edits = _optional_json_list(body, "note_edits", "Edit collections must be lists")
    correction_edits = _optional_json_list(body, "correction_edits", "Edit collections must be lists")

    member_dir = _ensure_within_dir(PROFILES_DIR, PROFILES_DIR / member["member_id"])
    staged_dir = _ensure_within_dir(member_dir, member_dir / f"staged_edits_{batch_id}")
    staged_dir.mkdir(parents=True, exist_ok=True)
    page_file = _ensure_within_dir(staged_dir, staged_dir / f"page_{page_index:05d}.json")

    with BATCHES_LOCK:
        if batch.get("state") != "uploading":
            raise HTTPException(status_code=409, detail=f"Batch is in state '{batch.get('state')}', not uploading")
        if page_index == 0:
            for old_pf in staged_dir.glob("page_*.json"):
                try:
                    old_pf.unlink(missing_ok=True)
                except Exception:
                    pass
            batch["staged_edit_pages"] = 0
        _atomic_write_json(
            page_file,
            {
                "people_edits": people_edits,
                "note_edits": note_edits,
                "correction_edits": correction_edits,
            },
        )
        batch["staged_edit_pages"] = max(int(batch.get("staged_edit_pages", 0)), page_index + 1)
        batch["updated_at"] = time.time()
        _save_batches_ledger_locked()

    return {"ok": True, "page_index": page_index, "page_total": page_total}


@sync_app.post("/sync/trigger-upgrade")
async def sync_trigger_upgrade(request: Request, member: dict = Depends(authenticate_member)):
    body = await _read_json_body(request, max_bytes=MAX_JSON_BODY_BYTES)
    batch_id = _validate_id(str(body.get("batch_id", "")), "batch_id")
    batch = verify_batch_owner(batch_id, member)

    revoked_raw = _optional_json_list(body, "revoked_file_hashes", "Batch metadata arrays must be JSON lists")
    people_body = _optional_json_list(body, "people_edits", "Batch metadata arrays must be JSON lists")
    notes_body = _optional_json_list(body, "note_edits", "Batch metadata arrays must be JSON lists")
    corrections_body = _optional_json_list(body, "correction_edits", "Batch metadata arrays must be JSON lists")
    media_items_body = _optional_json_list(body, "media_items", "Batch metadata arrays must be JSON lists")

    with BATCHES_LOCK:
        if batch["state"] == "acked":
            return {"ok": True, "state": batch["state"], "queue_depth": JOB_QUEUE.qsize()}
        if batch["state"] in ("failed", "cleanup_pending"):
            raise HTTPException(status_code=409, detail=f"Cannot trigger upgrade for batch in state '{batch['state']}'")

        # Immediately shred any uploaded files revoked by mid-sync album exclusion (even if queued/processing/ready)!
        revoked_removed = _revoke_library_items_locked(batch, revoked_raw) if revoked_raw else 0
        if batch["state"] in ("queued", "processing", "ready"):
            if revoked_removed or revoked_raw:
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
            return {"ok": True, "state": batch["state"], "queue_depth": JOB_QUEUE.qsize()}

        if int(batch.get("active_uploads", 0)) > 0:
            if revoked_removed or revoked_raw:
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
            raise HTTPException(status_code=409, detail="File upload still in progress; retry trigger-upgrade")
        _sweep_batch_cleanup_files_locked(batch)

        revoked_hashes = set(batch.get("revoked_hashes") or [])
        has_explicit_media_items = "media_items" in body and body.get("media_items") is not None
        built_meta = {
            _validate_hash(m["file_hash"]): m
            for m in media_items_body
            if isinstance(m, dict) and m.get("file_hash") is not None and _validate_hash(m["file_hash"]) not in revoked_hashes
        }
        if any(fm.get("input_kind") == "original_segment" and h not in built_meta
                for h, fm in batch.get("files", {}).items()) and not has_explicit_media_items:
            raise HTTPException(status_code=400, detail="Video segments require an explicit media_items manifest and source timeline")
        pruned_orphans = False
        for meta in built_meta.values():
            if meta.get("media_type", "image") not in ("image", "video") or meta.get("input_kind", "original") not in ("original", "proxy_720p", "original_segment"):
                raise HTTPException(status_code=400, detail="Invalid media_type or input_kind")
            if meta.get("input_kind") == "original_segment":
                from ai_gallery_pc.video_segments import validate_segment
                try:
                    validate_segment(meta)
                except ValueError as exc:
                    raise HTTPException(status_code=400, detail=str(exc))
            uploaded = batch.get("files", {}).get(meta["file_hash"])
            if uploaded and uploaded.get("input_kind", "original") != meta.get("input_kind", "original"):
                raise HTTPException(status_code=409, detail="Manifest input_kind differs from verified upload")
            if uploaded and meta.get("input_kind") == "original_segment" and uploaded.get("source_file_hash") != meta["video_segment"]["source_file_hash"]:
                raise HTTPException(status_code=409, detail="Manifest source differs from verified segment upload")
        cached_inputs = [m for h, m in built_meta.items() if h not in batch.get("files", {})]
        if cached_inputs:
            plans = _pc_engine().plan(member["member_id"], cached_inputs)
            if any(p["needs_upload"] for p in plans):
                raise HTTPException(status_code=409, detail="Media manifest includes missing PC stages without verified uploads")
            directory = TEMP_UPLOADS_DIR / member["member_id"] / batch_id
            directory.mkdir(parents=True, exist_ok=True)
            for meta in cached_inputs:
                batch["files"][meta["file_hash"]] = {"path": str(directory / (meta["file_hash"] + ".bin")),
                    "input_kind": meta.get("input_kind", "original"), "complete": True, "sha256_verified": True,
                    "bytes_received": 0, "total_bytes": 0, "cache_only": True}
        if has_explicit_media_items:
            orphan_hashes = [h for h in list(batch.get("files", {}).keys()) if h not in built_meta]
            for oh in orphan_hashes:
                ometa = batch["files"].pop(oh, None)
                if ometa:
                    pruned_orphans = True
                    batch["total_batch_bytes"] = max(0, int(batch.get("total_batch_bytes", 0)) - int(ometa.get("bytes_received", 0)))
                    if ometa.get("path"):
                        try:
                            _ensure_within_dir(TEMP_UPLOADS_DIR, Path(ometa["path"])).unlink(missing_ok=True)
                        except Exception:
                            batch.setdefault("cleanup_files", {})[oh] = ometa
                            batch["total_batch_bytes"] += int(ometa.get("bytes_received", 0))

        incomplete = [
            h for h, fm in batch.get("files", {}).items()
            if not fm.get("complete") or not fm.get("sha256_verified")
        ]
        if incomplete:
            if revoked_removed or revoked_raw or pruned_orphans:
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
            raise HTTPException(
                status_code=409,
                detail=f"Cannot start processing: {len(incomplete)} file(s) incomplete or unverified",
            )

        member_dir = _ensure_within_dir(PROFILES_DIR, PROFILES_DIR / member["member_id"])
        member_dir.mkdir(parents=True, exist_ok=True)
        merged_people: list = []
        merged_notes: list = []
        merged_corrections: list = []
        staged_dir = _ensure_within_dir(member_dir, member_dir / f"staged_edits_{batch_id}")
        if staged_dir.exists() and staged_dir.is_dir():
            for pf in sorted(staged_dir.glob("page_*.json")):
                try:
                    pdata = json.loads(pf.read_text(encoding="utf-8"))
                    merged_people.extend(pdata.get("people_edits") or [])
                    merged_notes.extend(pdata.get("note_edits") or [])
                    merged_corrections.extend(pdata.get("correction_edits") or [])
                except Exception:
                    pass
        merged_people.extend(people_body)
        merged_notes.extend(notes_body)
        merged_corrections.extend(corrections_body)

        try:
            PC_STORE.apply_edits(member["member_id"], merged_people, merged_corrections, merged_notes)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

        if staged_dir.exists() and staged_dir.is_dir():
            shutil.rmtree(staged_dir, ignore_errors=True)

        _atomic_write_json(
            member_dir / "latest_edits.json",
            {
                "people_edits": merged_people,
                "note_edits": merged_notes,
                "correction_edits": merged_corrections,
                "updated_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            },
        )
        batch["media_meta"] = built_meta
        batch["media_meta_explicit"] = has_explicit_media_items
        batch["state"] = "queued"
        batch["updated_at"] = time.time()
        _save_batches_ledger_locked()
    emit_event(
        "batch_queued",
        work_dir=WORK_DIR,
        batch_id=batch_id,
        member_id=member["member_id"],
        files_count=len(batch.get("files", {})),
        queue_depth=JOB_QUEUE.qsize() + 1,
    )
    JOB_QUEUE.put(batch_id)
    return {"ok": True, "state": "queued", "queue_depth": JOB_QUEUE.qsize()}


@sync_app.get("/sync/status")
def sync_status(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    with BATCHES_LOCK:
        return {
            "batch_id": batch_id,
            "state": batch["state"],
            "progress": batch.get("progress", 0.0),
            "current_stage": batch.get("current_stage"),
            "completed_items": batch.get("completed_items", 0),
            "total_items": batch.get("total_items", len(batch.get("files", {}))),
            "stage_progress": batch.get("stage_progress"),
            "error": batch.get("error"),
            "delta_sha256": batch.get("delta_sha256") if batch.get("state") in ("ready", "cleanup_pending") else None,
            "active_member": ACTIVE_JOB["member_name"],
            "queue_depth": JOB_QUEUE.qsize(),
        }


@sync_app.get("/sync/pull-delta")
def sync_pull_delta(batch_id: str, member: dict = Depends(authenticate_member)):
    batch = verify_batch_owner(batch_id, member)
    with BATCHES_LOCK:
        if batch["state"] == "failed":
            raise HTTPException(status_code=500, detail=batch.get("error") or "Batch processing failed")
        if batch["state"] != "ready" or batch.get("result_delta") is None:
            raise HTTPException(status_code=409, detail=f"Batch not ready (state={batch['state']})")
        expected_digest = (batch.get("delta_sha256") or "").lower()
        cached = DELTA_BYTES_CACHE.get(batch_id)
        if cached is not None and cached[0] == expected_digest:
            digest, raw_bytes = cached
        else:
            raw_bytes, digest = _canonical_delta_bytes(batch["result_delta"])
            DELTA_BYTES_CACHE[batch_id] = (digest, raw_bytes)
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
        # and require state in ('ready', 'cleanup_pending') + non-empty exact delta_sha256 for cleanup!
        if batch.get("state") == "acked":
            acked_digest = (batch.get("acked_digest") or batch.get("delta_sha256") or "").lower()
            if submitted_digest and acked_digest and not hmac.compare_digest(submitted_digest, acked_digest):
                raise HTTPException(status_code=409, detail="Delta digest mismatch on repeated ack")
            return {"ok": True, "cleaned": True, "cleanup_pending": False, "already_acked": True}
        is_empty_uploading = (
            batch.get("state") == "uploading"
            and not submitted_digest
            and not (batch.get("files") or {})
            and not (batch.get("cleanup_files") or {})
            and int(batch.get("active_uploads", 0)) == 0
        )
        is_explicit_cancel = (
            batch.get("state") == "uploading"
            and not submitted_digest
            and bool(body.get("cancel", False))
            and int(batch.get("active_uploads", 0)) == 0
        )
        if is_empty_uploading or is_explicit_cancel:
            cleaned, clean_err = _wipe_batch_temp_files(member["member_id"], batch_id)
            _wipe_batch_staged_edits(member["member_id"], batch_id)
            if not cleaned:
                batch["state"] = "cleanup_pending"
                batch["error"] = batch.get("error") or "Cancelled by client"
                batch["cleanup_error"] = clean_err
                batch["updated_at"] = time.time()
                _save_batches_ledger_locked()
                return {
                    "ok": False,
                    "cleaned": False,
                    "cleanup_pending": True,
                    "already_acked": False,
                    "error": clean_err or "Temporary upload directory could not be removed yet",
                }
            BATCHES.pop(batch_id, None)
            DELTA_BYTES_CACHE.pop(batch_id, None)
            _clear_batch_upload_locks_locked(batch_id)
            _save_batches_ledger_locked()
            return {"ok": True, "cleaned": True, "cleanup_pending": False, "already_acked": False}
        if batch.get("state") not in ("ready", "cleanup_pending"):
            raise HTTPException(
                status_code=409,
                detail=f"Cannot acknowledge batch in state '{batch.get('state')}' (must be 'ready')",
            )
        expected_digest = (batch.get("delta_sha256") or "").lower()
        if not expected_digest or not submitted_digest or not hmac.compare_digest(submitted_digest, expected_digest):
            raise HTTPException(status_code=409, detail="Missing or mismatched delta_sha256 on ack")

        # Durable acknowledgment precedes deletion; a Windows lock leaves a retryable cleanup receipt.
        PC_STORE.record_receipt(member["member_id"], batch_id, expected_digest)

        cleaned, clean_err = _wipe_batch_temp_files(member["member_id"], batch_id)
        _wipe_batch_staged_edits(member["member_id"], batch_id)
        now = time.time()
        if not cleaned:
            # NEVER claim cleaned: True when temp files still exist on disk (e.g. Windows file lock)!
            batch["state"] = "cleanup_pending"
            batch["cleanup_error"] = clean_err
            batch["updated_at"] = now
            _save_batches_ledger_locked()
            return {
                "ok": False,
                "cleaned": False,
                "cleanup_pending": True,
                "already_acked": False,
                "error": clean_err or "Temporary upload directory could not be removed yet",
            }

        batch["state"] = "acked"
        batch["acked_digest"] = expected_digest
        batch["result_delta"] = None
        DELTA_BYTES_CACHE.pop(batch_id, None)
        batch["files"] = {}
        batch["cleanup_files"] = {}
        batch["total_batch_bytes"] = 0
        batch["cleanup_error"] = None
        batch["acked_at"] = now
        batch["updated_at"] = now
        _clear_batch_upload_locks_locked(batch_id)
        _save_batches_ledger_locked()

        PC_STORE.record_receipt(member["member_id"], batch_id, expected_digest, cleaned=True)
        emit_event(
            "batch_acked",
            work_dir=WORK_DIR,
            batch_id=batch_id,
            member_id=member["member_id"],
            digest=expected_digest[:12],
        )

    return {"ok": True, "cleaned": True, "cleanup_pending": False, "already_acked": False}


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
                b"profile": _embedding_profile().encode(),
            },
        )
        zc.register_service(info)
        return zc
    except Exception:
        return None


def main() -> None:
    import argparse
    parser = argparse.ArgumentParser(description="AI Gallery PC processing backend")
    parser.add_argument("--dashboard", action="store_true", help="Open the existing optional pairing/admin dashboard")
    parser.add_argument("--check", action="store_true", help="Print backend diagnostics and exit")
    args = parser.parse_args()
    if args.check:
        db_check = PC_STORE.check_and_repair_database()
        print(json.dumps({"service": "ai-gallery-pc-backend", "protocol_version": PROTOCOL_VERSION,
            "data_directory": str(WORK_DIR), "hardware": detect_hardware(), "task_history": PC_STORE.summary(),
            "self_healing": {**_self_healing_snapshot(), **db_check},
            "stage_worker_bundled": Path(__file__).with_name("stage_worker.py").exists()}, indent=2))
        return
    _atomic_write_json(WORK_DIR / "admin_credentials.json", {"url": f"http://127.0.0.1:{UI_PORT}", "token": DASHBOARD_TOKEN})
    try:
        os.chmod(WORK_DIR / "admin_credentials.json", 0o600)
    except OSError:
        pass
    db_check = PC_STORE.check_and_repair_database()
    SELF_HEAL_STATS["db_health"] = db_check.get("db_health", "ok")
    SELF_HEAL_STATS["wal_checkpointed"] = bool(db_check.get("wal_checkpointed", False))
    SELF_HEAL_STATS["recovered_tasks"] += int(PC_STORE.recover_interrupted_tasks() or 0)
    threading.Thread(target=family_worker_loop, daemon=True).start()
    threading.Thread(target=_reaper_loop, daemon=True).start()
    SELF_HEAL_STATS["reaped_batches"] += int(reap_expired_batches() or 0)
    SELF_HEAL_STATS["last_reap_at"] = time.time()
    zc = register_mdns()

    def _run_ui() -> None:
        uvicorn.run(ui_app, host="127.0.0.1", port=UI_PORT, log_level="warning")

    threading.Thread(target=_run_ui, daemon=True).start()

    url = f"http://127.0.0.1:{UI_PORT}"
    print("=" * 68)
    print("  AI Gallery — PC processing backend is RUNNING")
    print(f"  Web Dashboard : {url}  (localhost-only)")
    print(f"  LAN Sync API  : https://{LAN_IP}:{SYNC_PORT}")
    print(f"  PC Identity   : {PC_NAME} ({PC_ID})")
    print(f"  TLS SHA-256   : {TLS_SHA256[:16]}...{TLS_SHA256[-8:]}")
    print("  Open the Web Dashboard above to reveal one-time QR/PIN pairing codes.")
    print("=" * 68)
    if args.dashboard:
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
        with PIPELINE._ext_worker_lock:
            PIPELINE._kill_external_worker_locked()
        if zc:
            zc.close()


if __name__ == "__main__":
    main()
