"""Checkpointed PC-only pipeline with bounded, stage-grouped model workers."""
import contextlib
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from ai_gallery_pc.store import fingerprint
from ai_gallery_pc.scheduling import media_groups

STAGES = ("prepare", "faces", "captions", "ocr", "speech", "embedding")


class StageUnavailable(RuntimeError):
    pass


class StageRunner:
    def __init__(self, python, models_dir, config=None):
        self.python = python
        self.models_dir = Path(models_dir)
        self.config = dict(config or {})
        if not any(key in self.config for key in ("caption_backend", "caption_model", "caption_endpoint", "caption_managed")):
            self.config.update(caption_backend="ollama", caption_model="qwen3.5:0.8b", caption_endpoint="http://127.0.0.1:11434")
        self._worker = None

    def provenance(self, stage, input_kind, dependencies, metadata):
        revisions = {
            "prepare": "ffmpeg-adaptive-scenes-v2", "faces": "insightface-antelopev2-v1",
            "captions": self.config.get("caption_model", "qwen3.5:0.8b"),
            "ocr": "PP-OCRv5-shared-det-en-devanagari-v2", "speech": "faster-whisper-large-v3-turbo-int8-v1",
            "embedding": "embeddinggemma-2-multimodal-v1",
        }
        dependency_stages = {"prepare": (), "faces": ("prepare",), "captions": ("prepare",),
            "ocr": ("prepare",), "speech": (), "embedding": ("prepare", "captions", "speech")}[stage]
        if stage == "ocr" and self.config.get("ocr_text_gate") == "caption":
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

    def run(self, stage, request, scratch):
        request_path = scratch / "request.json"
        response_path = scratch / "response.json"
        request_path.write_text(json.dumps({**request, "stage": stage, "config": self.config,
            "models_dir": str(self.models_dir), "scratch": str(scratch)}), encoding="utf-8")
        response_path.unlink(missing_ok=True)
        if self._worker is not None:
            active_stage, process = self._worker
            if stage != active_stage:
                raise RuntimeError("A different model stage still owns the worker")
            process.stdin.write(json.dumps([str(request_path), str(response_path)]) + "\n")
            process.stdin.flush()
            deadline = time.monotonic() + int(self.config.get("stage_timeout_sec", 3600))
            while not response_path.exists():
                if process.poll() is not None:
                    raise RuntimeError(f"{stage} worker exited ({process.returncode})")
                if time.monotonic() >= deadline:
                    self._stop_worker(process)
                    raise RuntimeError(f"{stage} timed out; saved stages retained")
                time.sleep(0.02)
            return self._response(response_path)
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
        return self.run(stage, {"requests": [request for request, _ in entries]}, entries[0][1])

    @staticmethod
    def _response(response_path):
        response = json.loads(response_path.read_text(encoding="utf-8"))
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
                        process.stdin.close()
                        process.wait(timeout=15)
                    except (OSError, subprocess.TimeoutExpired):
                        self._stop_worker(process)
                    if stage == "captions" and self.config.get("caption_backend") == "ollama":
                        # Also release a detached Ollama model if its Python owner was killed.
                        from ai_gallery_pc.stage_worker import ollama_call
                        ollama_call(self.config, "/api/generate", {"model": self.config["caption_model"], "keep_alive": 0})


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

    def process_many(self, library, items, on_complete=None, on_stage_progress=None):
        """Stage-major execution, bounded scratch, immediate per-stage durable commits."""
        results = {}
        total_items = max(len(items), 1)
        completed_count = 0
        stage_done_counts = {stage: 0 for stage in STAGES}

        def emit_stage_progress(active_stage):
            if on_stage_progress is None:
                return
            fractions = {s: round(min(1.0, stage_done_counts[s] / total_items), 3) for s in STAGES}
            on_stage_progress(active_stage, fractions, completed_count, len(items))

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
                        completed_count += 1
                        for s in STAGES:
                            stage_done_counts[s] = min(total_items, stage_done_counts[s] + 1)
                        if on_complete:
                            on_complete(done.value)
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
                            stage_done_counts[stage] = min(total_items, stage_done_counts[stage] + 1)
                            try:
                                pending[index] = jobs[index].send(payload)
                            except StopIteration as done:
                                completed[index] = done.value
                                completed_count += 1
                                del pending[index]
                                if on_complete:
                                    on_complete(done.value)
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
        # Scratch is a sibling of the temporary upload. Batch cleanup can verify all derived files are gone.
        with tempfile.TemporaryDirectory(prefix="analysis_", dir=Path(file_path).parent) as tmp:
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
                if stage == "faces":
                    observations = self.store.ingest_faces(library, file_hash, signature, payload.get("observations", []), generation)
                    result["faces"] = observations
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
            if "faces" in result["stage_results"]:
                result["stage_results"]["faces"] = {**result["stage_results"]["faces"], "observations": result.get("faces", [])}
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
        for face in faces:
            if face.get("timestamp_sec") is not None:
                key = (face["pc_person_id"], face.get("shot_id", 0), face.get("track_id"))
                groups.setdefault(key, []).append(face["timestamp_sec"])
        intervals = []
        for (person, shot, track), times in groups.items():
            current = None
            for timestamp in sorted(set(times)):
                if current is None or timestamp - current["end_sec"] > 1.5:
                    current = {"pc_person_id": person, "shot_id": shot, "track_id": track,
                        "start_sec": timestamp, "end_sec": timestamp, "boundary_precision": "sampled"}
                    intervals.append(current)
                else:
                    current["end_sec"] = timestamp
        return intervals
