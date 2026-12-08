"""Tests for PC Companion error recovery, crash recovery, handle cleanup, and self-healing."""
import io
import json
import os
import threading
import urllib.error
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import numpy as np
import pytest
from fastapi.testclient import TestClient

from ai_gallery_pc.engine import StageRunner, StageUnavailable
from ai_gallery_pc.stage_worker import _caption_requests, _load_oriented_image_rgb, _prepare, ollama_session
from tests.test_pc_backend import drain_one, pc, store


def test_reap_failed_cleanup_pending_transitions_to_failed_not_acked(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    bid_fail = "b_fail_cleanup"
    tdir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid_fail
    tdir.mkdir(parents=True, exist_ok=True)
    (tdir / "file.bin").write_bytes(b"data")

    with pc.BATCHES_LOCK:
        pc.BATCHES[bid_fail] = {
            "member_id": member["member_id"],
            "state": "cleanup_pending",
            "error": "Stage boom",
            "delta_sha256": None,
            "files": {"a" * 64: {"path": str(tdir / "file.bin"), "bytes_received": 4, "total_bytes": 4}},
            "cleanup_files": {},
            "total_batch_bytes": 4,
            "created_at": 1000.0,
            "updated_at": 1000.0,
        }

    cleaned = pc.reap_expired_batches()
    assert cleaned >= 1
    assert pc.BATCHES[bid_fail]["state"] == "failed"
    assert pc.BATCHES[bid_fail]["error"] == "Stage boom"
    assert not tdir.exists()
    with pc.PC_STORE.connection() as db:
        assert db.execute("SELECT count(*) FROM receipts WHERE batch=?", (bid_fail,)).fetchone()[0] == 0


def test_sync_ack_discards_empty_uploading_probe_but_rejects_nonempty_uploading(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as client:
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": "probe_empty_1"}).status_code == 200
        ack_probe = client.post("/sync/ack", headers=headers, json={"batch_id": "probe_empty_1", "delta_sha256": ""})
        assert ack_probe.status_code == 200
        assert ack_probe.json()["cleaned"] is True
        assert "probe_empty_1" not in pc.BATCHES

        assert client.post("/sync/handshake", headers=headers, json={"batch_id": "batch_nonempty"}).status_code == 200
        pc.BATCHES["batch_nonempty"]["files"] = {"a" * 64: {"path": "x", "bytes_received": 1, "total_bytes": 1}}
        ack_nonempty = client.post("/sync/ack", headers=headers, json={"batch_id": "batch_nonempty", "delta_sha256": ""})
        assert ack_nonempty.status_code == 409


def test_trigger_upgrade_preserves_staged_edits_when_apply_edits_fails(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as client:
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": "batch_edits_1"}).status_code == 200
        up = client.post(
            "/sync/upload-edits",
            headers=headers,
            json={
                "batch_id": "batch_edits_1",
                "page_index": 0,
                "page_total": 1,
                "people_edits": [{"person_uuid": "p1", "edit_revision": 1, "display_name": "Alice"}],
            },
        )
        assert up.status_code == 200

        # Force invalid decision edit in trigger-upgrade -> 400
        trig = client.post(
            "/sync/trigger-upgrade",
            headers=headers,
            json={
                "batch_id": "batch_edits_1",
                "media_items": [],
                "correction_edits": [{"correction_uuid": "bad_corr", "action": "invalid_action", "edit_revision": 1}],
            },
        )
        assert trig.status_code == 400
        staged_dir = pc.PROFILES_DIR / member["member_id"] / "staged_edits_batch_edits_1"
        assert staged_dir.exists() and (staged_dir / "page_00000.json").exists()


def test_family_worker_loop_survives_ledger_save_error_and_processes_next_batch(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    b1, b2 = "b_worker_err_1", "b_worker_ok_2"
    for bid in (b1, b2):
        d = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid
        d.mkdir(parents=True, exist_ok=True)
        fp = d / "a.bin"
        fp.write_bytes(b"img")
        pc.BATCHES[bid] = {
            "member_id": member["member_id"],
            "state": "queued",
            "files": {"a" * 64: {"path": str(fp), "bytes_received": 3, "total_bytes": 3, "complete": True, "sha256_verified": True}},
            "media_meta": {"a" * 64: {"file_hash": "a" * 64, "media_type": "image", "input_kind": "original"}},
            "media_meta_explicit": True,
            "revoked_hashes": [],
            "created_at": 1.0,
            "updated_at": 1.0,
        }

    call_count = 0

    class FlakyOncePipeline:
        def available_models(self):
            return []

        def process_pc_batch(self, library_id, items, on_complete=None, on_stage_progress=None):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                raise RuntimeError("transient gpu error")
            return [{"file_hash": it["file_hash"], "ai_upgraded": False, "stage_results": {}} for it in items]

    orig_save = pc._save_batches_ledger_locked
    failed_save_once = {"done": False}

    def flaky_save():
        if call_count == 1 and not failed_save_once["done"] and pc.BATCHES[b1].get("state") == "failed":
            failed_save_once["done"] = True
            raise OSError("transient ledger write lock")
        return orig_save()

    pc.JOB_QUEUE.put(b1)
    pc.JOB_QUEUE.put(b2)
    with patch.object(pc, "PIPELINE", FlakyOncePipeline()), patch.object(pc, "_save_batches_ledger_locked", side_effect=flaky_save):
        drain_one(pc)
        drain_one(pc)

    assert pc.BATCHES[b1]["state"] == "failed"
    assert pc.BATCHES[b2]["state"] == "ready"


def test_atomic_write_json_retries_windows_permission_error_and_cleans_tmp(pc, tmp_path):
    target = tmp_path / "ledger.json"
    attempts = 0
    real_replace = os.replace

    def flaky_replace(src, dst):
        nonlocal attempts
        attempts += 1
        if attempts < 3:
            raise PermissionError("transient av lock")
        return real_replace(src, dst)

    with patch("ai_gallery_pc.server.os.replace", side_effect=flaky_replace):
        pc._atomic_write_json(target, {"ok": True})
    assert json.loads(target.read_text(encoding="utf-8")) == {"ok": True}
    assert attempts == 3
    assert list(tmp_path.glob("*.tmp")) == []

    # Persistent failure must clean up the .tmp file
    with patch("ai_gallery_pc.server.os.replace", side_effect=PermissionError("perm denied")):
        with pytest.raises(PermissionError):
            pc._atomic_write_json(target, {"ok": False})
    assert list(tmp_path.glob("*.tmp")) == []


def test_recover_interrupted_tasks_marks_only_running_tasks_failed(store):
    store.authorize("lib1", "a" * 64, {})
    store.begin("lib1", "a" * 64, "faces", {"v": 1})
    store.begin("lib1", "a" * 64, "ocr", {"v": 1})
    gen = store.generation("lib1", "a" * 64)
    store.finish("lib1", "a" * 64, "ocr", {"v": 1}, gen, result={"ocr": []})

    recovered = store.recover_interrupted_tasks()
    assert recovered == 1
    tasks = {t["stage"]: t for t in store.recent_tasks("lib1")}
    assert tasks["faces"]["status"] == "failed"
    assert "Interrupted" in (tasks["faces"]["error"] or "")
    assert tasks["ocr"]["status"] == "done"


def test_stage_runner_evict_closes_log_file_and_recovers_dead_pool_worker(tmp_path):
    runner = StageRunner("python", tmp_path, {"caption_backend": "llamacpp"})
    scratch = tmp_path / "scratch"
    scratch.mkdir()

    dead_proc = SimpleNamespace(
        stdin=io.StringIO(),
        poll=lambda: None,
        wait=lambda timeout=None: 0,
        kill=lambda: None,
    )
    # Close dead_proc.stdin so write raises ValueError/OSError on attempt 0
    dead_proc.stdin.close()

    resp_written = {"count": 0}
    live_stdin = io.StringIO()

    def live_poll():
        # Once request is written, write response.json synchronously via poll hook
        resp_file = scratch / "ocr" / "response.json"
        if not resp_file.exists():
            resp_file.parent.mkdir(parents=True, exist_ok=True)
            resp_file.write_text(json.dumps({"result": {"ocr": [{"text": "ok"}]}}), encoding="utf-8")
            resp_written["count"] += 1
        return None

    live_proc = SimpleNamespace(
        stdin=live_stdin,
        poll=live_poll,
        wait=lambda timeout=None: 0,
        kill=lambda: None,
    )

    log1 = tmp_path / "w1.log"
    log_handle_1 = log1.open("w", encoding="utf-8")
    cleaned = {"called": False}
    tmp_dir_1 = SimpleNamespace(cleanup=lambda: cleaned.__setitem__("called", True))
    tmp_dir_2 = SimpleNamespace(cleanup=lambda: None)

    runner._pool["ocr"] = (dead_proc, tmp_dir_1, threading.Lock(), log_handle_1)
    log_handle_2 = (tmp_path / "w2.log").open("w", encoding="utf-8")

    # Simulate _run_on_process seeing OSError on dead_proc, then _ensure_pool_worker spawning live_proc
    orig_ensure = runner._ensure_pool_worker

    def fake_ensure(stage):
        if stage in runner._pool:
            return runner._pool[stage]
        entry = (live_proc, tmp_dir_2, threading.Lock(), log_handle_2)
        runner._pool[stage] = entry
        return entry

    with patch.object(runner, "_ensure_pool_worker", side_effect=fake_ensure):
        # dead_proc.stdin is closed -> ValueError in StringIO; patch stdin.write to raise BrokenPipeError
        dead_proc.stdin = SimpleNamespace(write=lambda _s: (_ for _ in ()).throw(BrokenPipeError("broken")), flush=lambda: None, close=lambda: None)
        res = runner.run_in_pool("ocr", {"prepared": {"frames": []}}, scratch)

    assert res == {"ocr": [{"text": "ok"}]}
    assert log_handle_1.closed is True
    assert cleaned["called"] is True
    log_handle_2.close()


def test_stage_group_and_ollama_session_ignore_unload_failures(tmp_path):
    runner = StageRunner("python", tmp_path, {"caption_backend": "ollama", "caption_model": "qwen3.5:0.8b"})
    fake_proc = SimpleNamespace(stdin=io.StringIO(), wait=lambda timeout=None: 0, poll=lambda: 0, kill=lambda: None)
    with patch("ai_gallery_pc.engine.subprocess.Popen", return_value=fake_proc), \
         patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=urllib.error.URLError("offline")):
        with runner.stage_group("captions"):
            pass

    # ollama_session must not mask caller exceptions if keep_alive=0 fails
    def fake_ollama_call(cfg, route, body=None):
        if route == "/api/tags":
            return {"models": [{"name": "qwen3.5:0.8b", "digest": "rev1"}]}
        raise urllib.error.URLError("ollama died")

    with patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=fake_ollama_call):
        with pytest.raises(ValueError, match="original boom"):
            with ollama_session({"caption_model": "qwen3.5:0.8b", "caption_revision": "rev1"}):
                raise ValueError("original boom")


def test_caption_timeout_raises_runtime_error_not_unavailable(tmp_path):
    img_path = tmp_path / "a.jpg"
    from PIL import Image
    Image.new("RGB", (32, 32), "red").save(img_path)

    req = {
        "prepared": {"frames": [{"path": str(img_path), "timestamp_sec": None, "shot_id": 0}]},
        "config": {"caption_backend": "ollama", "caption_endpoint": "http://127.0.0.1:11434"},
    }
    with patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=TimeoutError("timed out")):
        with pytest.raises(RuntimeError) as exc_info:
            _caption_requests(req)
        assert not isinstance(exc_info.value, StageUnavailable)
        assert type(exc_info.value).__name__ != "Unavailable"


def test_image_loader_falls_back_to_cv2_on_oserror_and_video_prepare_falls_back_to_ffmpeg(tmp_path):
    # Truncated/corrupt PIL open -> OSError -> cv2 fallback succeeds
    img_path = tmp_path / "test.png"
    import cv2
    cv2.imwrite(str(img_path), np.zeros((32, 32, 3), dtype=np.uint8))

    with patch("PIL.Image.open", side_effect=OSError("truncated image stream")):
        loaded_img = _load_oriented_image_rgb(img_path, retries=1)
        assert loaded_img.size == (32, 32)

    # VideoCapture.isOpened() == False -> falls back to ffmpeg_frames
    vid_path = tmp_path / "clip.mp4"
    vid_path.write_bytes(b"fake")
    scratch = tmp_path / "sc"
    scratch.mkdir()

    import contextlib
    import sys
    fake_cap = SimpleNamespace(isOpened=lambda: False, release=lambda: None)
    fake_vstream = SimpleNamespace(width=128, height=96)
    fake_container = SimpleNamespace(streams=SimpleNamespace(video=[fake_vstream]))

    def fake_ffmpeg_frames(*_args, **_kwargs):
        yield np.zeros((96, 128, 3), dtype=np.uint8), 0.0
        yield np.zeros((96, 128, 3), dtype=np.uint8), 0.6

    fake_av = SimpleNamespace(open=lambda *_a, **_k: contextlib.nullcontext(fake_container))
    with patch("cv2.VideoCapture", return_value=fake_cap), \
         patch.dict(sys.modules, {"av": fake_av, "scenedetect": SimpleNamespace(detect=lambda *_a, **_k: (_ for _ in ()).throw(RuntimeError("no backend")), AdaptiveDetector=lambda: None)}), \
         patch("ai_gallery_pc.stage_worker.ffmpeg_executable", return_value="ffmpeg"), \
         patch("ai_gallery_pc.media_decode.ffmpeg_frames", side_effect=fake_ffmpeg_frames):
        prepared = _prepare({"media_type": "video", "file_path": str(vid_path), "scratch": str(scratch)})

    assert prepared["timestamp_source"] == "ffmpeg_best_effort_presentation_time"
    assert len(prepared["frames"]) == 2


def test_prepare_zero_opencv_frames_and_media_decode_na_pts(tmp_path):
    # OpenCV isOpened()=True with 0x0 dims and 0 frames must probe av dims & fall back to ffmpeg_frames
    vid_path = tmp_path / "empty_ocv.mp4"
    vid_path.write_bytes(b"fake")
    scratch = tmp_path / "sc2"
    scratch.mkdir()

    import contextlib
    import sys
    fake_cap = SimpleNamespace(isOpened=lambda: True, get=lambda _p: 0, read=lambda: (False, None), release=lambda: None)
    fake_vstream = SimpleNamespace(width=160, height=120)
    fake_container = SimpleNamespace(streams=SimpleNamespace(video=[fake_vstream]))

    def fake_ffmpeg_frames(*_args, **_kwargs):
        yield np.zeros((120, 160, 3), dtype=np.uint8), 0.0

    fake_av = SimpleNamespace(open=lambda *_a, **_k: contextlib.nullcontext(fake_container))
    with patch("cv2.VideoCapture", return_value=fake_cap), \
         patch.dict(sys.modules, {"av": fake_av, "scenedetect": SimpleNamespace(detect=lambda *_a, **_k: [], AdaptiveDetector=lambda: None)}), \
         patch("ai_gallery_pc.stage_worker.ffmpeg_executable", return_value="ffmpeg"), \
         patch("ai_gallery_pc.media_decode.ffmpeg_frames", side_effect=fake_ffmpeg_frames):
        prepared = _prepare({"media_type": "video", "file_path": str(vid_path), "scratch": str(scratch)})

    assert prepared["timestamp_source"] == "ffmpeg_best_effort_presentation_time"
    assert prepared["width"] == 160 and prepared["height"] == 120

    # media_decode.ffmpeg_frames rejects 0x0 dimensions cleanly and survives pts_time:N/A without crashing reader thread
    from ai_gallery_pc.media_decode import ffmpeg_frames
    with pytest.raises(RuntimeError, match="Invalid video dimensions"):
        list(ffmpeg_frames(vid_path, scratch, "ffmpeg", 0, 0))

    fake_proc = SimpleNamespace(
        stdout=io.BytesIO(b"\x00" * (4 * 4 * 3)),
        stderr=io.BytesIO(b"[Parsed_showinfo_1] n:0 pts:NOPTS pts_time:N/A\n"),
        poll=lambda: 0,
        wait=lambda timeout=None: 0,
        kill=lambda: None,
    )
    with patch("ai_gallery_pc.media_decode.subprocess.Popen", return_value=fake_proc):
        with pytest.raises(RuntimeError, match="monotonic presentation timestamps"):
            list(ffmpeg_frames(vid_path, scratch, "ffmpeg", 4, 4))


def test_caption_http_500_raises_runtime_error_not_unavailable(tmp_path):
    img_path = tmp_path / "a.jpg"
    from PIL import Image
    Image.new("RGB", (32, 32), "blue").save(img_path)
    req = {
        "prepared": {"frames": [{"path": str(img_path), "timestamp_sec": None, "shot_id": 0}]},
        "config": {"caption_backend": "ollama", "caption_endpoint": "http://127.0.0.1:11434"},
    }
    err500 = urllib.error.HTTPError("http://127.0.0.1:11434/api/chat", 500, "Internal", {}, None)
    with patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=err500):
        with pytest.raises(RuntimeError) as exc_info:
            _caption_requests(req)
        assert type(exc_info.value).__name__ == "RuntimeError"

    err404 = urllib.error.HTTPError("http://127.0.0.1:11434/api/chat", 404, "Not Found", {}, None)
    with patch("ai_gallery_pc.stage_worker.ollama_call", side_effect=err404):
        with pytest.raises(RuntimeError) as exc_info2:
            _caption_requests(req)
        assert type(exc_info2.value).__name__ == "Unavailable"


def test_server_sync_ack_explicit_cancel_and_ready_without_delta_recovery(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    bid = "b_cancel_nonempty"
    tdir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid
    tdir.mkdir(parents=True, exist_ok=True)
    fp = tdir / ("a" * 64 + ".bin")
    fp.write_bytes(b"partial")

    with pc.BATCHES_LOCK:
        pc.BATCHES[bid] = {
            "member_id": member["member_id"],
            "state": "uploading",
            "files": {"a" * 64: {"path": str(fp), "bytes_received": 7, "total_bytes": 10}},
            "cleanup_files": {},
            "total_batch_bytes": 7,
            "active_uploads": 0,
            "created_at": 100.0,
            "updated_at": 100.0,
        }

    with TestClient(pc.sync_app) as client:
        # Without cancel=True, still 409; with cancel=True, wipes files and discards batch
        assert client.post("/sync/ack", headers=headers, json={"batch_id": bid, "delta_sha256": ""}).status_code == 409
        cancelled = client.post("/sync/ack", headers=headers, json={"batch_id": bid, "delta_sha256": "", "cancel": True})
        assert cancelled.status_code == 200
        assert cancelled.json()["cleaned"] is True
        assert bid not in pc.BATCHES
        assert not tdir.exists()

    # Corrupt 'ready' ledger entry missing result_delta heals to 'failed' on _load_batches_ledger
    pc._atomic_write_json(
        pc.BATCHES_LEDGER_FILE,
        {
            "b_corrupt_ready": {
                "member_id": member["member_id"],
                "state": "ready",
                "result_delta": None,
                "delta_sha256": None,
                "files": {},
                "created_at": 100.0,
                "updated_at": 100.0,
            }
        },
    )
    pc.BATCHES.clear()
    pc._load_batches_ledger()
    assert pc.BATCHES["b_corrupt_ready"]["state"] == "failed"


def test_sync_handshake_prunes_recent_empty_probes_when_limit_reached(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    import time
    now = time.time()
    with pc.BATCHES_LOCK:
        for i in range(pc.MAX_OPEN_BATCHES_PER_MEMBER):
            pc.BATCHES[f"probe_recent_{i}"] = {
                "member_id": member["member_id"],
                "state": "uploading",
                "files": {},
                "active_uploads": 0,
                "created_at": now - 5.0,
                "updated_at": now - 5.0,
            }
    with TestClient(pc.sync_app) as client:
        resp = client.post("/sync/handshake", headers=headers, json={"batch_id": "probe_fresh_one"})
        assert resp.status_code == 200
        assert "probe_fresh_one" in pc.BATCHES


def test_engine_process_survives_missing_parent_dir_and_closed_stdin(tmp_path):
    from ai_gallery_pc.engine import PcEngine
    from ai_gallery_pc.store import PcStore

    st = PcStore(tmp_path / "pc.sqlite3")
    runner = StageRunner("python", tmp_path, {"caption_backend": "llamacpp"})
    engine = PcEngine(st, runner)
    st.authorize("lib1", "a" * 64, {})

    missing_file = tmp_path / "deleted_dir" / "missing.jpg"
    res = engine.process("lib1", missing_file, "a" * 64, "image")
    assert res["ai_upgraded"] is False
    assert res["stages"]["prepare"] == "failed"

    # Closed stdin in _evict_stage_locked must not leak log_file or tmp_dir
    closed_stdin = io.StringIO()
    closed_stdin.close()
    fake_proc = SimpleNamespace(stdin=closed_stdin, poll=lambda: 0, wait=lambda timeout=None: 0, kill=lambda: None)
    log_h = (tmp_path / "evict.log").open("w", encoding="utf-8")
    cleaned = {"ok": False}
    runner._pool["ocr"] = (fake_proc, SimpleNamespace(cleanup=lambda: cleaned.__setitem__("ok", True)), threading.Lock(), log_h)
    runner.release_stage("ocr")
    assert log_h.closed is True
    assert cleaned["ok"] is True


def _reload_pc_server(tmp_path, monkeypatch):
    import importlib
    import sys

    monkeypatch.setenv("AI_GALLERY_SKIP_VENV", "1")
    monkeypatch.setenv("AI_GALLERY_DATA_DIR", str(tmp_path / "backend"))
    sys.modules.pop("ai_gallery_pc.server", None)
    mod = importlib.import_module("ai_gallery_pc.server")
    mod.PC_STORE.recover_interrupted_tasks()
    mod.reap_expired_batches()
    return mod


def test_http_mid_upload_crash_and_restart_recovery_resumes_and_completes(pc, tmp_path, monkeypatch):
    import hashlib
    from ai_gallery_pc.engine import PcEngine
    from tests.test_pc_backend import SyntheticRunner

    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    payload = b"MID_UPLOAD_CRASH_PAYLOAD_123456"
    fhash = hashlib.sha256(payload).hexdigest()
    bid = "b_crash_upload_1"

    with TestClient(pc.sync_app) as client:
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "protocol_version": 3}).status_code == 200
        up0 = client.post(
            "/sync/upload-drafts",
            headers={
                **headers,
                "X-Batch-Id": bid,
                "X-File-Hash": fhash,
                "X-Byte-Offset": "0",
                "X-Total-Bytes": str(len(payload)),
                "X-Payload-Sha256": fhash,
            },
            content=payload[:8],
        )
        assert up0.status_code == 200
        assert up0.json()["bytes_received"] == 8

    # Simulate sudden PC crash mid-chunk-1: extra 6 bytes flushed to disk without ledger update, active_uploads=1
    bin_path = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid / f"{fhash}.bin"
    with bin_path.open("ab") as f:
        f.write(payload[8:14])
    ledger = json.loads(pc.BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
    ledger[bid]["active_uploads"] = 1
    pc._atomic_write_json(pc.BATCHES_LEDGER_FILE, ledger)

    # Full PC restart from disk
    pc2 = _reload_pc_server(tmp_path, monkeypatch)
    headers2 = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc2.sync_app) as client2:
        st = client2.get("/sync/batch-state", headers=headers2, params={"batch_id": bid})
        assert st.status_code == 200
        st_json = st.json()
        assert st_json["state"] == "uploading"
        assert st_json["files"][fhash]["bytes_received"] == 14
        assert st_json["files"][fhash]["complete"] is False

        # Resume remaining bytes from reconciled offset 14
        up1 = client2.post(
            "/sync/upload-drafts",
            headers={
                **headers2,
                "X-Batch-Id": bid,
                "X-File-Hash": fhash,
                "X-Byte-Offset": "14",
                "X-Total-Bytes": str(len(payload)),
                "X-Payload-Sha256": fhash,
            },
            content=payload[14:],
        )
        assert up1.status_code == 200, up1.text
        assert up1.json()["complete"] is True
        assert up1.json()["sha256_verified"] is True

        trig = client2.post(
            "/sync/trigger-upgrade",
            headers=headers2,
            json={"batch_id": bid, "media_items": [{"file_hash": fhash, "media_type": "image"}]},
        )
        assert trig.status_code == 200

        engine = PcEngine(pc2.PC_STORE, SyntheticRunner())
        with patch.object(pc2, "_pc_engine", return_value=engine):
            drain_one(pc2)

        status_resp = client2.get("/sync/status", headers=headers2, params={"batch_id": bid})
        assert status_resp.status_code == 200
        assert status_resp.json()["state"] == "ready"
        assert status_resp.json()["delta_sha256"]

        pulled = client2.get("/sync/pull-delta", headers=headers2, params={"batch_id": bid})
        assert pulled.status_code == 200
        digest = pulled.headers["X-Delta-Sha256"]
        assert pulled.json()["items"][0]["ai_upgraded"] is True

        ack = client2.post("/sync/ack", headers=headers2, json={"batch_id": bid, "delta_sha256": digest})
        assert ack.status_code == 200
        assert ack.json()["cleaned"] is True


def test_http_mid_processing_crash_reuses_completed_stages_and_delivers_delta(pc, tmp_path, monkeypatch):
    import hashlib
    import time
    from ai_gallery_pc.engine import PcEngine
    from tests.test_pc_backend import SyntheticRunner

    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    payload = b"MID_PROCESSING_CRASH_PAYLOAD"
    fhash = hashlib.sha256(payload).hexdigest()
    bid = "b_crash_proc_1"

    with TestClient(pc.sync_app) as client:
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "protocol_version": 3}).status_code == 200
        assert client.post(
            "/sync/upload-drafts",
            headers={**headers, "X-Batch-Id": bid, "X-File-Hash": fhash, "X-Total-Bytes": str(len(payload)), "X-Payload-Sha256": fhash},
            content=payload,
        ).status_code == 200
        assert client.post(
            "/sync/trigger-upgrade",
            headers=headers,
            json={"batch_id": bid, "media_items": [{"file_hash": fhash, "media_type": "image"}]},
        ).status_code == 200

    # Simulate partial stage execution before crash: prepare+faces done, captions left running, batch stuck 'processing' with old timestamp (>24h)
    runner = SyntheticRunner()
    gen = pc.PC_STORE.authorize(member["member_id"], fhash, {"media_type": "image", "input_kind": "original"})
    deps = {}
    for stage in ("prepare", "faces"):
        prov = runner.provenance(stage, "original", dict(deps), {})
        pc.PC_STORE.begin(member["member_id"], fhash, stage, prov)
        res = runner.run(stage, {}, tmp_path)
        pc.PC_STORE.finish(member["member_id"], fhash, stage, prov, gen, result=res)
        deps[stage] = pc.store.fingerprint(prov) if hasattr(pc, "store") else __import__("ai_gallery_pc.store", fromlist=["fingerprint"]).fingerprint(prov)
    cap_prov = runner.provenance("captions", "original", dict(deps), {})
    pc.PC_STORE.begin(member["member_id"], fhash, "captions", cap_prov)

    ledger = json.loads(pc.BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
    ledger[bid]["state"] = "processing"
    ledger[bid]["updated_at"] = time.time() - 90_000.0
    pc._atomic_write_json(pc.BATCHES_LEDGER_FILE, ledger)

    # Full PC restart: recover_interrupted_tasks + _load_batches_ledger + reap_expired_batches
    pc2 = _reload_pc_server(tmp_path, monkeypatch)
    assert bid in pc2.BATCHES
    assert pc2.BATCHES[bid]["state"] == "queued"

    tasks = {t["stage"]: t for t in pc2.PC_STORE.recent_tasks(member["member_id"])}
    assert tasks["prepare"]["status"] == "done"
    assert tasks["faces"]["status"] == "done"
    assert tasks["captions"]["status"] == "failed"

    runner2 = SyntheticRunner()
    engine2 = PcEngine(pc2.PC_STORE, runner2)
    with patch.object(pc2, "_pc_engine", return_value=engine2):
        drain_one(pc2)

    # Completed prepare/faces stages were reused (prepare only regenerates transient scratch frames for uncached captions)
    assert "faces" not in runner2.calls
    assert "captions" in runner2.calls

    headers2 = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc2.sync_app) as client2:
        st = client2.get("/sync/status", headers=headers2, params={"batch_id": bid}).json()
        assert st["state"] == "ready"
        pulled = client2.get("/sync/pull-delta", headers=headers2, params={"batch_id": bid})
        assert pulled.status_code == 200
        item0 = pulled.json()["items"][0]
        assert item0["ai_upgraded"] is True
        assert "prepare" in item0["reused_stages"]
        assert "faces" in item0["reused_stages"]
        ack = client2.post("/sync/ack", headers=headers2, json={"batch_id": bid, "delta_sha256": pulled.headers["X-Delta-Sha256"]})
        assert ack.status_code == 200
        assert ack.json()["cleaned"] is True


def test_http_mid_processing_missing_file_heals_to_uploading_and_ledger_save_failure_safe(pc, tmp_path, monkeypatch):
    import hashlib
    from ai_gallery_pc.engine import PcEngine
    from tests.test_pc_backend import SyntheticRunner

    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    payload = b"MISSING_FILE_CRASH_PAYLOAD"
    fhash = hashlib.sha256(payload).hexdigest()
    bid = "b_crash_missing_1"

    with TestClient(pc.sync_app) as client:
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "protocol_version": 3}).status_code == 200
        # Test _save_batches_ledger_locked failure on chunk 0 does NOT leak active_uploads
        with patch.object(pc, "_save_batches_ledger_locked", side_effect=PermissionError("disk locked")):
            with pytest.raises(PermissionError):
                client.post(
                    "/sync/upload-drafts",
                    headers={**headers, "X-Batch-Id": bid, "X-File-Hash": fhash, "X-Total-Bytes": str(len(payload)), "X-Payload-Sha256": fhash},
                    content=payload,
                )
        assert pc.BATCHES[bid].get("active_uploads", 0) == 0
        assert pc.BATCHES[bid].get("total_batch_bytes", 0) == 0

        # Complete upload and trigger
        assert client.post(
            "/sync/upload-drafts",
            headers={**headers, "X-Batch-Id": bid, "X-File-Hash": fhash, "X-Total-Bytes": str(len(payload)), "X-Payload-Sha256": fhash},
            content=payload,
        ).status_code == 200
        assert client.post(
            "/sync/trigger-upgrade",
            headers=headers,
            json={"batch_id": bid, "media_items": [{"file_hash": fhash, "media_type": "image"}]},
        ).status_code == 200

    # Delete temp file and mark batch 'processing' to simulate crash losing scratch/temp upload
    bin_path = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid / f"{fhash}.bin"
    bin_path.unlink()
    ledger = json.loads(pc.BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
    ledger[bid]["state"] = "processing"
    pc._atomic_write_json(pc.BATCHES_LEDGER_FILE, ledger)

    # Also seed an orphaned queued batch for a deleted member to verify cleanup on load
    orphan_dir = pc.TEMP_UPLOADS_DIR / "mem_deleted_ghost" / "b_orphan"
    orphan_dir.mkdir(parents=True, exist_ok=True)
    (orphan_dir / "x.bin").write_bytes(b"ghost")
    ledger = json.loads(pc.BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
    ledger["b_orphan"] = {"member_id": "mem_deleted_ghost", "state": "queued", "files": {}}
    pc._atomic_write_json(pc.BATCHES_LEDGER_FILE, ledger)

    pc2 = _reload_pc_server(tmp_path, monkeypatch)
    assert "b_orphan" not in pc2.BATCHES
    assert not orphan_dir.exists()
    assert pc2.BATCHES[bid]["state"] == "uploading"

    headers2 = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc2.sync_app) as client2:
        st = client2.get("/sync/status", headers=headers2, params={"batch_id": bid})
        assert st.status_code == 200
        assert st.json()["state"] == "uploading"

        # Client re-uploads and finishes cleanly
        assert client2.post(
            "/sync/upload-drafts",
            headers={**headers2, "X-Batch-Id": bid, "X-File-Hash": fhash, "X-Total-Bytes": str(len(payload)), "X-Payload-Sha256": fhash},
            content=payload,
        ).status_code == 200
        assert client2.post(
            "/sync/trigger-upgrade",
            headers=headers2,
            json={"batch_id": bid, "media_items": [{"file_hash": fhash, "media_type": "image"}]},
        ).status_code == 200
        engine2 = PcEngine(pc2.PC_STORE, SyntheticRunner())
        with patch.object(pc2, "_pc_engine", return_value=engine2):
            drain_one(pc2)
        pulled = client2.get("/sync/pull-delta", headers=headers2, params={"batch_id": bid})
        assert pulled.status_code == 200
        ack = client2.post("/sync/ack", headers=headers2, json={"batch_id": bid, "delta_sha256": pulled.headers["X-Delta-Sha256"]})
        assert ack.status_code == 200
        assert ack.json()["cleaned"] is True


def test_api_local_job_mkdir_failure_does_not_leak_active_uploads_and_orphan_ready_cleaned(pc, tmp_path, monkeypatch):
    member = pc.MEMBER_STORE.create_member("Phone")
    img = tmp_path / "sample.jpg"
    from PIL import Image
    Image.new("RGB", (16, 16), "green").save(img)

    # Simulate mkdir OSError inside api_local_job -> batch must NOT remain stuck with active_uploads=1
    real_mkdir = Path.mkdir

    def fail_temp_mkdir(self, *args, **kwargs):
        if "temp_uploads" in str(self) and "local_" in str(self):
            raise OSError("disk permission error")
        return real_mkdir(self, *args, **kwargs)

    with TestClient(pc.ui_app, raise_server_exceptions=False) as ui_client:
        with patch.object(Path, "mkdir", fail_temp_mkdir):
            resp = ui_client.post(
                "/api/local-jobs",
                headers={"X-Dashboard-Token": pc.DASHBOARD_TOKEN},
                json={"member_id": member["member_id"], "paths": [str(img)]},
            )
            assert resp.status_code == 500
    assert not any(b.get("source") == "local_test" for b in pc.BATCHES.values())

    # Orphan 'ready' batch for a deleted member is also scrubbed on _reload_pc_server
    orphan_ready_dir = pc.TEMP_UPLOADS_DIR / "mem_gone_ready" / "b_orphan_ready"
    orphan_ready_dir.mkdir(parents=True, exist_ok=True)
    (orphan_ready_dir / "x.bin").write_bytes(b"ghost")
    ledger = json.loads(pc.BATCHES_LEDGER_FILE.read_text(encoding="utf-8"))
    ledger["b_orphan_ready"] = {
        "member_id": "mem_gone_ready",
        "state": "ready",
        "result_delta": {"items": []},
        "delta_sha256": "a" * 64,
        "files": {},
    }
    pc._atomic_write_json(pc.BATCHES_LEDGER_FILE, ledger)
    pc2 = _reload_pc_server(tmp_path, monkeypatch)
    assert "b_orphan_ready" not in pc2.BATCHES
    assert not orphan_ready_dir.exists()


def test_reap_expired_batches_preserves_old_queued_batch_and_stage_worker_guards_empty_frame_and_crops(pc, tmp_path):
    member = pc.MEMBER_STORE.create_member("Phone")
    bid_queued = "b_old_queued"
    qdir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid_queued
    qdir.mkdir(parents=True, exist_ok=True)
    (qdir / "item.bin").write_bytes(b"payload")

    with pc.BATCHES_LOCK:
        pc.BATCHES[bid_queued] = {
            "member_id": member["member_id"],
            "state": "queued",
            "files": {"a" * 64: {"path": str(qdir / "item.bin"), "bytes_received": 7, "total_bytes": 7}},
            "cleanup_files": {},
            "total_batch_bytes": 7,
            "active_uploads": 0,
            "created_at": 100.0,
            "updated_at": 100.0,
        }

    pc.reap_expired_batches(max_age_sec=10.0)
    assert bid_queued in pc.BATCHES
    assert pc.BATCHES[bid_queued]["state"] == "queued"
    assert qdir.exists()

    from ai_gallery_pc.stage_worker import resize, ocr
    with pytest.raises(RuntimeError, match="Cannot resize empty video frame"):
        resize(None, 768)
    with pytest.raises(RuntimeError, match="Cannot resize empty video frame"):
        resize(np.zeros((0, 0, 3), dtype=np.uint8), 768)

    # OCR skips recognition cleanly when CropByPolys returns no crops
    img_path = tmp_path / "ocr_empty_crops.png"
    import cv2
    cv2.imwrite(str(img_path), np.zeros((32, 32, 3), dtype=np.uint8))

    class FakeDet:
        def predict(self, *_a, **_k):
            return [{"dt_polys": [np.array([[0, 0], [0, 0], [0, 0], [0, 0]])]}]

    class FailRec:
        def predict(self, *_a, **_k):
            raise AssertionError("Recognizer must not be called when crops are empty")

    fake_paddle = SimpleNamespace(TextDetection=lambda **_k: FakeDet(), TextRecognition=lambda **_k: FailRec())
    fake_crops = SimpleNamespace(CropByPolys=lambda **_k: (lambda _img, _polys: []))
    import sys
    with patch.dict(sys.modules, {"paddleocr": fake_paddle, "paddlex.inference.pipelines.components": fake_crops}):
        out = ocr({
            "models_dir": str(tmp_path),
            "media_type": "image",
            "file_path": str(img_path),
            "prepared": {"frames": [{"path": str(img_path), "timestamp_sec": None, "shot_id": 0}]},
            "config": {},
        })
    assert out["ocr"] == []


def test_stage_runner_gpu_lock_is_reentrant_for_ocr_burst(tmp_path):
    runner = StageRunner("python", tmp_path, {"ocr_gpu_burst": True})
    acquired_nested = {"ok": False}

    def run_nested():
        with runner._gpu_lock:
            with runner._gpu_lock:
                acquired_nested["ok"] = True

    t = threading.Thread(target=run_nested, daemon=True)
    t.start()
    t.join(timeout=2.0)
    assert not t.is_alive(), "StageRunner._gpu_lock deadlocked on reentrant acquisition"
    assert acquired_nested["ok"] is True


def test_sweep_batch_cleanup_files_reclaims_revoked_bytes_when_uploads_idle(pc, tmp_path):
    revoked_file = pc.TEMP_UPLOADS_DIR / "revoked_during_upload.bin"
    revoked_file.parent.mkdir(parents=True, exist_ok=True)
    revoked_file.write_bytes(b"x" * 1024)

    batch = {
        "member_id": "m1",
        "state": "uploading",
        "active_uploads": 1,
        "total_batch_bytes": 1024,
        "files": {},
        "cleanup_files": {
            "a" * 64: {"path": str(revoked_file), "bytes_received": 1024},
        },
    }

    # While another upload is still active, sweep must defer deletion
    assert pc._sweep_batch_cleanup_files_locked(batch) == 0
    assert revoked_file.exists()
    assert batch["total_batch_bytes"] == 1024

    # Once active_uploads reaches 0, sweep unlinks and frees reserved bytes immediately
    batch["active_uploads"] = 0
    assert pc._sweep_batch_cleanup_files_locked(batch) == 1
    assert not revoked_file.exists()
    assert batch["cleanup_files"] == {}
    assert batch["total_batch_bytes"] == 0


def test_ingest_faces_reanalysis_deduplicates_face_ref_cache(store):
    file_hash = "b" * 64
    store.authorize("lib1", file_hash, {})
    gen = store.generation("lib1", file_hash)
    vec = [1.0, 0.0, 0.0, 0.0]

    first = store.ingest_faces(
        "lib1",
        file_hash,
        "arcface-v1",
        [{"bbox_norm": [0.1, 0.1, 0.4, 0.4], "signature": list(vec), "confidence": 0.99, "quality_score": 0.9}],
        gen,
    )
    second = store.ingest_faces(
        "lib1",
        file_hash,
        "arcface-v1",
        [{"bbox_norm": [0.1, 0.1, 0.4, 0.4], "signature": list(vec), "confidence": 0.99, "quality_score": 0.9}],
        gen,
    )
    assert len(first) == 1 and len(second) == 1
    assert first[0]["observation_id"] == second[0]["observation_id"]
    cached = store._face_ref_cache[("lib1", "arcface-v1")]
    obs_ids = [rid for _pc_id, _vec, rid, _h in cached]
    assert len(obs_ids) == len(set(obs_ids)) == 1


def test_store_apply_edits_invalid_bbox_norm_json_raises_value_error(store):
    with pytest.raises(ValueError, match="Invalid bbox_norm_json"):
        store.apply_edits(
            "lib1",
            decisions=[{
                "correction_uuid": "corr_bad_json",
                "bbox_norm_json": "{not valid json",
                "action": "assign",
                "edit_revision": 1,
            }],
        )


def test_store_search_handles_nul_bytes_and_long_queries(store):
    file_hash = "c" * 64
    store.authorize("lib1", file_hash, {})
    gen = store.generation("lib1", file_hash)
    store.index_text("lib1", file_hash, {"stage_results": {"captions": {"captions": [{"text": "sunny beach vacation"}]}}}, gen)

    assert len(store.search("lib1", "sunny\x00 beach")) == 1
    long_query = " ".join(f"term{i}" for i in range(60))
    assert isinstance(store.search("lib1", long_query), list)


def test_api_save_settings_accepts_null_ocr_gpu_python(pc):
    with TestClient(pc.dashboard_app) as client:
        res = client.post(
            "/api/settings",
            headers={"X-Dashboard-Token": pc.DASHBOARD_TOKEN},
            json={
                "caption_backend": "llamacpp",
                "caption_endpoint": "http://127.0.0.1:8080/v1/chat/completions",
                "ocr_gpu_python": None,
            },
        )
        assert res.status_code == 200
        assert res.json()["ok"] is True


def test_reap_expired_batches_evicts_delta_bytes_cache(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    bid = "b_expired_cache_leak"
    with pc.BATCHES_LOCK:
        pc.BATCHES[bid] = {
            "member_id": member["member_id"],
            "state": "acked",
            "files": {},
            "created_at": 1.0,
            "updated_at": 1.0,
        }
        pc.DELTA_BYTES_CACHE[bid] = b"{}"

    pc.reap_expired_batches(max_age_sec=10)
    assert bid not in pc.BATCHES
    assert bid not in pc.DELTA_BYTES_CACHE


def test_ensure_tls_cert_renews_expired_certificate(pc, tmp_path):
    import datetime
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    now_utc = datetime.datetime.now(datetime.timezone.utc)
    expired_cert = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Expired PC")]))
        .issuer_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Expired PC")]))
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now_utc - datetime.timedelta(days=400))
        .not_valid_after(now_utc - datetime.timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    old_fp = expired_cert.fingerprint(hashes.SHA256()).hex().lower()
    pc.KEY_FILE.write_bytes(
        key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.TraditionalOpenSSL, serialization.NoEncryption())
    )
    pc.CERT_FILE.write_bytes(expired_cert.public_bytes(serialization.Encoding.PEM))

    new_fp = pc.ensure_tls_cert("127.0.0.1")
    assert new_fp != old_fp
    reloaded = x509.load_pem_x509_certificate(pc.CERT_FILE.read_bytes())
    not_after = getattr(reloaded, "not_valid_after_utc", reloaded.not_valid_after.replace(tzinfo=datetime.timezone.utc))
    assert (not_after - now_utc).days > 3000


def test_store_check_and_repair_database_runs_quick_check_and_wal(store):
    health = store.check_and_repair_database()
    assert health["db_health"] == "ok"
    assert health["quick_check"] == "ok"
    assert health["wal_checkpointed"] is True


def test_stage_runner_gpu_oom_falls_back_to_cpu_automatically(tmp_path):
    runner = StageRunner(python="python", models_dir=tmp_path, config={"embedding_device": "cuda"})
    calls = []

    def fake_ensure(stage):
        return (SimpleNamespace(), tmp_path, threading.Lock(), None)

    def fake_run_on_process(stage, process, request, scratch, keep_caption_resident=False, config_overrides=None):
        calls.append(dict(config_overrides or {}))
        if len(calls) == 1:
            raise RuntimeError("CUDA out of memory while allocating tensor")
        return {"vectors": [[0.1, 0.2]], "device": "cpu"}

    with patch.object(runner, "_ensure_pool_worker", side_effect=fake_ensure), \
            patch.object(runner, "_run_on_process", side_effect=fake_run_on_process), \
            patch.object(runner, "release_stage") as mock_release:
        res = runner.run_in_pool("embedding", {"file": "a.jpg"}, tmp_path)

    assert res["device"] == "cpu"
    assert len(calls) == 2
    assert calls[1].get("embedding_device") == "cpu"
    assert runner.gpu_fallback_count == 1
    mock_release.assert_called_once_with("embedding")


def test_handshake_and_dashboard_expose_self_healing_snapshot(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as sync_client:
        hs = sync_client.post("/sync/handshake", headers=headers, json={"batch_id": "probe_heal_1", "protocol_version": 3})
        assert hs.status_code == 200
        body = hs.json()
        assert "self_healing" in body
        assert body["self_healing"]["db_health"] == "ok"
        assert "recovered_tasks" in body["self_healing"]
        assert "gpu_fallbacks" in body["self_healing"]

    with TestClient(pc.ui_app) as ui_client:
        dash = ui_client.get("/api/dashboard", headers={"X-Admin-Token": pc.DASHBOARD_TOKEN})
        assert dash.status_code == 200
        assert "self_healing" in dash.json()


