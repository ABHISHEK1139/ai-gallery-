"""Structured JSONL + rotating human-readable telemetry logger for AI Gallery PC."""
from __future__ import annotations

import json
import os
import threading
import time
from collections import deque
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional

_LOCK = threading.Lock()
_CONFIGURED_DIR: Optional[Path] = None
_CONFIGURED_ENV: Optional[str] = None
_JSONL_PATH: Optional[Path] = None
_TEXT_LOG_PATH: Optional[Path] = None
_MAX_BYTES = 10 * 1024 * 1024  # 10 MiB per rotating file
_BACKUP_COUNT = 5


def _default_work_dir() -> Path:
    env_dir = os.environ.get("AI_GALLERY_DATA_DIR", "").strip()
    if env_dir:
        return Path(env_dir)
    return Path.home() / ".ai_gallery_pc_standalone"


def _rotate_file_if_needed_locked(path: Path) -> None:
    try:
        if not path.exists() or path.stat().st_size < _MAX_BYTES:
            return
        oldest = path.with_name(f"{path.name}.{_BACKUP_COUNT}")
        if oldest.exists():
            oldest.unlink(missing_ok=True)
        for idx in range(_BACKUP_COUNT - 1, 0, -1):
            src = path.with_name(f"{path.name}.{idx}")
            if src.exists():
                src.replace(path.with_name(f"{path.name}.{idx + 1}"))
        path.replace(path.with_name(f"{path.name}.1"))
    except Exception:
        pass


def configure_telemetry(work_dir: Optional[Path | str] = None) -> Path:
    """Initializes or re-targets structured JSONL + rotating log paths under `<work_dir>/logs/`."""
    global _CONFIGURED_DIR, _CONFIGURED_ENV, _JSONL_PATH, _TEXT_LOG_PATH
    with _LOCK:
        env_dir = os.environ.get("AI_GALLERY_DATA_DIR", "").strip()
        if work_dir is None:
            if _CONFIGURED_DIR is not None and (_CONFIGURED_ENV == env_dir or not env_dir):
                return _CONFIGURED_DIR / "logs"
            target_root = Path(env_dir) if env_dir else (_CONFIGURED_DIR or _default_work_dir())
        else:
            target_root = Path(work_dir)
        logs_dir = target_root / "logs"
        if _CONFIGURED_DIR == target_root and _JSONL_PATH is not None and _TEXT_LOG_PATH is not None:
            _CONFIGURED_ENV = env_dir
            return logs_dir
        try:
            logs_dir.mkdir(parents=True, exist_ok=True)
            _CONFIGURED_DIR = target_root
            _CONFIGURED_ENV = env_dir
            _JSONL_PATH = logs_dir / "pipeline_telemetry.jsonl"
            _TEXT_LOG_PATH = logs_dir / "pipeline.log"
        except Exception:
            pass
    return logs_dir


def telemetry_paths(work_dir: Optional[Path | str] = None) -> dict[str, str]:
    configure_telemetry(work_dir)
    return {
        "logs_dir": str((_CONFIGURED_DIR or _default_work_dir()) / "logs"),
        "jsonl": str(_JSONL_PATH) if _JSONL_PATH else "",
        "text_log": str(_TEXT_LOG_PATH) if _TEXT_LOG_PATH else "",
    }


def _json_safe(val: Any) -> Any:
    if val is None or isinstance(val, (bool, int, float, str)):
        return val
    if isinstance(val, Path):
        return str(val)
    if isinstance(val, dict):
        return {str(k): _json_safe(v) for k, v in val.items()}
    if isinstance(val, (list, tuple)):
        return [_json_safe(v) for v in val]
    return str(val)


def emit_event(event: str, level: str = "INFO", work_dir: Optional[Path | str] = None, **fields: Any) -> None:
    """Appends one structured JSONL telemetry record and one formatted human-readable line without holding open handles."""
    try:
        configure_telemetry(work_dir)
        ts_utc = datetime.now(timezone.utc).isoformat(timespec="milliseconds")
        record = {
            "ts_utc": ts_utc,
            "monotonic_sec": round(time.monotonic(), 4),
            "thread": threading.current_thread().name,
            "pid": os.getpid(),
            "event": str(event),
            **{k: _json_safe(v) for k, v in fields.items()},
        }
        line = json.dumps(record, ensure_ascii=False, separators=(",", ":"))
        kv_summary = " ".join(
            f"{k}={v}" for k, v in record.items()
            if k not in ("ts_utc", "monotonic_sec", "thread", "pid", "event") and v is not None
        )
        lvl = str(level).upper()
        text_msg = f"{ts_utc} | {lvl} | {event} | thread={record['thread']}" + (f" | {kv_summary}" if kv_summary else "")

        with _LOCK:
            if _JSONL_PATH is not None:
                _JSONL_PATH.parent.mkdir(parents=True, exist_ok=True)
                _rotate_file_if_needed_locked(_JSONL_PATH)
                with _JSONL_PATH.open("a", encoding="utf-8") as fh:
                    fh.write(line + "\n")
            if _TEXT_LOG_PATH is not None:
                _TEXT_LOG_PATH.parent.mkdir(parents=True, exist_ok=True)
                _rotate_file_if_needed_locked(_TEXT_LOG_PATH)
                with _TEXT_LOG_PATH.open("a", encoding="utf-8") as fh:
                    fh.write(text_msg + "\n")
    except Exception:
        # Telemetry must never fail or crash the pipeline.
        pass


def get_recent_events(limit: int = 200, work_dir: Optional[Path | str] = None) -> list[dict[str, Any]]:
    """Returns up to `limit` most recent JSONL telemetry events cleanly."""
    configure_telemetry(work_dir)
    path = _JSONL_PATH
    if path is None or not path.exists():
        return []
    bounded = max(1, min(int(limit), 2000))
    rows: deque[str] = deque(maxlen=bounded)
    try:
        with _LOCK:
            with path.open("r", encoding="utf-8", errors="replace") as fh:
                for raw in fh:
                    s = raw.strip()
                    if s:
                        rows.append(s)
    except Exception:
        return []
    out = []
    for raw in rows:
        try:
            out.append(json.loads(raw))
        except Exception:
            continue
    return out
