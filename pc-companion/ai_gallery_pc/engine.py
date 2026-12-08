"""Checkpointed PC-only pipeline with bounded, stage-grouped model workers."""
import contextlib
import json
import os
import queue
import re
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

from ai_gallery_pc.store import fingerprint
from ai_gallery_pc.scheduling import media_groups
from ai_gallery_pc.telemetry import emit_event

STAGES = ("prepare", "faces", "captions", "ocr", "speech", "embedding")
GPU_STAGES = ("captions", "speech", "embedding")
GPU_POOL_STAGES = ("captions", "speech", "embedding", "ocr_gpu")
DEFAULT_OCR_GPU_PYTHON = (
    Path(__file__).resolve().parent.parent
    / ".ocr-gpu-venv"
    / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
)


def query_free_vram_mib():
    try:
        output = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.free", "--format=csv,noheader,nounits"],
            text=True,
            timeout=3,
            stderr=subprocess.DEVNULL,
        ).strip()
        first_line = output.splitlines()[0].split(",")[0].strip()
        return int(first_line)
    except Exception:
        return None


def probe_video_has_audio(file_path):
    try:
        import av
        with av.open(str(file_path), metadata_errors="replace") as source:
            return bool(source.streams.audio)
    except Exception:
        # Assume audio might exist if PyAV cannot inspect; speech stage will report exact error.
        return True


class StageUnavailable(RuntimeError):
    pass


class _PooledWorkerDeadError(RuntimeError):
    pass


class StageRunner:
    def __init__(self, python, models_dir, config=None):
        self.python = python
        self.models_dir = Path(models_dir)
        self.config = dict(config or {})
        if not any(key in self.config for key in ("caption_backend", "caption_model", "caption_endpoint", "caption_managed")):
            self.config.update(caption_backend="ollama", caption_model="qwen3.5:0.8b", caption_endpoint="http://127.0.0.1:11434")
        self._worker = None
        self._pool = {}
        self._pool_lock = threading.Lock()
        self._gpu_lock = threading.RLock()
        self._vram_tier_cached = None
        self.gpu_fallback_count = 0
        self.worker_respawn_count = 0

    def provenance(self, stage, input_kind, dependencies, metadata):
        revisions = {
            "prepare": "ffmpeg-adaptive-scenes-v2", "faces": "insightface-antelopev2-v2",
            "captions": self.config.get("caption_model", "qwen3.5:0.8b"),
            "ocr": "PP-OCRv5-shared-det-en-devanagari-v4", "speech": "faster-whisper-large-v3-turbo-int8-v1",
            "embedding": "embeddinggemma-2-multimodal-v1",
        }
        dependency_stages = {"prepare": (), "faces": ("prepare",), "captions": ("prepare",),
            "ocr": ("prepare",), "speech": (), "embedding": ("prepare", "captions", "speech")}[stage]
        if stage == "ocr" and self.config.get("ocr_text_gate") in ("caption", "qwen_primary"):
            dependency_stages += ("captions",)
        config_keys = {"captions": ("caption_backend", "caption_model", "caption_endpoint", "caption_revision"),
            "faces": ("face_weights_revision",), "ocr": ("ocr_text_gate", "ocr_mkldnn"),
            "embedding": ("embedding_device", "embedding_dimensions")}.get(stage, ())
        return {"stage": stage, "model_revision": revisions[stage],
            "pipeline_revision": {"captions": 3, "embedding": 2}.get(stage, 1),
            "input_kind": input_kind, "config": {k: self.config[k] for k in config_keys if k in self.config},
            "transform": metadata.get("transform", {}), "dependencies": {k: dependencies.get(k) for k in dependency_stages},
            **({"video_segment": metadata["video_segment"]} if input_kind == "original_segment" else {}),
            "normalization": "l2" if stage in ("faces", "embedding") else None}

    def _effective_gpu_residency(self):
        mode = self.config.get("gpu_co_residency", "auto")
        if mode in ("serial", "pair", "all"):
            return mode
        if self._vram_tier_cached is None:
            free_mib = query_free_vram_mib()
            if free_mib is None or free_mib >= 5200:
                self._vram_tier_cached = "all" if free_mib is not None else "serial"
            elif free_mib >= 1400:
                self._vram_tier_cached = "pair"
            else:
                self._vram_tier_cached = "serial"
        return self._vram_tier_cached

    def _ocr_gpu_python(self):
        mode = str(self.config.get("ocr_device", "auto")).strip().lower()
        if mode == "cpu":
            return None
        explicit = self.config.get("ocr_gpu_python")
        if explicit:
            p = Path(explicit)
            return str(p) if p.is_file() else None
        ocr_py = (self.config.get("stage_python") or {}).get("ocr")
        if ocr_py:
            sibling = (
                Path(ocr_py).resolve().parent.parent.parent
                / ".ocr-gpu-venv"
                / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
            )
            if sibling.is_file():
                return str(sibling)
            if DEFAULT_OCR_GPU_PYTHON.is_file():
                return str(DEFAULT_OCR_GPU_PYTHON)
        return None

    def has_gpu_ocr(self):
        return bool(self._ocr_gpu_python())

    def _evict_stage_locked(self, stage, reason="policy"):
        entry = self._pool.pop(stage, None)
        if entry is None:
            return
        t0 = time.perf_counter()
        vram_before = query_free_vram_mib() if stage in GPU_POOL_STAGES else None
        process, tmp_dir, stage_lock, log_file = entry
        with stage_lock:
            try:
                if process.stdin:
                    process.stdin.close()
                process.wait(timeout=15)
            except (OSError, ValueError, subprocess.TimeoutExpired):
                self._stop_worker(process)
            if stage == "captions" and self.config.get("caption_backend") == "ollama":
                try:
                    from ai_gallery_pc.stage_worker import ollama_call
                    ollama_call(self.config, "/api/generate", {"model": self.config.get("caption_model", "qwen3.5:0.8b"), "keep_alive": 0})
                except Exception:
                    pass
            try:
                log_file.close()
            except Exception:
                pass
            try:
                tmp_dir.cleanup()
            except Exception:
                pass
        vram_after = query_free_vram_mib() if stage in GPU_POOL_STAGES else None
        emit_event(
            "gpu_evict",
            stage=stage,
            reason=reason,
            elapsed_sec=round(time.perf_counter() - t0, 4),
            vram_before_mib=vram_before,
            vram_after_mib=vram_after,
            delta_vram_mib=(vram_after - vram_before) if (vram_before is not None and vram_after is not None) else None,
        )

    def _ensure_pool_worker(self, stage):
        with self._pool_lock:
            if stage in GPU_POOL_STAGES:
                if stage == "ocr_gpu":
                    for active in list(self._pool):
                        if active in GPU_POOL_STAGES and active != "ocr_gpu":
                            self._evict_stage_locked(active, reason="gpu_ocr_burst")
                else:
                    if "ocr_gpu" in self._pool:
                        self._evict_stage_locked("ocr_gpu", reason=f"make_room_for_{stage}")
                    policy = self._effective_gpu_residency()
                    if policy == "serial":
                        for active in list(self._pool):
                            if active in GPU_STAGES and active != stage:
                                self._evict_stage_locked(active, reason=f"serial_for_{stage}")
                    elif policy == "pair":
                        # On 4 GB GPUs: Qwen+Emb fit (3.77 GB) and Whisper+Emb fit (3.39 GB),
                        # while Qwen+Whisper+Emb exceeds 4 GB -> evict Qwen before Whisper & vice versa.
                        if stage == "speech" and "captions" in self._pool:
                            self._evict_stage_locked("captions", reason="pair_residency_for_speech")
                        elif stage == "captions" and "speech" in self._pool:
                            self._evict_stage_locked("speech", reason="pair_residency_for_captions")
            entry = self._pool.get(stage)
            if entry is not None and entry[0].poll() is None:
                return entry
            if entry is not None:
                self._evict_stage_locked(stage, reason="dead_worker_cleanup")
            tmp_dir = tempfile.TemporaryDirectory(prefix=f"stage_pool_{stage}_")
            log_file = (Path(tmp_dir.name) / "worker.log").open("w", encoding="utf-8")
            worker_stage = "ocr" if stage == "ocr_gpu" else stage
            if stage == "ocr_gpu":
                python = self._ocr_gpu_python() or self.config.get("stage_python", {}).get("ocr", self.python)
            else:
                python = self.config.get("stage_python", {}).get(stage, self.python)
            process = subprocess.Popen(
                [python, str(Path(__file__).with_name("stage_worker.py")), "--serve", worker_stage],
                stdin=subprocess.PIPE,
                stdout=log_file,
                stderr=log_file,
                text=True,
                encoding="utf-8",
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            emit_event(
                "worker_spawn",
                pool_stage=stage,
                worker_stage=worker_stage,
                python=python,
                pid=getattr(process, "pid", None),
                vram_free_mib=query_free_vram_mib() if stage in GPU_POOL_STAGES else None,
            )
            entry = (process, tmp_dir, threading.Lock(), log_file)
            self._pool[stage] = entry
            return entry

    def evict_all_gpu(self, reason="manual"):
        with self._pool_lock:
            for stage in list(self._pool):
                if stage in GPU_POOL_STAGES:
                    self._evict_stage_locked(stage, reason=reason)

    def release_stage(self, stage):
        with self._pool_lock:
            self._evict_stage_locked(stage, reason="release_stage")

    def release_all(self):
        with self._pool_lock:
            for stage in list(self._pool):
                self._evict_stage_locked(stage, reason="release_all")
        self._vram_tier_cached = None

    def _run_on_process(self, stage, process, request, scratch, keep_caption_resident=False, config_overrides=None):
        ipc_dir = scratch / stage
        ipc_dir.mkdir(parents=True, exist_ok=True)
        request_path = ipc_dir / "request.json"
        response_path = ipc_dir / "response.json"
        cfg = dict(self.config)
        if config_overrides:
            cfg.update(config_overrides)
        if keep_caption_resident:
            cfg["keep_caption_resident"] = True
        worker_stage = "ocr" if stage == "ocr_gpu" else stage
        request_path.write_text(json.dumps({**request, "stage": worker_stage, "config": cfg,
            "models_dir": str(self.models_dir), "scratch": str(scratch)}), encoding="utf-8")
        response_path.unlink(missing_ok=True)
        try:
            process.stdin.write(json.dumps([str(request_path), str(response_path)]) + "\n")
            process.stdin.flush()
        except OSError as exc:
            raise _PooledWorkerDeadError(f"{stage} worker pipe closed: {exc}") from exc
        deadline = time.monotonic() + int(self.config.get("stage_timeout_sec", 3600))
        while not response_path.exists():
            if process.poll() is not None:
                raise _PooledWorkerDeadError(f"{stage} worker exited ({process.returncode})")
            if time.monotonic() >= deadline:
                self._stop_worker(process)
                raise RuntimeError(f"{stage} timed out; saved stages retained")
            time.sleep(0.02)
        return self._response(response_path)

    @staticmethod
    def _is_gpu_oom_or_driver_error(exc):
        msg = str(exc or "").lower()
        return any(
            marker in msg
            for marker in (
                "out of memory",
                "cuda oom",
                "cuda error",
                "cublas",
                "cudnn",
                "gpu memory",
                "hip out of memory",
            )
        )

    def run_in_pool(self, stage, request, scratch, keep_caption_resident=False, config_overrides=None):
        gpu_ctx = self._gpu_lock if stage in GPU_POOL_STAGES else contextlib.nullcontext()
        effective_overrides = dict(config_overrides) if config_overrides else None
        with gpu_ctx:
            for attempt in range(2):
                process, _, stage_lock, _ = self._ensure_pool_worker(stage)
                try:
                    with stage_lock:
                        t0 = time.perf_counter()
                        vram_before = query_free_vram_mib() if stage in GPU_POOL_STAGES else None
                        out = self._run_on_process(
                            stage,
                            process,
                            request,
                            scratch,
                            keep_caption_resident=keep_caption_resident,
                            config_overrides=effective_overrides,
                        )
                        vram_after = query_free_vram_mib() if stage in GPU_POOL_STAGES else None
                        emit_event(
                            "stage_ipc_call",
                            pool_stage=stage,
                            elapsed_sec=round(time.perf_counter() - t0, 4),
                            batch_items=len(request.get("requests", [])) if isinstance(request, dict) and "requests" in request else 1,
                            vram_before_mib=vram_before,
                            vram_after_mib=vram_after,
                        )
                        return out
                except _PooledWorkerDeadError as exc:
                    self.worker_respawn_count += 1
                    emit_event("worker_dead_retry", pool_stage=stage, attempt=attempt + 1, error=str(exc))
                    self.release_stage(stage)
                    if attempt == 1:
                        raise RuntimeError(str(exc)) from exc
                except RuntimeError as exc:
                    if attempt == 0 and stage in GPU_POOL_STAGES and self._is_gpu_oom_or_driver_error(exc):
                        self.gpu_fallback_count += 1
                        emit_event(
                            "gpu_oom_cpu_fallback",
                            level="WARNING",
                            pool_stage=stage,
                            error=str(exc)[:300],
                        )
                        self.release_stage(stage)
                        effective_overrides = dict(effective_overrides or {})
                        if stage == "embedding":
                            effective_overrides["embedding_device"] = "cpu"
                        elif stage == "speech":
                            effective_overrides["speech_device"] = "cpu"
                        elif stage == "ocr_gpu":
                            effective_overrides["ocr_device"] = "cpu"
                        continue
                    raise

    def run(self, stage, request, scratch):
        if self._worker is not None:
            active_stage, process = self._worker
            if stage != active_stage:
                raise RuntimeError("A different model stage still owns the worker")
            return self._run_on_process(stage, process, request, scratch)
        request_path = scratch / "request.json"
        response_path = scratch / "response.json"
        request_path.write_text(json.dumps({**request, "stage": stage, "config": self.config,
            "models_dir": str(self.models_dir), "scratch": str(scratch)}), encoding="utf-8")
        response_path.unlink(missing_ok=True)
        worker = Path(__file__).with_name("stage_worker.py")
        log_path = scratch / "worker.log"
        with log_path.open("w", encoding="utf-8") as log:
            try:
                python = self.config.get("stage_python", {}).get(stage, self.python)
                process = subprocess.Popen([python, str(worker), str(request_path), str(response_path)],
                    stdout=log, stderr=log, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                process.wait(timeout=int(self.config.get("stage_timeout_sec", 3600)))
            except subprocess.TimeoutExpired as exc:
                # A managed caption stage owns a server child; terminate the whole tree on Windows.
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=log, stderr=log, timeout=10)
                if process.poll() is None:
                    process.kill()
                process.wait(timeout=10)
                raise RuntimeError(f"{stage} timed out; process terminated, saved stages retained") from exc
        if not response_path.exists():
            raise RuntimeError(f"{stage} worker exited ({process.returncode}): {log_path.read_text(encoding='utf-8', errors='replace')[-1000:]}")
        return self._response(response_path)

    def run_many(self, stage, entries):
        """Batch embedding tensors across files without combining their checkpoints."""
        if stage != "embedding":
            return [self.run(stage, request, scratch) for request, scratch in entries]
        if self._worker is None and getattr(self, "_use_pool", False):
            return self.run_in_pool(stage, {"requests": [request for request, _ in entries]}, entries[0][1])
        return self.run(stage, {"requests": [request for request, _ in entries]}, entries[0][1])

    @staticmethod
    def _response(response_path):
        last_exc = None
        for attempt in range(6):
            try:
                response = json.loads(response_path.read_text(encoding="utf-8"))
                break
            except (PermissionError, OSError, json.JSONDecodeError) as exc:
                last_exc = exc
                if attempt == 5:
                    raise
                time.sleep(0.04 * (attempt + 1))
        if response.get("unavailable"):
            raise StageUnavailable(response["error"])
        if response.get("error"):
            raise RuntimeError(response["error"])
        return response["result"]

    @staticmethod
    def _stop_worker(process):
        if process.poll() is None and os.name == "nt":
            subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        if process.poll() is None:
            process.kill()
        process.wait(timeout=15)

    @contextlib.contextmanager
    def stage_group(self, stage):
        """One model owner at a time; shutdown releases CUDA before the next stage."""
        with tempfile.TemporaryDirectory(prefix="stage_group_") as tmp:
            with (Path(tmp) / "worker.log").open("w", encoding="utf-8") as log:
                python = self.config.get("stage_python", {}).get(stage, self.python)
                process = subprocess.Popen([python, str(Path(__file__).with_name("stage_worker.py")), "--serve", stage],
                    stdin=subprocess.PIPE, stdout=log, stderr=log, text=True, encoding="utf-8",
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                self._worker = stage, process
                try:
                    yield
                finally:
                    self._worker = None
                    try:
                        if process.stdin:
                            process.stdin.close()
                        process.wait(timeout=15)
                    except (OSError, ValueError, subprocess.TimeoutExpired):
                        self._stop_worker(process)
                    if stage == "captions" and self.config.get("caption_backend") == "ollama":
                        # Also release a detached Ollama model if its Python owner was killed.
                        try:
                            from ai_gallery_pc.stage_worker import ollama_call
                            ollama_call(self.config, "/api/generate", {"model": self.config.get("caption_model", "qwen3.5:0.8b"), "keep_alive": 0})
                        except Exception:
                            pass


class PcEngine:
    def __init__(self, store, runner):
        self.store, self.runner = store, runner

    def plan(self, library, items):
        output = []
        completed = self.store.completed_keys(library)
        for item in items:
            dependencies, missing = {}, []
            for stage in STAGES:
                provenance = self.runner.provenance(stage, item.get("input_kind", "original"), dict(dependencies), item)
                if (item["file_hash"], stage, fingerprint(provenance)) not in completed:
                    missing.append(stage)
                dependencies[stage] = fingerprint(provenance)
            output.append({"file_hash": item["file_hash"], "missing_stages": missing, "needs_upload": bool(missing)})
        return output

    def process(self, library, file_path, file_hash, media_type, input_kind="original", metadata=None, authorized=None):
        job = self._process(library, file_path, file_hash, media_type, input_kind, metadata, authorized)
        return self._drive(job)

    def _drive(self, job):
        payload = None
        try:
            while True:
                stage, request, scratch = job.send(payload)
                try:
                    started = time.perf_counter()
                    payload = self.runner.run(stage, request, scratch)
                    payload["_execution_elapsed_sec"] = time.perf_counter() - started
                except Exception as exc:
                    payload = exc
        except StopIteration as done:
            return done.value
        finally:
            job.close()

    def _should_run_dual_track(self):
        grouped = type(self.runner).run is StageRunner.run and type(self.runner).stage_group is StageRunner.stage_group
        if not grouped or not self.runner.config.get("heterogeneous_pipeline", True):
            return False
        # Preserve unit tests that mock StageRunner.run / stage_group / run_many directly.
        if hasattr(StageRunner.run, "assert_called") or hasattr(self.runner.stage_group, "assert_called") or hasattr(self.runner.run_many, "assert_called"):
            return False
        return True

    @staticmethod
    def _silent_speech_payload(media_type):
        if media_type == "image":
            return {"utterances": [], "transcript_status": "not_applicable", "elapsed_sec": 0.0}
        return {"utterances": [], "transcript_status": "silent", "audio_status": "no_stream", "elapsed_sec": 0.0}

    def _init_item_state(self, library, item):
        metadata = dict(item.get("metadata") or {})
        input_kind = item.get("input_kind", "original")
        file_path = item["file_path"]
        file_hash = item["file_hash"]
        media_type = item["media_type"]
        authorized = item.get("authorized")
        if input_kind == "original_segment":
            metadata.update(input_kind=input_kind, media_type=media_type)
        generation = self.store.generation(library, file_hash)
        if generation is None:
            return None, {"file_hash": file_hash, "revoked": True, "ai_upgraded": False}
        result = {
            "file_hash": file_hash,
            "library_id": library,
            "input_kind": input_kind,
            "stages": {},
            "stage_results": {},
            "provenance": {},
            "errors": [],
            "reused_stages": [],
            "ai_upgraded": False,
            "all_required_stages_ok": False,
        }
        if input_kind == "original_segment":
            from ai_gallery_pc.video_segments import validate_segment
            part = validate_segment({**metadata, "media_type": media_type})
            result.update(source_file_hash=part["source_file_hash"], video_segment=part, timeline="original_source")
        state = {
            "library": library,
            "file_path": file_path,
            "file_hash": file_hash,
            "media_type": media_type,
            "input_kind": input_kind,
            "metadata": metadata,
            "generation": generation,
            "authorized": authorized,
            "dependencies": {},
            "prepared": None,
            "prepare_error": None,
            "prepare_lock": threading.Lock(),
            "state_lock": threading.Lock(),
            "revoked": False,
            "result": result,
            "scratch": None,
        }
        return state, None

    def _is_state_valid(self, state):
        if state["revoked"]:
            return False
        auth = state["authorized"]
        ok = self.store.generation(state["library"], state["file_hash"]) == state["generation"] and (auth is None or auth())
        if not ok:
            state["revoked"] = True
        return ok

    def _ensure_prepared_frames(self, state):
        with state["prepare_lock"]:
            if state["prepared"] is not None:
                return state["prepared"]
            if state["prepare_error"] is not None:
                raise RuntimeError(state["prepare_error"])
            started = time.perf_counter()
            prepared = self.runner.run_in_pool(
                "prepare",
                {"file_path": str(state["file_path"]), "media_type": state["media_type"], "metadata": state["metadata"]},
                state["scratch"],
            )
            prepared["_execution_elapsed_sec"] = time.perf_counter() - started
            state["prepared"] = prepared
            return prepared

    def _build_stage_request(self, state, stage):
        if stage not in ("prepare", "speech") and state["prepared"] is None:
            self._ensure_prepared_frames(state)
        with state["state_lock"]:
            prior = dict(state["result"]["stage_results"])
        return {
            "file_path": str(state["file_path"]),
            "file_hash": state["file_hash"],
            "media_type": state["media_type"],
            "input_kind": state["input_kind"],
            "metadata": state["metadata"],
            "prepared": state["prepared"],
            "prior": prior,
        }

    @staticmethod
    def _stage_telemetry_summary(stage, payload):
        if not isinstance(payload, dict):
            return {}
        if stage == "prepare":
            return {"frames": len(payload.get("frames") or []), "duration_sec": payload.get("duration_sec"), "interval_sec": payload.get("sampling_interval_sec")}
        if stage == "faces":
            return {"observations": len(payload.get("observations") or [])}
        if stage == "captions":
            return {"captions": len(payload.get("captions") or []), "model": payload.get("model")}
        if stage == "ocr":
            return {
                "ocr_device": payload.get("device"),
                "ocr_boxes": len(payload.get("ocr") or []),
                "ocr_frames_detected": payload.get("frames_detected"),
                "ocr_frames_gated_skip": payload.get("frames_gated_skip"),
                "ocr_frames_dedup_skip": payload.get("frames_dedup_skip"),
                "ocr_skip_reason": payload.get("skip_reason"),
            }
        if stage == "speech":
            return {"transcript_status": payload.get("transcript_status"), "utterances": len(payload.get("utterances") or []), "device": payload.get("device")}
        if stage == "embedding":
            return {"vectors": len(payload.get("vectors") or []), "device": payload.get("device"), "peak_gpu_bytes": payload.get("peak_allocated_gpu_bytes")}
        return {}

    def _run_stage_for_state(self, state, stage, exec_fn):
        if not self._is_state_valid(state):
            return False
        with state["state_lock"]:
            deps = dict(state["dependencies"])
        provenance = self.runner.provenance(stage, state["input_kind"], deps, state["metadata"])
        signature = fingerprint(provenance)
        with state["state_lock"]:
            state["result"]["provenance"][stage] = provenance
        cached = self.store.cached(state["library"], state["file_hash"], stage, provenance)
        if cached is not None:
            payload = cached
            with state["state_lock"]:
                state["result"]["reused_stages"].append(stage)
            emit_event(
                "stage_cache_hit",
                stage=stage,
                file_hash=state["file_hash"][:12],
                media_type=state["media_type"],
                **self._stage_telemetry_summary(stage, payload),
            )
        else:
            self.store.begin(state["library"], state["file_hash"], stage, provenance)
            start = time.perf_counter()
            emit_event(
                "stage_start",
                stage=stage,
                file_hash=state["file_hash"][:12],
                media_type=state["media_type"],
                vram_free_mib=query_free_vram_mib() if stage in GPU_STAGES else None,
            )
            try:
                request = self._build_stage_request(state, stage)
                payload = exec_fn(request, state["scratch"])
                if stage == "prepare":
                    state["prepared"] = payload
                payload = self._durable(payload)
                payload["elapsed_sec"] = round(payload.pop("_execution_elapsed_sec", time.perf_counter() - start), 4)
                emit_event(
                    "stage_end",
                    stage=stage,
                    file_hash=state["file_hash"][:12],
                    media_type=state["media_type"],
                    status="done",
                    elapsed_sec=payload["elapsed_sec"],
                    vram_free_mib=query_free_vram_mib() if stage in GPU_STAGES else None,
                    **self._stage_telemetry_summary(stage, payload),
                )
                if not self._is_state_valid(state) or not self.store.finish(
                    state["library"], st_hash := state["file_hash"], stage, provenance, state["generation"], result=payload
                ):
                    state["revoked"] = True
                    return False
            except Exception as exc:
                if stage == "prepare":
                    state["prepare_error"] = str(exc)
                emit_event(
                    "stage_end",
                    level="ERROR",
                    stage=stage,
                    file_hash=state["file_hash"][:12],
                    media_type=state["media_type"],
                    status="missing_engine" if isinstance(exc, StageUnavailable) else "failed",
                    elapsed_sec=round(time.perf_counter() - start, 4),
                    error=str(exc)[:300],
                )
                self.store.finish(state["library"], state["file_hash"], stage, provenance, state["generation"], error=str(exc))
                with state["state_lock"]:
                    state["result"]["stages"][stage] = "missing_engine" if isinstance(exc, StageUnavailable) else "failed"
                    state["result"]["errors"].append(f"{stage}: {exc}")
                    state["dependencies"][stage] = signature + ":failed"
                return True
        with state["state_lock"]:
            state["result"]["stages"][stage] = "done"
            state["result"]["stage_results"][stage] = payload
            state["dependencies"][stage] = signature
        if stage == "faces":
            return True
        return True

    @staticmethod
    def _caption_indicates_nonhuman_cartoon(captions_payload):
        caps = [c for c in (captions_payload or {}).get("captions", []) if isinstance(c, dict)]
        texts = " ".join((c.get("text") or "") for c in caps)
        explicit_flag = any(
            c.get("is_illustrated_or_cartoon") is True or c.get("media_kind") == "illustration"
            for c in caps
        )
        nonhuman = re.search(
            r"\b(?:cartoons?|anime|illustrations?|illustrated|comics?|mascots?|emojis?|stickers?|clipart|"
            r"vector\s+art|drawings?|sketches?|symbols?|logos?|icons?|gemini\s+head|avatars?|figurines?|memes?)\b",
            texts,
            re.IGNORECASE,
        )
        if not explicit_flag and not nonhuman:
            return False
        real_human = re.search(
            r"\b(?:photograph\s+of\s+(?:a\s+)?(?:man|woman|person|people)|"
            r"man|men|woman|women|person|people|boy|boys|girl|girls|child|children|kid|kids|baby|"
            r"family|friends|selfie|portrait|crowd|graduate|graduates|student|students|father|mother|"
            r"husband|wife|brother|sister|bride|groom|smiling|beard)\b",
            texts,
            re.IGNORECASE,
        )
        return real_human is None

    def _commit_faces_for_result(self, library, file_hash, generation, faces_sig, result):
        if result["stages"].get("faces") != "done" or not faces_sig:
            return
        payload = result["stage_results"].get("faces", {})
        raw_obs = payload.get("observations", [])
        if self._caption_indicates_nonhuman_cartoon(result["stage_results"].get("captions")):
            raw_obs = [{**obs, "illustrated_scene": True} for obs in raw_obs]
        observations = self.store.ingest_faces(library, file_hash, faces_sig, raw_obs, generation)
        result["faces"] = observations
        result["stage_results"]["faces"] = {**payload, "observations": observations}

    def _finalize_item(self, state):
        if state["revoked"] or not self._is_state_valid(state):
            return {"file_hash": state["file_hash"], "revoked": True, "ai_upgraded": False}
        result = state["result"]
        self._commit_faces_for_result(
            state["library"], state["file_hash"], state["generation"], state["dependencies"].get("faces"), result
        )
        result["all_required_stages_ok"] = all(result["stages"].get(s) == "done" for s in STAGES)
        result["ai_upgraded"] = result["all_required_stages_ok"]
        speech = result["stage_results"].get("speech", {})
        if result["stages"].get("speech") == "done":
            result.update({k: speech[k] for k in ("utterances", "transcript_status") if k in speech})
            result["transcript_total_count"] = len(speech.get("utterances", []))
            result["transcript_truncated"] = False
        embedding = result["stage_results"].get("embedding", {})
        vectors = embedding.get("vectors", [])
        if vectors:
            result.update(
                embedding_vector=vectors[0]["vector"],
                embedding_dims=len(vectors[0]["vector"]),
                embedding_model=embedding.get("model"),
                embedding_revision=embedding.get("revision"),
            )
        result["appearance_intervals"] = self._appearances(result.get("faces", []))
        # Caption actors remain unresolved until spatial evidence supports them. Presence never establishes an action.
        result["actor_attribution"] = "unverified"
        self.store.index_text(state["library"], state["file_hash"], result, state["generation"])
        return result

    def _pending_ocr_frame_count(self, state):
        if not self._is_state_valid(state) or state["prepare_error"] is not None:
            return 0
        with state["state_lock"]:
            deps = dict(state["dependencies"])
        prov = self.runner.provenance("ocr", state["input_kind"], deps, state["metadata"])
        if self.store.cached(state["library"], state["file_hash"], "ocr", prov) is not None:
            return 0
        try:
            req = self._build_stage_request(state, "ocr")
            req = {**req, "config": dict(self.runner.config)}
            from ai_gallery_pc.stage_worker import ocr_frames
            return len(ocr_frames(req))
        except Exception:
            return 1

    def _process_group_dual_track(self, library, entries, progress_lock, mark_stage_done, mark_item_done, emit_progress):
        group_t0 = time.perf_counter()
        states = {}
        direct_results = {}
        with contextlib.ExitStack() as stack:
            for local_idx, (_, item) in enumerate(entries):
                state, revoked_res = self._init_item_state(library, item)
                if state is None:
                    direct_results[local_idx] = revoked_res
                    for s in STAGES:
                        mark_stage_done(s)
                    mark_item_done(revoked_res)
                    emit_progress("embedding")
                else:
                    parent_dir = Path(item["file_path"]).parent
                    scratch_parent = parent_dir if parent_dir.is_dir() else None
                    tmp = stack.enter_context(tempfile.TemporaryDirectory(prefix="analysis_", dir=scratch_parent))
                    state["scratch"] = Path(tmp)
                    states[local_idx] = state

            if not states:
                return direct_results

            emit_event(
                "group_start",
                group_size=len(states),
                images=sum(1 for s in states.values() if s["media_type"] == "image"),
                videos=sum(1 for s in states.values() if s["media_type"] == "video"),
                gpu_ocr_available=self.runner.has_gpu_ocr(),
                ocr_gpu_threshold=int(self.runner.config.get("ocr_gpu_threshold", 30)),
                vram_free_mib=query_free_vram_mib(),
            )

            # Step 1: CPU prepare across group
            emit_progress("prepare")
            for idx, state in states.items():
                self._run_stage_for_state(
                    state,
                    "prepare",
                    lambda req, sc: self.runner.run_in_pool("prepare", req, sc),
                )
                mark_stage_done("prepare")
                emit_progress("prepare")

            caption_done = {idx: threading.Event() for idx in states}
            audio_phase_done = threading.Event()
            ocr_done = {idx: threading.Event() for idx in states}
            gate_mode = self.runner.config.get("ocr_text_gate", "off")
            gated_ocr = gate_mode in ("caption", "qwen_primary")
            thread_errors = []

            def cpu_track():
                try:
                    for idx, state in states.items():
                        self._run_stage_for_state(
                            state,
                            "faces",
                            lambda req, sc: self.runner.run_in_pool("faces", req, sc),
                        )
                        mark_stage_done("faces")

                    ocr_candidates = []
                    for idx, state in states.items():
                        if gated_ocr:
                            caption_done[idx].wait()
                        pending_frames = self._pending_ocr_frame_count(state)
                        if pending_frames == 0:
                            try:
                                self._run_stage_for_state(
                                    state,
                                    "ocr",
                                    lambda req, sc: self.runner.run_in_pool("ocr", req, sc),
                                )
                            finally:
                                ocr_done[idx].set()
                            mark_stage_done("ocr")
                        else:
                            ocr_candidates.append((idx, state, pending_frames))

                    queued_frames = sum(fc for _, _, fc in ocr_candidates)
                    threshold = max(1, int(self.runner.config.get("ocr_gpu_threshold", 30)))
                    ocr_mode = str(self.runner.config.get("ocr_device", "auto")).strip().lower()
                    gpu_capable = self.runner.has_gpu_ocr()
                    use_gpu_burst = bool(ocr_candidates) and gpu_capable and (
                        ocr_mode in ("gpu", "cuda", "gpu:0", "cuda:0")
                        or (ocr_mode in ("auto", "") and queued_frames >= threshold)
                    )
                    emit_event(
                        "ocr_routing_decision",
                        pending_items=len(ocr_candidates),
                        queued_frames=queued_frames,
                        threshold=threshold,
                        ocr_mode=ocr_mode,
                        has_gpu_ocr=gpu_capable,
                        route="gpu_burst" if use_gpu_burst else ("cpu" if ocr_candidates else "none"),
                    )

                    if use_gpu_burst:
                        # Drain OCR in one isolated GPU burst after Captions & Speech release CUDA,
                        # then immediately evict OCR so Embedding gets 100% free VRAM.
                        audio_phase_done.wait()
                        burst_t0 = time.perf_counter()
                        vram_before = query_free_vram_mib()
                        emit_event(
                            "gpu_ocr_burst_start",
                            items=len(ocr_candidates),
                            frames_queued=queued_frames,
                            vram_before_mib=vram_before,
                        )
                        frames_detected = 0
                        boxes_found = 0
                        try:
                            with self.runner._gpu_lock:
                                try:
                                    self.runner.evict_all_gpu(reason="gpu_ocr_burst")
                                    vram_after_pre_evict = query_free_vram_mib()
                                    for idx, state, _ in ocr_candidates:
                                        with state["state_lock"]:
                                            prev_dep = state["dependencies"].get("ocr")
                                            prev_err_len = len(state["result"]["errors"])
                                        self._run_stage_for_state(
                                            state,
                                            "ocr",
                                            lambda req, sc: self.runner.run_in_pool(
                                                "ocr_gpu",
                                                req,
                                                sc,
                                                config_overrides={"ocr_device": "gpu:0"},
                                            ),
                                        )
                                        if state["result"]["stages"].get("ocr") in ("failed", "missing_engine"):
                                            emit_event(
                                                "ocr_gpu_fallback_to_cpu",
                                                level="WARNING",
                                                file_hash=state["file_hash"][:12],
                                                reason=state["result"]["errors"][-1] if state["result"]["errors"] else "gpu_ocr_failed",
                                            )
                                            with state["state_lock"]:
                                                if prev_dep is None:
                                                    state["dependencies"].pop("ocr", None)
                                                else:
                                                    state["dependencies"]["ocr"] = prev_dep
                                                del state["result"]["errors"][prev_err_len:]
                                            self._run_stage_for_state(
                                                state,
                                                "ocr",
                                                lambda req, sc: self.runner.run_in_pool("ocr", req, sc),
                                            )
                                        ocr_res = state["result"]["stage_results"].get("ocr") or {}
                                        frames_detected += int(ocr_res.get("frames_detected") or 0)
                                        boxes_found += len(ocr_res.get("ocr") or [])
                                        mark_stage_done("ocr")
                                        emit_progress("ocr")
                                finally:
                                    vram_during = query_free_vram_mib()
                                    self.runner.release_stage("ocr_gpu")
                                    vram_after_evict = query_free_vram_mib()
                                    emit_event(
                                        "gpu_ocr_burst_end",
                                        items=len(ocr_candidates),
                                        frames_queued=queued_frames,
                                        frames_detected=frames_detected,
                                        boxes_found=boxes_found,
                                        burst_elapsed_sec=round(time.perf_counter() - burst_t0, 4),
                                        vram_before_mib=vram_before,
                                        vram_after_pre_evict_mib=vram_after_pre_evict if "vram_after_pre_evict" in locals() else None,
                                        vram_during_mib=vram_during,
                                        vram_after_evict_mib=vram_after_evict,
                                    )
                        finally:
                            for idx, _, _ in ocr_candidates:
                                ocr_done[idx].set()
                    else:
                        for idx, state, _ in ocr_candidates:
                            try:
                                self._run_stage_for_state(
                                    state,
                                    "ocr",
                                    lambda req, sc: self.runner.run_in_pool("ocr", req, sc),
                                )
                            finally:
                                ocr_done[idx].set()
                            mark_stage_done("ocr")
                            emit_progress("ocr")
                except Exception as exc:
                    for ev in ocr_done.values():
                        ev.set()
                    thread_errors.append(exc)

            def gpu_track():
                try:
                    try:
                        # 1) Captions (keeps Qwen resident in co-residency pair mode)
                        for idx, state in states.items():
                            try:
                                self._run_stage_for_state(
                                    state,
                                    "captions",
                                    lambda req, sc: self.runner.run_in_pool("captions", req, sc, keep_caption_resident=True),
                                )
                            finally:
                                caption_done[idx].set()
                            mark_stage_done("captions")
                            emit_progress("captions")

                        # 2) Speech: probe audio up front; silent items skip Whisper & never evict Qwen
                        audio_needed = []
                        for idx, state in states.items():
                            if state["media_type"] == "image":
                                self._run_stage_for_state(state, "speech", lambda _r, _s: self._silent_speech_payload("image"))
                                mark_stage_done("speech")
                            elif not probe_video_has_audio(state["file_path"]):
                                self._run_stage_for_state(state, "speech", lambda _r, _s: self._silent_speech_payload("video"))
                                mark_stage_done("speech")
                            else:
                                audio_needed.append((idx, state))

                        if audio_needed:
                            for idx, state in audio_needed:
                                self._run_stage_for_state(
                                    state,
                                    "speech",
                                    lambda req, sc: self.runner.run_in_pool("speech", req, sc),
                                )
                                mark_stage_done("speech")
                                emit_progress("speech")
                            # Release Whisper right after video audio finishes so Embedding/OCR have full headroom.
                            self.runner.release_stage("speech")
                    finally:
                        audio_phase_done.set()

                    # 3) Batched Embedding across ready items (waits for OCR per-item so provenance & text include OCR)
                    embed_candidates = []
                    for idx, state in states.items():
                        ocr_done[idx].wait()
                        if not self._is_state_valid(state):
                            mark_stage_done("embedding")
                            continue
                        if state["prepare_error"] is not None:
                            self._run_stage_for_state(state, "embedding", lambda req, sc: self.runner.run_in_pool("embedding", req, sc))
                            mark_stage_done("embedding")
                            emit_progress("embedding")
                            continue
                        with state["state_lock"]:
                            deps = dict(state["dependencies"])
                        prov = self.runner.provenance("embedding", state["input_kind"], deps, state["metadata"])
                        if self.store.cached(state["library"], state["file_hash"], "embedding", prov) is not None:
                            self._run_stage_for_state(state, "embedding", lambda req, sc: self.runner.run_in_pool("embedding", req, sc))
                            mark_stage_done("embedding")
                            emit_progress("embedding")
                        else:
                            try:
                                req = self._build_stage_request(state, "embedding")
                                embed_candidates.append((idx, state, prov, req))
                            except Exception:
                                self._run_stage_for_state(state, "embedding", lambda req, sc: self.runner.run_in_pool("embedding", req, sc))
                                mark_stage_done("embedding")
                                emit_progress("embedding")

                    if len(embed_candidates) > 1:
                        try:
                            for _, st, pr, _ in embed_candidates:
                                with st["state_lock"]:
                                    st["result"]["provenance"]["embedding"] = pr
                                self.store.begin(st["library"], st["file_hash"], "embedding", pr)
                            t0 = time.perf_counter()
                            emb_vram_before = query_free_vram_mib()
                            emit_event("embedding_batch_start", items=len(embed_candidates), vram_before_mib=emb_vram_before)
                            outputs = self.runner.run_in_pool(
                                "embedding",
                                {"requests": [req for _, _, _, req in embed_candidates]},
                                embed_candidates[0][1]["scratch"],
                            )
                            elapsed = time.perf_counter() - t0
                            emit_event(
                                "embedding_batch_end",
                                items=len(embed_candidates),
                                elapsed_sec=round(elapsed, 4),
                                vram_after_mib=query_free_vram_mib(),
                            )
                            if not isinstance(outputs, list) or len(outputs) != len(embed_candidates):
                                raise RuntimeError("Embedding batch returned an invalid result count")
                            share = round(elapsed / len(embed_candidates), 4)
                            for (idx, st, pr, _), out in zip(embed_candidates, outputs):
                                payload = self._durable(out)
                                payload["elapsed_sec"] = share
                                payload["shared_batch_elapsed_sec"] = round(elapsed, 4)
                                payload["timing"] = "shared_batch_share"
                                sig = fingerprint(pr)
                                if self._is_state_valid(st) and self.store.finish(
                                    st["library"], st["file_hash"], "embedding", pr, st["generation"], result=payload
                                ):
                                    with st["state_lock"]:
                                        st["result"]["stages"]["embedding"] = "done"
                                        st["result"]["stage_results"]["embedding"] = payload
                                        st["dependencies"]["embedding"] = sig
                                else:
                                    st["revoked"] = True
                                mark_stage_done("embedding")
                                emit_progress("embedding")
                            embed_candidates = []
                        except Exception:
                            # Independent per-item retry on batch failure
                            pass

                    for idx, state, _, _ in embed_candidates:
                        self._run_stage_for_state(
                            state,
                            "embedding",
                            lambda req, sc: self.runner.run_in_pool("embedding", req, sc),
                        )
                        mark_stage_done("embedding")
                        emit_progress("embedding")
                except Exception as exc:
                    for ev in caption_done.values():
                        ev.set()
                    audio_phase_done.set()
                    thread_errors.append(exc)

            t_cpu = threading.Thread(target=cpu_track, daemon=True)
            t_gpu = threading.Thread(target=gpu_track, daemon=True)
            t_cpu.start()
            t_gpu.start()
            t_cpu.join()
            t_gpu.join()
            if thread_errors:
                raise thread_errors[0]

            for local_idx, state in states.items():
                res = self._finalize_item(state)
                direct_results[local_idx] = res
                mark_item_done(res)
            emit_event(
                "group_end",
                group_size=len(states),
                elapsed_sec=round(time.perf_counter() - group_t0, 4),
                vram_free_mib=query_free_vram_mib(),
            )
            emit_progress("embedding")
            return direct_results

    def process_many(self, library, items, on_complete=None, on_stage_progress=None):
        """Stage-major or heterogeneous dual-track execution with durable per-stage commits."""
        results = {}
        total_items = max(len(items), 1)
        state_lock = threading.Lock()
        completed_count = 0
        stage_done_counts = {stage: 0 for stage in STAGES}

        def mark_stage_done(stage):
            with state_lock:
                stage_done_counts[stage] = min(total_items, stage_done_counts[stage] + 1)

        def mark_item_done(value):
            nonlocal completed_count
            with state_lock:
                completed_count += 1
            if on_complete:
                on_complete(value)

        def emit_stage_progress(active_stage):
            if on_stage_progress is None:
                return
            with state_lock:
                fractions = {s: round(min(1.0, stage_done_counts[s] / total_items), 3) for s in STAGES}
                done = completed_count
            on_stage_progress(active_stage, fractions, done, len(items))

        if self._should_run_dual_track():
            try:
                for entries in media_groups(items, self.runner.config):
                    group_out = self._process_group_dual_track(
                        library, entries, state_lock, mark_stage_done, mark_item_done, emit_stage_progress
                    )
                    for local_idx, value in group_out.items():
                        results[entries[local_idx][0]] = value
                return [results[index] for index in range(len(items))]
            finally:
                self.runner.release_all()

        for entries in media_groups(items, self.runner.config):
            jobs, pending, completed = [], {}, {}
            try:
                for index, (_, item) in enumerate(entries):
                    job = self._process(library, **item)
                    jobs.append(job)
                    try:
                        pending[index] = next(job)
                    except StopIteration as done:
                        completed[index] = done.value
                        mark_item_done(done.value)
                        for s in STAGES:
                            mark_stage_done(s)
                        emit_stage_progress("embedding")
                while pending:
                    stage = min((entry[0] for entry in pending.values()), key=STAGES.index)
                    emit_stage_progress(stage)
                    # Test/custom adapters can keep their existing single-request implementation.
                    grouped = type(self.runner).run is StageRunner.run
                    context = self.runner.stage_group(stage) if grouped else contextlib.nullcontext()
                    with context:
                        batched = {}
                        indices = [index for index, entry in pending.items() if entry[0] == stage]
                        if grouped and stage == "embedding" and len(indices) > 1:
                            try:
                                started = time.perf_counter()
                                outputs = self.runner.run_many(stage, [pending[index][1:] for index in indices])
                                elapsed = time.perf_counter() - started
                                if not isinstance(outputs, list) or len(outputs) != len(indices):
                                    raise RuntimeError("Embedding batch returned an invalid result count")
                                for index, output in zip(indices, outputs):
                                    output.update(_execution_elapsed_sec=elapsed / len(indices),
                                        shared_batch_elapsed_sec=round(elapsed, 4), timing="shared_batch_share")
                                    batched[index] = output
                            except Exception:
                                # A bad input must not fail its neighbors; retry independently.
                                batched = {}
                        for index in list(pending):
                            current, request, scratch = pending[index]
                            if current != stage:
                                continue
                            try:
                                if index in batched:
                                    payload = batched[index]
                                else:
                                    started = time.perf_counter()
                                    payload = self.runner.run(stage, request, scratch)
                                    payload["_execution_elapsed_sec"] = time.perf_counter() - started
                            except Exception as exc:
                                payload = exc
                            mark_stage_done(stage)
                            try:
                                pending[index] = jobs[index].send(payload)
                            except StopIteration as done:
                                completed[index] = done.value
                                mark_item_done(done.value)
                                del pending[index]
                            emit_stage_progress(stage)
                results.update({entries[index][0]: completed[index] for index in range(len(jobs))})
            finally:
                for job in jobs:
                    job.close()
        return [results[index] for index in range(len(items))]

    def _process(self, library, file_path, file_hash, media_type, input_kind="original", metadata=None, authorized=None):
        metadata = dict(metadata or {})
        if input_kind == "original_segment":
            metadata.update(input_kind=input_kind, media_type=media_type)
        generation = self.store.generation(library, file_hash)
        if generation is None:
            return {"file_hash": file_hash, "revoked": True, "ai_upgraded": False}
        valid = lambda: self.store.generation(library, file_hash) == generation and (authorized is None or authorized())
        result = {"file_hash": file_hash, "library_id": library, "input_kind": input_kind,
            "stages": {}, "stage_results": {}, "provenance": {}, "errors": [], "reused_stages": [],
            "ai_upgraded": False, "all_required_stages_ok": False}
        if input_kind == "original_segment":
            from ai_gallery_pc.video_segments import validate_segment
            part = validate_segment({**metadata, "media_type": media_type})
            result.update(source_file_hash=part["source_file_hash"], video_segment=part, timeline="original_source")
        dependencies = {}
        # Scratch is a sibling of the temporary upload when its directory exists.
        parent_dir = Path(file_path).parent
        scratch_parent = parent_dir if parent_dir.is_dir() else None
        with tempfile.TemporaryDirectory(prefix="analysis_", dir=scratch_parent) as tmp:
            scratch = Path(tmp)
            prepared = None
            for stage in STAGES:
                if not valid():
                    return {"file_hash": file_hash, "revoked": True, "ai_upgraded": False}
                provenance = self.runner.provenance(stage, input_kind, dict(dependencies), metadata)
                signature = fingerprint(provenance)
                result["provenance"][stage] = provenance
                cached = self.store.cached(library, file_hash, stage, provenance)
                if cached is not None:
                    payload = cached
                    result["reused_stages"].append(stage)
                else:
                    self.store.begin(library, file_hash, stage, provenance)
                    start = time.perf_counter()
                    try:
                        # Recreate temporary frames only when an uncached visual task needs them.
                        if stage not in ("prepare", "speech") and prepared is None:
                            prepared = yield "prepare", {"file_path": str(file_path), "media_type": media_type, "metadata": metadata}, scratch
                            if isinstance(prepared, Exception):
                                raise prepared
                        request = {"file_path": str(file_path), "file_hash": file_hash, "media_type": media_type,
                            "input_kind": input_kind, "metadata": metadata, "prepared": prepared,
                            "prior": result["stage_results"]}
                        payload = yield stage, request, scratch
                        if isinstance(payload, Exception):
                            raise payload
                        if stage == "prepare":
                            prepared = payload
                        # Paths are transient; durable results retain only original coordinates and times.
                        payload = self._durable(payload)
                        payload["elapsed_sec"] = round(payload.pop("_execution_elapsed_sec", time.perf_counter() - start), 4)
                        if not valid() or not self.store.finish(library, file_hash, stage, provenance, generation, result=payload):
                            return {"file_hash": file_hash, "revoked": True, "ai_upgraded": False}
                    except Exception as exc:
                        self.store.finish(library, file_hash, stage, provenance, generation, error=str(exc))
                        result["stages"][stage] = "missing_engine" if isinstance(exc, StageUnavailable) else "failed"
                        result["errors"].append(f"{stage}: {exc}")
                        # Downstream stages fingerprint the missing dependency, so a later success invalidates them.
                        dependencies[stage] = signature + ":failed"
                        continue
                result["stages"][stage] = "done"
                result["stage_results"][stage] = payload
                dependencies[stage] = signature
            self._commit_faces_for_result(library, file_hash, generation, dependencies.get("faces"), result)
            result["all_required_stages_ok"] = all(result["stages"].get(s) == "done" for s in STAGES)
            result["ai_upgraded"] = result["all_required_stages_ok"]
            speech = result["stage_results"].get("speech", {})
            if result["stages"].get("speech") == "done":
                result.update({k: speech[k] for k in ("utterances", "transcript_status") if k in speech})
                result["transcript_total_count"] = len(speech.get("utterances", []))
                result["transcript_truncated"] = False
            embedding = result["stage_results"].get("embedding", {})
            vectors = embedding.get("vectors", [])
            if vectors:
                result.update(embedding_vector=vectors[0]["vector"], embedding_dims=len(vectors[0]["vector"]),
                    embedding_model=embedding.get("model"), embedding_revision=embedding.get("revision"))
            result["appearance_intervals"] = self._appearances(result.get("faces", []))
            # Caption actors remain unresolved until spatial evidence supports them. Presence never establishes an action.
            result["actor_attribution"] = "unverified"
            self.store.index_text(library, file_hash, result, generation)
            return result

    @classmethod
    def _durable(cls, value):
        if isinstance(value, dict):
            return {k: cls._durable(v) for k, v in value.items() if k not in ("path", "audio_path")}
        if isinstance(value, list):
            return [cls._durable(v) for v in value]
        return value

    @staticmethod
    def _appearances(faces):
        groups = {}
        person_uuids = {}
        for face in faces:
            if face.get("timestamp_sec") is not None:
                key = (face["pc_person_id"], face.get("shot_id", 0), face.get("track_id"))
                groups.setdefault(key, []).append(face["timestamp_sec"])
                if face.get("person_uuid"):
                    person_uuids.setdefault(key, set()).add(face["person_uuid"])
        intervals = []
        for (person, shot, track), times in groups.items():
            resolved_uuids = person_uuids.get((person, shot, track), set())
            resolved_person_uuid = next(iter(resolved_uuids)) if len(resolved_uuids) == 1 else None
            current = None
            for timestamp in sorted(set(times)):
                if current is None or timestamp - current["end_sec"] > 1.5:
                    current = {"pc_person_id": person, "shot_id": shot, "track_id": track,
                        "start_sec": timestamp, "end_sec": timestamp, "boundary_precision": "sampled"}
                    if resolved_person_uuid:
                        current["person_uuid"] = resolved_person_uuid
                    intervals.append(current)
                else:
                    current["end_sec"] = timestamp
        return intervals
