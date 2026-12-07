"""Protect OCR recall fallbacks, embedding dimensions and independent batch recovery."""
import contextlib
import sys
from unittest.mock import patch

import numpy as np
from PIL import Image

from ai_gallery_pc.engine import PcEngine, StageRunner
from ai_gallery_pc.stage_worker import embedding_many, ocr, ocr_frames
from ai_gallery_pc.store import PcStore, fingerprint
from tests.test_pc_backend import SyntheticRunner


def test_ocr_gate_only_skips_explicit_negatives_with_coverage():
    frames = [{"timestamp_sec": timestamp} for timestamp in (0, 1, 2, 3)]
    request = {"config": {"ocr_text_gate": "caption"}, "prepared": {"frames": frames},
        "prior": {"captions": {"captions": [
            {"start_sec": 0, "end_sec": 1, "has_readable_text": False},
            {"start_sec": 1, "end_sec": 2, "has_readable_text": True}]}}}
    assert ocr_frames(request) == frames[1:]
    request["prior"]["captions"]["captions"][0]["has_readable_text"] = "false"
    assert ocr_frames(request) == frames
    request["prior"] = {}
    assert ocr_frames(request) == frames
    request.update(prepared={"frames": [{"timestamp_sec": None}]}, prior={"captions": {"captions": [
        {"start_sec": None, "end_sec": None, "has_readable_text": False}]}})
    # Skip before importing Paddle or loading weights.
    assert ocr(request)["skip_reason"] == "caption_reports_no_readable_text"


def test_embedding_batches_modalities_deduplicates_and_preserves_timestamps(tmp_path):
    paths = []
    for index, color in enumerate(("red", "blue")):
        path = tmp_path / f"{index}.jpg"
        Image.new("RGB", (20, 30), color).save(path)
        paths.append(str(path))
    calls = []
    class Model:
        def encode(self, values, **options):
            calls.append((len(values), options))
            return np.tile(np.arange(1, options["truncate_dim"] + 1, dtype=np.float32), (len(values), 1))
    requests = [{"models_dir": str(tmp_path), "config": {"embedding_dimensions": 256},
        "prepared": {"frames": [{"path": paths[index], "timestamp_sec": 0}, {"path": paths[index], "timestamp_sec": 1}]},
        "prior": {"captions": {"captions": [{"text": color, "start_sec": 0, "end_sec": 1}]}}}
        for index, color in enumerate(("red", "blue"))]
    with patch("ai_gallery_pc.stage_worker.loaded", side_effect=lambda key, factory: Model()):
        results = embedding_many(requests)
    assert [count for count, _ in calls] == [2, 2]
    assert len(results) == 2
    for result in results:
        assert result["dimensions"] == 256 and result["audio_encoder_loaded"] is False
        assert [vector["start_sec"] for vector in result["vectors"]] == [0, 1, 0]
        assert result["vectors"][0]["vector"] == result["vectors"][1]["vector"]
        assert all(len(v["vector"]) == 256 and abs(np.linalg.norm(v["vector"]) - 1) < 1e-6 for v in result["vectors"])


def test_changed_dimensions_and_caption_gate_invalidate_correct_stages(tmp_path):
    runner = StageRunner(sys.executable, tmp_path)
    before = {stage: runner.provenance(stage, "original", {"captions": "old"}, {}) for stage in ("embedding", "ocr", "faces")}
    runner.config.update(embedding_dimensions=256, ocr_text_gate="caption")
    assert fingerprint(before["embedding"]) != fingerprint(runner.provenance("embedding", "original", {}, {}))
    assert fingerprint(before["ocr"]) != fingerprint(runner.provenance("ocr", "original", {"captions": "new"}, {}))
    assert before["faces"] == runner.provenance("faces", "original", {}, {})
    assert "captions" in runner.provenance("ocr", "original", {"captions": "new"}, {})["dependencies"]


def test_batch_failure_retries_files_independently_and_preserves_checkpoints(tmp_path):
    store = PcStore(tmp_path / "index.sqlite3")
    items = []
    for index in range(2):
        key = f"{index:064x}"
        store.authorize("phone", key, {})
        items.append(dict(file_path=tmp_path / f"{index}.jpg", file_hash=key, media_type="image"))
    synthetic = SyntheticRunner()
    runner = StageRunner(sys.executable, tmp_path, {"caption_backend": "llamacpp"})
    bad_hash = items[1]["file_hash"]
    def run(stage, request, scratch):
        if stage == "embedding" and request["file_hash"] == bad_hash:
            raise ValueError("bad fixture input")
        return synthetic.run(stage, request, scratch)
    with patch.object(StageRunner, "run", side_effect=run), \
            patch.object(runner, "stage_group", side_effect=lambda stage: contextlib.nullcontext()), \
            patch.object(runner, "run_many", side_effect=ValueError("batch failed")) as batch:
        results = PcEngine(store, runner).process_many("phone", items)
    assert batch.call_count == 1
    assert results[0]["all_required_stages_ok"]
    assert results[1]["stages"]["embedding"] == "failed"
    synthetic.calls.clear()
    with patch.object(StageRunner, "run", side_effect=synthetic.run), \
            patch.object(runner, "stage_group", side_effect=lambda stage: contextlib.nullcontext()):
        recovered = PcEngine(store, runner).process_many("phone", items)
    assert all(result["all_required_stages_ok"] for result in recovered)
    assert synthetic.calls == ["prepare", "embedding"]


def test_successful_embedding_batch_commits_separate_results(tmp_path):
    store = PcStore(tmp_path / "index.sqlite3")
    items = []
    for index in range(2):
        key = f"{index:064x}"
        store.authorize("phone", key, {})
        items.append(dict(file_path=tmp_path / f"{index}.jpg", file_hash=key, media_type="image"))
    synthetic = SyntheticRunner()
    runner = StageRunner(sys.executable, tmp_path)
    def many(stage, entries):
        return [synthetic.run(stage, request, scratch) for request, scratch in entries]
    with patch.object(StageRunner, "run", side_effect=synthetic.run), \
            patch.object(runner, "stage_group", side_effect=lambda stage: contextlib.nullcontext()), \
            patch.object(runner, "run_many", side_effect=many) as batch:
        results = PcEngine(store, runner).process_many("phone", items)
    assert batch.call_count == 1
    assert [r["file_hash"] for r in results] == [i["file_hash"] for i in items]
    assert all(r["all_required_stages_ok"] and r["stage_results"]["embedding"]["timing"] == "shared_batch_share" for r in results)


def test_cuda_oom_shrinks_batch_without_losing_vectors(tmp_path):
    import torch
    path = tmp_path / "frame.jpg"
    Image.new("RGB", (20, 30), "red").save(path)
    counts = []
    class Model:
        def encode(self, values, **options):
            counts.append(len(values))
            if len(values) > 2:
                raise torch.cuda.OutOfMemoryError("simulated allocation limit")
            return np.ones((len(values), options["truncate_dim"]), dtype=np.float32)
    request = {"models_dir": str(tmp_path), "config": {"embedding_device": "cuda", "embedding_dimensions": 256},
        "prepared": {"frames": [{"path": str(path), "timestamp_sec": None}]},
        "prior": {"captions": {"captions": [{"text": str(i), "start_sec": i, "end_sec": i + 1} for i in range(7)]}}}
    with patch("ai_gallery_pc.stage_worker.loaded", return_value=Model()), \
            patch.object(torch.cuda, "is_available", return_value=True), \
            patch.object(torch.cuda, "is_bf16_supported", return_value=True), \
            patch.object(torch.cuda, "reset_peak_memory_stats"), \
            patch.object(torch.cuda, "max_memory_allocated", return_value=1234), \
            patch.object(torch.cuda, "empty_cache") as released:
        result = embedding_many([request])[0]
    assert counts == [1, 7, 3, 1, 1, 1, 1, 1, 1, 1]
    assert released.call_count == 2
    assert result["batch_size"] == 1 and len(result["vectors"]) == 8
    assert [v["start_sec"] for v in result["vectors"]] == [None, *range(7)]
