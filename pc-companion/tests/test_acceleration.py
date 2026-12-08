"""Protect OCR recall fallbacks, embedding dimensions and independent batch recovery."""
import contextlib
import sys
from pathlib import Path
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


def test_dual_track_isolates_single_bad_prepare_without_aborting_batch(tmp_path):
    from ai_gallery_pc.engine import PcEngine, StageRunner
    bad_img = tmp_path / "bad.bin"
    good_img = tmp_path / "good.jpg"
    bad_img.write_bytes(b"not-an-image")
    Image.new("RGB", (20, 20), "blue").save(good_img)
    store = PcStore(tmp_path / "index.sqlite3")
    h_bad, h_good = "1" * 64, "2" * 64
    store.authorize("phone", h_bad, {})
    store.authorize("phone", h_good, {})
    runner = StageRunner(sys.executable, tmp_path, {"ocr_text_gate": "caption", "gpu_co_residency": "pair"})
    fake_vec = [1.0] + [0.0] * 767

    def fake_pool(stage, request, scratch, keep_caption_resident=False):
        if stage == "prepare":
            if Path(request["file_path"]).name == "bad.bin":
                raise RuntimeError("UnidentifiedImageError: cannot identify image file")
            return {"frames": [{"path": str(good_img), "timestamp_sec": None, "shot_id": 0}]}
        if stage == "faces":
            return {"observations": [], "model": "antelopev2"}
        if stage == "captions":
            return {"captions": [{"text": "Blue", "start_sec": None, "end_sec": None, "has_readable_text": False}]}
        if stage == "ocr":
            return {"ocr": []}
        if stage == "embedding":
            reqs = request["requests"] if "requests" in request else [request]
            outs = [{"vectors": [{"kind": "visual", "start_sec": None, "end_sec": None, "vector": fake_vec}], "model": "g", "revision": "r"} for _ in reqs]
            return outs if "requests" in request else outs[0]
        raise AssertionError(stage)

    engine = PcEngine(store, runner)
    with patch.object(runner, "run_in_pool", side_effect=fake_pool):
        results = engine.process_many("phone", [
            {"file_path": bad_img, "file_hash": h_bad, "media_type": "image"},
            {"file_path": good_img, "file_hash": h_good, "media_type": "image"},
        ])
    assert results[0]["stages"]["prepare"] == "failed"
    assert results[0]["stages"]["embedding"] == "failed"
    assert results[0]["all_required_stages_ok"] is False
    assert results[1]["all_required_stages_ok"] is True


def test_qwen_primary_forces_ocr_on_tables_cards_forms_and_screenshots():
    from ai_gallery_pc.stage_worker import should_force_precise_ocr
    frames = [
        {"timestamp_sec": None},
        {"timestamp_sec": 0.5},
        {"timestamp_sec": 1.0},
        {"timestamp_sec": 1.5},
        {"timestamp_sec": 2.0},
    ]
    req = {
        "file_path": "/tmp/photo_normal.jpg",
        "config": {"ocr_text_gate": "qwen_primary"},
        "prepared": {"frames": frames},
        "prior": {"captions": {"captions": [
            {"text": "A wooden doorway", "start_sec": None, "end_sec": None, "has_readable_text": True, "visible_text": "36", "needs_precise_ocr": False, "media_kind": "photo"},
            {"text": "A table displaying student enrollment records", "start_sec": 0.5, "end_sec": 0.5, "has_readable_text": True, "visible_text": "Student ID", "needs_precise_ocr": False},
            {"text": "A digital item", "start_sec": 1.0, "end_sec": 1.0, "has_readable_text": True, "visible_text": "Roll 2300030504", "needs_precise_ocr": False},
            {"text": "Page summary", "start_sec": 1.5, "end_sec": 1.5, "has_readable_text": True, "visible_text": "Home", "needs_precise_ocr": False, "media_kind": "screenshot"},
            {"text": "Cafe sign", "start_sec": 2.0, "end_sec": 2.0, "has_readable_text": True, "visible_text": "Open", "needs_precise_ocr": False, "text_status": "partial"},
        ]}},
    }
    assert ocr_frames(req) == [frames[1], frames[2], frames[3], frames[4]]
    assert should_force_precise_ocr("Screenshot_20261207.png", {"text": "Clean view", "has_readable_text": True, "visible_text": "Hi", "needs_precise_ocr": False}) is True


def test_four_layer_cartoon_symbol_face_filters(tmp_path):
    import cv2
    from ai_gallery_pc.face_onnx import is_plausible_face_geometry, looks_like_flat_graphic_or_cartoon
    from ai_gallery_pc.engine import PcEngine

    # Layer B: plausible 5-keypoint facial geometry vs swapped-eye or degenerate graphic
    valid_kps = np.array([[30, 35], [70, 35], [50, 55], [35, 78], [65, 78]], dtype=np.float32)
    assert is_plausible_face_geometry((10, 10, 110, 120), valid_kps, 0.85) is True
    swapped_kps = np.array([[70, 35], [30, 35], [50, 55], [35, 78], [65, 78]], dtype=np.float32)
    assert is_plausible_face_geometry((10, 10, 110, 120), swapped_kps, 0.85) is False
    assert is_plausible_face_geometry((10, 10, 110, 120), valid_kps, 0.60) is False

    # Layer C: flat vector Gemini-style head symbol vs shaded photographic skin texture
    gem = np.full((112, 112, 3), (32, 31, 30), dtype=np.uint8)
    cv2.circle(gem, (56, 56), 38, (244, 133, 66), -1)
    cv2.circle(gem, (42, 48), 5, (255, 255, 255), -1)
    cv2.circle(gem, (70, 48), 5, (255, 255, 255), -1)
    assert looks_like_flat_graphic_or_cartoon(gem) is True

    y, x = np.mgrid[0:112, 0:112]
    r = np.sqrt((x - 56) ** 2 + (y - 56) ** 2) / 60.0
    real = np.clip(200 - r * 70, 30, 255)
    bgr = np.stack([real * 0.72, real * 0.84, real], axis=-1)
    rng = np.random.default_rng(7)
    bgr = np.clip(bgr + rng.normal(0, 4.0, bgr.shape), 0, 255).astype(np.uint8)
    assert looks_like_flat_graphic_or_cartoon(bgr) is False

    # Layer D + raw_norm cluster guard in PcStore.ingest_faces
    assert PcEngine._caption_indicates_nonhuman_cartoon({"captions": [{"text": "A cartoon mascot with a Gemini head symbol", "is_illustrated_or_cartoon": True}]}) is True
    assert PcEngine._caption_indicates_nonhuman_cartoon({"captions": [{"text": "Two men smiling beside a cartoon graphic"}]}) is False

    store = PcStore(tmp_path / "faces.sqlite3")
    g1 = store.authorize("phone", "1" * 64, {})
    g2 = store.authorize("phone", "2" * 64, {})
    g3 = store.authorize("phone", "3" * 64, {})
    # Real face creates a cluster
    confirmed = store.ingest_faces("phone", "1" * 64, "m", [{"signature": [1, 0, 0], "bbox_norm": [0.1, 0.1, 0.4, 0.5], "quality": 0.88, "raw_norm": 22.5}], g1)
    assert len(confirmed) == 1
    # Illustrated scene does NOT mint a brand-new person cluster for an unknown vector
    assert store.ingest_faces("phone", "2" * 64, "m", [{"signature": [0, 1, 0], "bbox_norm": [0.1, 0.1, 0.4, 0.5], "quality": 0.85, "raw_norm": 20.0, "illustrated_scene": True}], g2) == []
    # Low raw_norm (< 16.0) cannot mint a brand-new cluster
    assert store.ingest_faces("phone", "3" * 64, "m", [{"signature": [0, 0, 1], "bbox_norm": [0.1, 0.1, 0.4, 0.5], "quality": 0.90, "raw_norm": 8.5}], g3) == []


def test_load_oriented_image_rgb_uses_pyav_fallback(tmp_path):
    from PIL import UnidentifiedImageError
    from ai_gallery_pc.stage_worker import _load_oriented_image_rgb

    raw_file = tmp_path / "heic_like.bin"
    raw_file.write_bytes(b"placeholder")
    fake_frame = type("F", (), {"to_image": lambda _s: Image.new("RGB", (32, 24), "green")})()

    class FakeContainer:
        def __enter__(self): return self
        def __exit__(self, *a): return False
        def decode(self, video=0): return iter([fake_frame])

    with patch("PIL.Image.open", side_effect=UnidentifiedImageError("cannot identify")), \
            patch("cv2.imread", return_value=None), \
            patch("av.open", return_value=FakeContainer()):
        decoded = _load_oriented_image_rgb(raw_file, retries=1)
    assert decoded.size == (32, 24)


def test_stale_empty_probe_batches_pruned_before_429_limit(tmp_path, monkeypatch):
    import importlib
    import time
    from ai_gallery_pc import server
    monkeypatch.setenv("AI_GALLERY_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("AI_GALLERY_SKIP_VENV", "1")
    importlib.reload(server)
    member_id = "mem_probe_test"
    now = time.time()
    with server.BATCHES_LOCK:
        server.BATCHES.clear()
        for i in range(server.MAX_OPEN_BATCHES_PER_MEMBER + 2):
            server.BATCHES[f"probe_old_{i}"] = {
                "member_id": member_id,
                "state": "uploading",
                "files": {},
                "active_uploads": 0,
                "created_at": now - 120.0,
                "updated_at": now - 120.0,
            }
        # Fresh non-empty batch must NOT be pruned
        server.BATCHES["b_image_keep"] = {
            "member_id": member_id,
            "state": "uploading",
            "files": {"a" * 64: {"bytes_received": 100}},
            "active_uploads": 0,
            "created_at": now - 120.0,
            "updated_at": now - 120.0,
        }
        pruned = server._prune_stale_probe_batches_locked(member_id=member_id, exclude_batch_id="probe_new")
    assert pruned == server.MAX_OPEN_BATCHES_PER_MEMBER + 2
    assert "b_image_keep" in server.BATCHES


def test_backlog_triggered_gpu_ocr_draining_and_eviction_order(tmp_path, monkeypatch):
    from ai_gallery_pc import telemetry

    telemetry.configure_telemetry(tmp_path)
    gpu_py = tmp_path / "fake_gpu_py.exe"
    gpu_py.write_text("stub", encoding="utf-8")

    img = tmp_path / "doc.jpg"
    img.write_bytes(b"img")
    store = PcStore(tmp_path / "idx.sqlite3")
    h1 = "d" * 64
    store.authorize("phone", h1, {})

    events_order = []
    fake_vec = [1.0] + [0.0] * 767

    class BurstRunner(StageRunner):
        def __init__(self, config=None):
            super().__init__(sys.executable, tmp_path, config=config)
            self.evictions = []
            self.released = []

        def evict_all_gpu(self, reason="manual"):
            events_order.append(("evict_all_gpu", reason))
            self.evictions.append(reason)

        def release_stage(self, stage):
            events_order.append(("release_stage", stage))
            self.released.append(stage)

        def run_in_pool(self, stage, request, scratch, keep_caption_resident=False, config_overrides=None):
            events_order.append((stage, config_overrides))
            if stage == "prepare":
                return {
                    "frames": [{"path": str(img), "timestamp_sec": float(i), "shot_id": 0} for i in range(4)],
                    "duration_sec": 3.0,
                }
            if stage == "faces":
                return {"observations": [], "model": "antelopev2"}
            if stage == "captions":
                return {
                    "captions": [
                        {"text": "Dense table", "start_sec": float(i), "end_sec": float(i), "has_readable_text": True, "needs_precise_ocr": True}
                        for i in range(4)
                    ]
                }
            if stage == "speech":
                return {"utterances": [], "transcript_status": "silent"}
            if stage == "ocr_gpu":
                assert config_overrides == {"ocr_device": "gpu:0"}
                return {
                    "ocr": [{"text": "ROW 1", "confidence": 0.99, "language": "en", "bbox_norm": [0, 0, 1, 1], "timestamp_sec": 0.0}],
                    "languages": ["en"], "model": "PP-OCRv5", "device": "gpu", "frames_detected": 4, "boxes_count": 1,
                }
            if stage == "embedding":
                reqs = request["requests"] if "requests" in request else [request]
                outs = [{"vectors": [{"kind": "visual", "start_sec": 0.0, "end_sec": 0.0, "vector": fake_vec}], "model": "g", "revision": "r"} for _ in reqs]
                return outs if "requests" in request else outs[0]
            raise AssertionError(stage)

    config = {
        "heterogeneous_pipeline": True,
        "ocr_text_gate": "qwen_primary",
        "ocr_device": "auto",
        "ocr_gpu_threshold": 3,  # 4 frames >= 3 -> triggers GPU burst
        "ocr_gpu_python": str(gpu_py),
    }
    engine = PcEngine(store, BurstRunner(config=config))
    out = engine.process_many("phone", [{"file_path": str(img), "file_hash": h1, "media_type": "video", "input_kind": "original"}])
    assert out[0]["stages"]["ocr"] == "done"
    assert out[0]["stage_results"]["ocr"]["device"] == "gpu"

    evict_pos = next(i for i, e in enumerate(events_order) if e[0] == "evict_all_gpu")
    gpu_ocr_pos = next(i for i, e in enumerate(events_order) if e[0] == "ocr_gpu")
    rel_ocr_pos = next(i for i, e in enumerate(events_order) if e == ("release_stage", "ocr_gpu"))
    emb_pos = next(i for i, e in enumerate(events_order) if e[0] == "embedding")
    assert evict_pos < gpu_ocr_pos < rel_ocr_pos < emb_pos

    rec_events = telemetry.get_recent_events(limit=100, work_dir=tmp_path)
    names = [e["event"] for e in rec_events]
    assert "ocr_routing_decision" in names
    assert "gpu_ocr_burst_start" in names
    assert "gpu_ocr_burst_end" in names
    routing = next(e for e in rec_events if e["event"] == "ocr_routing_decision")
    assert routing["route"] == "gpu_burst" and routing["queued_frames"] == 4


def test_subthreshold_ocr_stays_on_cpu_without_gpu_eviction(tmp_path):
    from ai_gallery_pc import telemetry

    telemetry.configure_telemetry(tmp_path)
    gpu_py = tmp_path / "fake_gpu_py.exe"
    gpu_py.write_text("stub", encoding="utf-8")

    img = tmp_path / "small.jpg"
    img.write_bytes(b"img")
    store = PcStore(tmp_path / "idx.sqlite3")
    h1 = "e" * 64
    store.authorize("phone", h1, {})

    seen_stages = []
    fake_vec = [1.0] + [0.0] * 767

    class CpuPreferredRunner(StageRunner):
        def __init__(self, config=None):
            super().__init__(sys.executable, tmp_path, config=config)

        def evict_all_gpu(self, reason="manual"):
            pass

        def release_stage(self, stage):
            pass

        def run_in_pool(self, stage, request, scratch, keep_caption_resident=False, config_overrides=None):
            seen_stages.append(stage)
            if stage == "prepare":
                return {"frames": [{"path": str(img), "timestamp_sec": None, "shot_id": 0}], "duration_sec": 0}
            if stage == "faces":
                return {"observations": [], "model": "antelopev2"}
            if stage == "captions":
                return {"captions": [{"text": "Table", "start_sec": None, "end_sec": None, "has_readable_text": True, "needs_precise_ocr": True}]}
            if stage == "ocr":
                return {"ocr": [], "device": "cpu"}
            if stage == "embedding":
                return {"vectors": [{"kind": "visual", "start_sec": None, "end_sec": None, "vector": fake_vec}], "model": "g", "revision": "r"}
            raise AssertionError(stage)

    config = {
        "heterogeneous_pipeline": True,
        "ocr_text_gate": "qwen_primary",
        "ocr_device": "auto",
        "ocr_gpu_threshold": 30,  # 1 frame < 30 -> stays on CPU
        "ocr_gpu_python": str(gpu_py),
    }
    engine = PcEngine(store, CpuPreferredRunner(config=config))
    out = engine.process_many("phone", [{"file_path": str(img), "file_hash": h1, "media_type": "image", "input_kind": "original"}])
    assert out[0]["stages"]["ocr"] == "done"
    assert "ocr" in seen_stages and "ocr_gpu" not in seen_stages


def test_gpu_ocr_failure_falls_back_cleanly_to_cpu(tmp_path):
    from ai_gallery_pc import telemetry
    from ai_gallery_pc.engine import StageUnavailable

    telemetry.configure_telemetry(tmp_path)
    gpu_py = tmp_path / "fake_gpu_py.exe"
    gpu_py.write_text("stub", encoding="utf-8")

    img = tmp_path / "fallback.jpg"
    img.write_bytes(b"img")
    store = PcStore(tmp_path / "idx.sqlite3")
    h1 = "f" * 64
    store.authorize("phone", h1, {})
    fake_vec = [1.0] + [0.0] * 767

    class FailingGpuOcrRunner(StageRunner):
        def __init__(self, config=None):
            super().__init__(sys.executable, tmp_path, config=config)

        def evict_all_gpu(self, reason="manual"):
            pass

        def release_stage(self, stage):
            pass

        def run_in_pool(self, stage, request, scratch, keep_caption_resident=False, config_overrides=None):
            if stage == "prepare":
                return {"frames": [{"path": str(img), "timestamp_sec": None, "shot_id": 0}], "duration_sec": 0}
            if stage == "faces":
                return {"observations": [], "model": "antelopev2"}
            if stage == "captions":
                return {"captions": [{"text": "Form", "start_sec": None, "end_sec": None, "has_readable_text": True, "needs_precise_ocr": True}]}
            if stage == "ocr_gpu":
                raise StageUnavailable("CUDA out of memory during GPU OCR")
            if stage == "ocr":
                return {"ocr": [{"text": "OK", "confidence": 0.9, "language": "en", "bbox_norm": [0, 0, 1, 1], "timestamp_sec": None}], "device": "cpu"}
            if stage == "embedding":
                return {"vectors": [{"kind": "visual", "start_sec": None, "end_sec": None, "vector": fake_vec}], "model": "g", "revision": "r"}
            raise AssertionError(stage)

    config = {
        "heterogeneous_pipeline": True,
        "ocr_text_gate": "qwen_primary",
        "ocr_device": "gpu",
        "ocr_gpu_threshold": 1,
        "ocr_gpu_python": str(gpu_py),
    }
    engine = PcEngine(store, FailingGpuOcrRunner(config=config))
    out = engine.process_many("phone", [{"file_path": str(img), "file_hash": h1, "media_type": "image", "input_kind": "original"}])
    assert out[0]["stages"]["ocr"] == "done"
    assert not any(err.startswith("ocr:") for err in out[0]["errors"])
    names = [e["event"] for e in telemetry.get_recent_events(limit=50, work_dir=tmp_path)]
    assert "ocr_gpu_fallback_to_cpu" in names


def test_telemetry_jsonl_rotating_log_and_api_settings_fields(tmp_path, monkeypatch):
    import importlib
    from fastapi.testclient import TestClient
    from ai_gallery_pc import server, telemetry

    monkeypatch.setenv("AI_GALLERY_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("AI_GALLERY_SKIP_VENV", "1")
    importlib.reload(server)
    telemetry.configure_telemetry(tmp_path)
    telemetry.emit_event("test_telemetry_probe", work_dir=tmp_path, detail="ok", metric=42)

    paths = telemetry.telemetry_paths(tmp_path)
    assert Path(paths["jsonl"]).is_file()
    assert Path(paths["text_log"]).is_file()
    assert "test_telemetry_probe" in Path(paths["text_log"]).read_text(encoding="utf-8")

    gpu_py = tmp_path / "ocr_gpu.exe"
    gpu_py.write_text("stub", encoding="utf-8")
    with TestClient(server.ui_app) as client:
        hdrs = {
            "X-Dashboard-Token": server.DASHBOARD_TOKEN,
            "Origin": f"http://127.0.0.1:{server.UI_PORT}",
            "Host": f"127.0.0.1:{server.UI_PORT}",
        }
        tel = client.get("/api/telemetry?limit=20", headers=hdrs)
        assert tel.status_code == 200
        assert any(e["event"] == "test_telemetry_probe" for e in tel.json()["events"])

        save = client.post(
            "/api/settings",
            headers=hdrs,
            json={
                "caption_backend": "ollama",
                "caption_endpoint": "http://127.0.0.1:11434",
                "ocr_device": "auto",
                "ocr_gpu_threshold": 30,
                "ocr_gpu_python": str(gpu_py),
            },
        )
        assert save.status_code == 200, save.text



