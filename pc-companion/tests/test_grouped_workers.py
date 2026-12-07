"""Stage grouping must retain checkpoint, isolation and revocation behavior."""
import sys
from unittest.mock import patch

import pytest

from PIL import Image

from ai_gallery_pc.engine import PcEngine, StageRunner, STAGES
from ai_gallery_pc.store import PcStore
from tests.test_pc_backend import SyntheticRunner
from ai_gallery_pc.stage_worker import captions


def test_grouped_order_partial_retry_and_revocation(tmp_path):
    store = PcStore(tmp_path / "index.sqlite3")
    items = []
    for index in range(3):
        key = f"{index:064x}"
        store.authorize("phone", key, {})
        items.append(dict(file_path=tmp_path / f"{index}.jpg", file_hash=key, media_type="image"))
    runner = SyntheticRunner(fail="ocr")
    engine = PcEngine(store, runner)
    completed = []
    results = engine.process_many("phone", items, completed.append)
    assert completed == results
    assert [r["file_hash"] for r in results] == [i["file_hash"] for i in items]
    assert runner.calls == [stage for stage in STAGES for _ in items]
    assert all(r["stages"]["ocr"] == "failed" and r["stages"]["captions"] == "done" for r in results)
    runner.fail, runner.calls = None, []
    results = engine.process_many("phone", items)
    assert all(r["ai_upgraded"] for r in results)
    assert runner.calls == ["prepare"] * 3 + ["ocr"] * 3
    assert not list(tmp_path.glob("analysis_*"))
    # A cached result still requires current authorization.
    items[1]["authorized"] = lambda: False
    assert engine.process_many("phone", items)[1]["revoked"]


def test_serving_worker_reuses_process_and_releases_it(tmp_path):
    image = tmp_path / "photo.jpg"
    Image.new("RGB", (40, 30)).save(image)
    runner = StageRunner(sys.executable, tmp_path)
    with runner.stage_group("prepare"):
        process = runner._worker[1]
        for index in range(2):
            scratch = tmp_path / str(index)
            scratch.mkdir()
            prepared = runner.run("prepare", {"file_path": str(image), "media_type": "image"}, scratch)
            assert len(prepared["frames"]) == 1
            assert runner._worker[1] is process and process.poll() is None
    assert runner._worker is None and process.poll() == 0


def test_ollama_vision_disables_thinking_checks_digest_and_unloads(tmp_path):
    image = tmp_path / "frame.jpg"
    Image.new("RGB", (20, 20)).save(image)
    config = {"caption_backend": "ollama", "caption_model": "qwen3.5:0.8b", "caption_revision": "verified-digest",
        "caption_endpoint": "http://127.0.0.1:11434"}
    request = {"config": config, "prepared": {"frames": [{"path": str(image), "timestamp_sec": 0.5, "shot_id": 0}]}}
    calls = []
    def call(settings, route, body=None):
        calls.append((route, body))
        if route == "/api/tags":
            return {"models": [{"name": config["caption_model"], "digest": "verified-digest"}]}
        if route == "/api/chat":
            assert body["think"] is False and body["messages"][0]["images"]
            assert body["options"]["num_ctx"] == 4096
            assert body["format"]["type"] == "object"
            return {"message": {"content": '{"description":"A cat.","uncertain":true}'}, "eval_count": 10}
        return {}
    with patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=call):
        result = captions(request)
        assert result["captions"][0]["start_sec"] == 0.5
        assert calls[-1] == ("/api/generate", {"model": "qwen3.5:0.8b", "keep_alive": 0})
        config["caption_revision"] = "changed"
        with pytest.raises(RuntimeError, match="digest changed"):
            captions(request)
        assert calls[-1][0] == "/api/tags"
