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


def test_embedding_fp16_fallback_and_image_batch4_default(tmp_path):
    import torch
    from ai_gallery_pc.stage_worker import embedding_many
    paths = []
    for idx in range(5):
        p = tmp_path / f"img_{idx}.jpg"
        Image.new("RGB", (20, 20), (idx * 40, 120, 200)).save(p)
        paths.append(str(p))
    seen_model_kwargs = {}
    calls = []
    class Model:
        def encode(self, values, **options):
            calls.append((len(values), isinstance(values[0], str)))
            return np.ones((len(values), options["truncate_dim"]), dtype=np.float32)
    def fake_st(*args, **kwargs):
        seen_model_kwargs.update(kwargs.get("model_kwargs") or {})
        return Model()
    requests = [{
        "models_dir": str(tmp_path),
        "config": {"embedding_device": "cuda", "embedding_dimensions": 256},
        "prepared": {"frames": [{"path": paths[i], "timestamp_sec": None}]},
        "prior": {},
    } for i in range(5)]
    import sentence_transformers
    with patch.object(sentence_transformers, "SentenceTransformer", side_effect=fake_st), \
            patch("ai_gallery_pc.stage_worker.loaded", side_effect=lambda key, factory: factory()), \
            patch.object(torch.cuda, "is_available", return_value=True), \
            patch.object(torch.cuda, "is_bf16_supported", return_value=False), \
            patch.object(torch.cuda, "reset_peak_memory_stats"), \
            patch.object(torch.cuda, "max_memory_allocated", return_value=512):
        results = embedding_many(requests)
    assert seen_model_kwargs["dtype"] is torch.float16
    assert calls == [(4, False), (1, False)]
    assert len(results) == 5 and all(r["dimensions"] == 256 for r in results)


def test_qwen_primary_ocr_handles_scene_text_without_paddle_and_escalates_dense(tmp_path):
    frames = [{"timestamp_sec": None}, {"timestamp_sec": 0.5}]
    req = {
        "config": {"ocr_text_gate": "qwen_primary"},
        "prepared": {"frames": frames},
        "prior": {"captions": {"captions": [
            {"text": "A doorway", "start_sec": None, "end_sec": None, "has_readable_text": True, "visible_text": "36", "needs_precise_ocr": False},
            {"text": "A receipt", "start_sec": 0.5, "end_sec": 0.5, "has_readable_text": True, "visible_text": "", "needs_precise_ocr": True},
        ]}},
    }
    assert ocr_frames(req) == [frames[1]]
    scene_only = {
        "config": {"ocr_text_gate": "qwen_primary"},
        "prepared": {"frames": [frames[0]]},
        "prior": {"captions": {"captions": [req["prior"]["captions"]["captions"][0]]}},
    }
    out = ocr(scene_only)
    assert out["skip_reason"] == "qwen_handled_caption_text"
    assert len(out["ocr"]) == 1 and out["ocr"][0]["text"] == "36"
    assert out["ocr"][0]["bbox_norm"] == [0.0, 0.0, 1.0, 1.0]


def test_dual_track_pair_residency_evicts_captions_only_when_audio_present(tmp_path):
    from ai_gallery_pc.engine import PcEngine, StageRunner
    img_path = tmp_path / "a.jpg"
    vid_path = tmp_path / "b.mp4"
    img_path.write_bytes(b"img")
    vid_path.write_bytes(b"vid")

    store = PcStore(tmp_path / "index.sqlite3")
    h_img = "a" * 64
    h_vid = "b" * 64
    store.authorize("phone", h_img, {})
    store.authorize("phone", h_vid, {})
    items = [
        {"file_path": img_path, "file_hash": h_img, "media_type": "image"},
        {"file_path": vid_path, "file_hash": h_vid, "media_type": "video"},
    ]
    runner = StageRunner(sys.executable, tmp_path, {"ocr_text_gate": "caption", "gpu_co_residency": "pair"})
    events = []
    fake_vec = [1.0] + [0.0] * 767

    def fake_run_in_pool(stage, request, scratch, keep_caption_resident=False):
        events.append(("run", stage, keep_caption_resident))
        if stage == "prepare":
            ts = None if request["media_type"] == "image" else 0.0
            return {"frames": [{"path": str(img_path), "timestamp_sec": ts, "shot_id": 0}]}
        if stage == "faces":
            return {"observations": [], "model": "antelopev2"}
        if stage == "captions":
            ts = request["prepared"]["frames"][0]["timestamp_sec"]
            return {"captions": [{"text": "A scene", "start_sec": ts, "end_sec": ts, "has_readable_text": False}]}
        if stage == "ocr":
            return {"ocr": []}
        if stage == "speech":
            return {"utterances": [{"start_sec": 0.0, "end_sec": 1.0, "transcript": "hello"}], "transcript_status": "ready"}
        if stage == "embedding":
            reqs = request["requests"] if "requests" in request else [request]
            outs = [{"vectors": [{"kind": "visual", "start_sec": r["prepared"]["frames"][0]["timestamp_sec"], "end_sec": r["prepared"]["frames"][0]["timestamp_sec"], "vector": fake_vec}], "model": "g", "revision": "r"} for r in reqs]
            return outs if "requests" in request else outs[0]
        raise AssertionError(stage)

    def fake_release(stage):
        events.append(("release", stage))

    engine = PcEngine(store, runner)
    with patch.object(runner, "run_in_pool", side_effect=fake_run_in_pool), \
            patch.object(runner, "release_stage", side_effect=fake_release), \
            patch("ai_gallery_pc.engine.probe_video_has_audio", return_value=False):
        res_silent = engine.process_many("phone", [items[0], items[1]])
    assert all(r["all_required_stages_ok"] for r in res_silent)
    # Silent video must NEVER invoke Whisper in pool
    assert not any(ev[0] == "run" and ev[1] == "speech" for ev in events)

    events.clear()
    h_vid2 = "c" * 64
    store.authorize("phone", h_vid2, {})
    with patch.object(runner, "run_in_pool", side_effect=fake_run_in_pool), \
            patch.object(runner, "release_stage", side_effect=fake_release), \
            patch("ai_gallery_pc.engine.probe_video_has_audio", return_value=True):
        res_audio = engine.process_many("phone", [{"file_path": vid_path, "file_hash": h_vid2, "media_type": "video"}])
    assert res_audio[0]["all_required_stages_ok"]
    assert ("run", "speech", False) in events and ("release", "speech") in events

    # Also verify StageRunner._ensure_pool_worker "pair" eviction policy directly:
    # captions + embedding coexist, speech evicts captions but keeps embedding warm.
    class FakeProc:
        def __init__(self):
            self.stdin = type("S", (), {"close": lambda _s: None})()
        def poll(self): return None
        def wait(self, timeout=None): return 0
    r2 = StageRunner(sys.executable, tmp_path, {"caption_backend": "llamacpp", "gpu_co_residency": "pair"})
    with patch("subprocess.Popen", side_effect=lambda *a, **k: FakeProc()):
        r2._ensure_pool_worker("captions")
        r2._ensure_pool_worker("embedding")
        assert set(r2._pool) == {"captions", "embedding"}
        r2._ensure_pool_worker("speech")
        assert set(r2._pool) == {"embedding", "speech"}
        r2.release_all()


def test_antelope_faces_batches_multiple_aligned_crops():
    from ai_gallery_pc.face_onnx import AntelopeFaces
    calls = []
    class FakeDet:
        def get_inputs(self):
            return [type("In", (), {"name": "in"})()]
        def run(self, *_args):
            # Strides 8, 16, 32 on 640x640 -> (6400*2, 1600*2, 400*2)
            out = []
            for n in (12800, 3200, 800):
                s = np.zeros((n, 1), dtype=np.float32)
                if n == 800:
                    s[0, 0] = 0.95
                    s[20, 0] = 0.92
                out.append(s)
            for n in (12800, 3200, 800):
                d = np.full((n, 4), 2.5, dtype=np.float32)
                out.append(d)
            for n in (12800, 3200, 800):
                p = np.zeros((n, 10), dtype=np.float32)
                if n == 800:
                    pts = np.array([1.0, 1.0, 3.0, 1.0, 2.0, 2.0, 1.2, 3.0, 2.8, 3.0], dtype=np.float32)
                    p[0] = pts
                    p[20] = pts
                out.append(p)
            return out
    class FakeRec:
        def run(self, _out, feed):
            arr = next(iter(feed.values()))
            calls.append(tuple(arr.shape))
            vecs = np.ones((arr.shape[0], 512), dtype=np.float32)
            return [vecs]
    inst = AntelopeFaces.__new__(AntelopeFaces)
    inst.detector = FakeDet()
    inst.recognizer = FakeRec()
    inst._rec_input_name = "input.1"
    img = np.zeros((200, 200, 3), dtype=np.uint8)
    faces_out = inst.get(img)
    assert len(faces_out) == 2
    assert calls == [(2, 3, 112, 112)]
