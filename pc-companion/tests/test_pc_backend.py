"""Backend contract/recovery tests. Synthetic signatures test decisions, not model accuracy."""
import hashlib
import importlib
import json
import queue
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

import httpx
import pytest
from PIL import Image

from ai_gallery_pc.engine import PcEngine, StageRunner, STAGES
from ai_gallery_pc.store import PcStore, canonical, fingerprint
from ai_gallery_pc.stage_worker import prepare, caption_windows, captions, speech


@pytest.fixture
def store(tmp_path):
    return PcStore(tmp_path / "index.sqlite3")


def face(vector=(1, 0, 0), timestamp=None, box=None, shot=0, track=1):
    return {"signature": list(vector), "bbox_norm": box or [0.1, 0.1, 0.4, 0.5],
        "timestamp_sec": timestamp, "orientation": 0, "quality": 0.9, "shot_id": shot, "track_id": track}


def discover(store, file_hash="a" * 64, library="phone", observations=None):
    generation = store.authorize(library, file_hash, {})
    return store.ingest_faces(library, file_hash, "model-v1", observations or [face()], generation)


def confirm(store, observation, revision=1, person="mom", name="Mom"):
    store.apply_edits("phone", [{"person_uuid": person, "edit_revision": revision, "display_name": name}],
        [{"decision_id": "link-mom", "edit_revision": revision, "observation_id": observation["observation_id"],
          "person_uuid": person, "confirmed": True, "action": "link"}])


def test_name_once_new_photo_rename_restart_and_old_replay(store):
    first = discover(store)[0]
    confirm(store, first)
    second = discover(store, "b" * 64)[0]
    assert second["pc_person_id"] == first["pc_person_id"]
    assert store.people_updates("phone")[0]["display_name"] == "Mom"
    store.apply_edits("phone", [{"person_uuid": "mom", "edit_revision": 2, "display_name": "Mummy"}])
    reopened = PcStore(store.path)
    confirm(reopened, first)  # stale result cannot reverse the rename
    assert reopened.people_updates("phone")[0]["display_name"] == "Mummy"
    assert reopened.people_updates("phone")[0]["person_uuid"] == "mom"


def test_merge_reject_undo_hidden_and_revision_conflict(store):
    obs = discover(store)[0]
    confirm(store, obs)
    store.apply_edits("phone", [{"person_uuid": "parent", "display_name": "Mummy", "edit_revision": 1},
        {"person_uuid": "mom", "edit_revision": 2, "merged_into_uuid": "parent"}])
    assert store.people_updates("phone")[0]["person_uuid"] == "parent"
    store.apply_edits("phone", decisions=[{"decision_id": "reject", "edit_revision": 1, "observation_id": obs["observation_id"],
        "person_uuid": "mom", "confirmed": True, "action": "reject"}])
    assert store.people_updates("phone")[0]["status"] == "needs_review"
    # Undo is a newer full decision snapshot, retained in edit history.
    store.apply_edits("phone", decisions=[{"decision_id": "reject", "edit_revision": 2, "deleted": True}])
    store.apply_edits("phone", [{"person_uuid": "parent", "display_name": "Mummy", "edit_revision": 2, "is_ignored": True}])
    assert store.people_updates("phone")[0]["is_hidden"]
    with pytest.raises(ValueError, match="Conflicting"):
        store.apply_edits("phone", [{"person_uuid": "parent", "edit_revision": 2, "display_name": "Wrong"}])


def test_authorization_removes_reference_and_late_write_is_rejected(store):
    obs = discover(store)[0]
    confirm(store, obs)
    discover(store, "b" * 64)
    generation = store.generation("phone", "a" * 64)
    store.begin("phone", "a" * 64, "faces", {})
    store.revoke("phone", ["a" * 64])
    assert not store.finish("phone", "a" * 64, "faces", {}, generation, result={})
    assert store.people_updates("phone")[0]["status"] == "needs_review"
    assert not store.ingest_faces("phone", "a" * 64, "model-v1", [face()], generation)


def test_cross_library_and_model_signatures_are_isolated(store):
    a = discover(store)[0]
    b = discover(store, library="other-phone")[0]
    assert a["pc_person_id"] != b["pc_person_id"]
    generation = store.authorize("phone", "c" * 64, {})
    c = store.ingest_faces("phone", "c" * 64, "model-v2", [face()], generation)[0]
    assert c["pc_person_id"] != a["pc_person_id"]


def test_ambiguous_rectangle_does_not_confirm_identity(store):
    discover(store, observations=[face(), face((0, 1, 0), box=[0.11, 0.1, 0.41, 0.5])])
    store.apply_edits("phone", [{"person_uuid": "mom", "edit_revision": 1}],
        [{"decision_id": "legacy", "edit_revision": 1, "file_hash": "a" * 64,
          "bbox_norm": [0.1, 0.1, 0.4, 0.5], "person_uuid": "mom", "confirmed": True}])
    assert all(p["status"] == "needs_review" for p in store.people_updates("phone"))


def test_legacy_phone_correction_links_unique_observation(store):
    discover(store)
    store.apply_edits("phone", [{"person_uuid": "mom", "display_name": "Mom", "edit_revision": 1}],
        [{"correction_uuid": "old-phone", "updated_at": 100, "file_hash": "a" * 64,
          "bbox_norm_json": "[0.1,0.1,0.4,0.5]", "person_uuid": "mom", "action": "reassign", "status": "active"}])
    assert store.people_updates("phone")[0]["person_uuid"] == "mom"


class SyntheticRunner(StageRunner):
    def __init__(self, fail=None, config=None):
        super().__init__(sys.executable, ".", config)
        self.calls, self.fail = [], fail

    def run(self, stage, request, scratch):
        self.calls.append(stage)
        if self.fail == stage:
            raise RuntimeError("test failure")
        return {"prepare": {"frames": [{"path": str(scratch / "frame.jpg"), "timestamp_sec": None}]},
            "faces": {"observations": [face()]}, "captions": {"captions": [{"text": "cake cutting", "start_sec": None, "end_sec": None}]},
            "ocr": {"ocr": []}, "speech": {"utterances": [], "transcript_status": "silent"},
            "embedding": {"vectors": []}}[stage]


def test_checkpoint_resume_no_duplicate_inference_and_no_phone_signatures(store, tmp_path):
    path = tmp_path / "media.jpg"
    Image.new("RGB", (32, 32)).save(path)
    store.authorize("phone", "a" * 64, {})
    runner = SyntheticRunner()
    first = PcEngine(store, runner).process("phone", path, "a" * 64, "image")
    assert first["ai_upgraded"]
    assert "signature" not in first["stage_results"]["faces"]["observations"][0]
    runner.calls.clear()
    second = PcEngine(store, runner).process("phone", path, "a" * 64, "image")
    assert second["reused_stages"] == list(STAGES)
    assert not runner.calls
    assert len(store.search("phone", "cake cutting")) == 1
    store.revoke("phone", ["a" * 64])
    assert not store.search("phone", "cake")


def test_partial_failure_preserves_success_and_retries_dependencies(store, tmp_path):
    path = tmp_path / "image.jpg"
    path.write_bytes(b"test runner owns decoding")
    store.authorize("phone", "a" * 64, {})
    runner = SyntheticRunner(fail="captions")
    first = PcEngine(store, runner).process("phone", path, "a" * 64, "image")
    assert not first["ai_upgraded"] and first["stages"]["faces"] == "done"
    runner.fail, runner.calls = None, []
    second = PcEngine(store, runner).process("phone", path, "a" * 64, "image")
    assert second["ai_upgraded"]
    assert "faces" not in runner.calls and "speech" not in runner.calls
    assert "captions" in runner.calls and "embedding" in runner.calls


def test_face_upgrade_only_invalidates_face_stage(store, tmp_path):
    path = tmp_path / "image.jpg"
    path.touch()
    store.authorize("phone", "a" * 64, {})
    engine = PcEngine(store, SyntheticRunner())
    engine.process("phone", path, "a" * 64, "image")
    upgraded = PcEngine(store, SyntheticRunner(config={"face_weights_revision": "new-weights"}))
    assert upgraded.plan("phone", [{"file_hash": "a" * 64}])[0]["missing_stages"] == ["faces"]


def test_revocation_during_stage_cannot_restore_data(store, tmp_path):
    path = tmp_path / "image.jpg"
    path.touch()
    store.authorize("phone", "a" * 64, {})
    runner = SyntheticRunner()
    run = runner.run
    def revoke(stage, request, scratch):
        result = run(stage, request, scratch)
        if stage == "faces":
            store.revoke("phone", ["a" * 64])
        return result
    runner.run = revoke
    result = PcEngine(store, runner).process("phone", path, "a" * 64, "image")
    assert result["revoked"]
    assert not store.people_updates("phone") and not store.completed_keys("phone")
    assert not list(tmp_path.glob("analysis_*"))


def test_5000_reconnect_add_100_uses_bulk_planning(store):
    runner = SyntheticRunner()
    items = [{"file_hash": f"{i:064x}"} for i in range(5100)]
    with store.connection() as db:
        for item in items[:5000]:
            db.execute("INSERT INTO media VALUES(?,?,1,1,'{}')", ("phone", item["file_hash"]))
            deps = {}
            for stage in STAGES:
                provenance = runner.provenance(stage, "original", dict(deps), item)
                signature = fingerprint(provenance)
                db.execute("INSERT INTO tasks VALUES(?,?,?,?, 'done',?,'{}',NULL,1,?)", ("phone", item["file_hash"], stage, signature, canonical(provenance), time.time()))
                deps[stage] = signature
    started = time.perf_counter()
    plan = PcEngine(PcStore(store.path), runner).plan("phone", items)
    elapsed = time.perf_counter() - started
    assert sum(p["needs_upload"] for p in plan) == 100
    assert not runner.calls
    print(f"\n5100 item plan: {elapsed:.3f}s (synthetic completed-stage history)")
    assert elapsed < 10


def test_receipts_are_durable_idempotent_and_digest_bound(store):
    store.record_receipt("phone", "batch", "digest")
    PcStore(store.path).record_receipt("phone", "batch", "digest", cleaned=True)
    with store.connection() as db:
        assert db.execute("SELECT cleaned FROM receipts").fetchone()[0] == 1
    with pytest.raises(ValueError):
        store.record_receipt("phone", "batch", "different")


def test_silent_video_real_decode_cuts_timestamps_and_no_audio(tmp_path):
    import cv2
    import numpy as np
    path = tmp_path / "silent.mp4"
    writer = cv2.VideoWriter(str(path), cv2.VideoWriter_fourcc(*"mp4v"), 10, (160, 120))
    assert writer.isOpened()
    for index in range(80):
        color = (0, 0, 255) if index < 40 else (0, 255, 0)
        frame = np.full((120, 160, 3), color, dtype=np.uint8)
        if index in (2, 42, 77):
            cv2.rectangle(frame, (30, 30), (110, 90), (255, 255, 255), -1)
        writer.write(frame)
    writer.release()
    scratch = tmp_path / "scratch"
    scratch.mkdir()
    result = prepare({"file_path": str(path), "media_type": "video", "scratch": str(scratch)})
    times = [f["timestamp_sec"] for f in result["frames"]]
    assert times == sorted(times) and times[0] == 0
    assert times[-1] >= 7.8
    assert max(b - a for a, b in zip(times, times[1:])) <= 0.6
    assert len({f["shot_id"] for f in result["frames"]}) >= 2
    assert all(len(window) <= 6 and len({f["shot_id"] for f in window}) == 1 for window in caption_windows(result["frames"]))
    transcript = speech({"file_path": str(path), "media_type": "video"})
    assert transcript["transcript_status"] == "silent" and transcript["utterances"] == []


def test_real_photo_worker_orientation_and_model_process_errors(tmp_path):
    path = tmp_path / "photo.jpg"
    image = Image.new("RGB", (1200, 800), "red")
    exif = Image.Exif()
    exif[274] = 6
    image.save(path, exif=exif)
    scratch = tmp_path / "scratch"
    scratch.mkdir()
    runner = StageRunner(sys.executable, tmp_path / "models")
    result = runner.run("prepare", {"file_path": str(path), "media_type": "image"}, scratch)
    assert (result["width"], result["height"]) == (800, 1200)
    with Image.open(result["frames"][0]["path"]) as prepared:
        assert prepared.size == (512, 768)
    with pytest.raises(Exception):
        runner.run("faces", {"prepared": result}, scratch)


def test_sampled_appearances_end_at_cuts_and_gaps():
    faces = [{**face(timestamp=t, shot=s), "pc_person_id": "p"} for t, s in [(0, 0), (0.5, 0), (1, 1), (1.5, 1), (8, 1)]]
    result = PcEngine._appearances(faces)
    assert [(r["start_sec"], r["end_sec"]) for r in result] == [(0, 0.5), (1, 1.5), (8, 8)]


def test_caption_adapter_sends_local_images_bounded_windows_and_keeps_actor_uncertain(tmp_path):
    received = []
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            received.append(body)
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"choices": [{"message": {"content": '{"description":"A person cuts a cake","uncertain":true}'}}]}).encode())
        def log_message(self, *args):
            pass
    path = tmp_path / "image.jpg"
    Image.new("RGB", (16, 16)).save(path)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        frames = [{"path": str(path), "timestamp_sec": i * 0.5, "shot_id": 0} for i in range(12)]
        result = captions({"prepared": {"frames": frames}, "config": {"caption_endpoint": f"http://127.0.0.1:{server.server_port}/v1/chat/completions"}})
        assert len(result["captions"]) == 3
        assert all(c["actor_uncertain"] and c["actor_person_uuid"] is None for c in result["captions"])
        assert all(sum(c["type"] == "image_url" for c in r["messages"][0]["content"]) <= 6 for r in received)
        assert all(not r["chat_template_kwargs"]["enable_thinking"] for r in received)
    finally:
        server.shutdown()
        server.server_close()


@pytest.fixture
def pc(tmp_path, monkeypatch):
    monkeypatch.setenv("AI_GALLERY_SKIP_VENV", "1")
    monkeypatch.setenv("AI_GALLERY_DATA_DIR", str(tmp_path / "backend"))
    sys.modules.pop("ai_gallery_pc.server", None)
    return importlib.import_module("ai_gallery_pc.server")


def drain_one(pc):
    get = pc.JOB_QUEUE.get
    calls = 0
    def one():
        nonlocal calls
        calls += 1
        if calls > 1:
            raise SystemExit()
        return get(timeout=2)
    with patch.object(pc.JOB_QUEUE, "get", side_effect=one):
        with pytest.raises(SystemExit):
            pc.family_worker_loop()


def test_api_phone_simulator_upload_people_plan_delivery_ack_and_cleanup(pc, tmp_path):
    member = pc.MEMBER_STORE.create_member("Test phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    from fastapi.testclient import TestClient
    with TestClient(pc.sync_app) as client:
        assert client.get("/health").json()["processing_location"] == "pc_only"
        assert client.post("/sync/plan", json={}).status_code == 401
        assert client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-old", "protocol_version": 2}).status_code == 409
        handshake = client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-test", "protocol_version": 3}).json()
        assert handshake["library_id"] == member["member_id"]
        data = b"synthetic inference input"
        file_hash = hashlib.sha256(data).hexdigest()
        assert client.post("/sync/upload-drafts", headers={**headers, "X-Batch-Id": "batch-test", "X-File-Hash": file_hash,
            "X-Total-Bytes": str(len(data)), "X-Payload-Sha256": file_hash}, content=data).status_code == 200
        assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "batch-test", "media_items": [{"file_hash": file_hash, "media_type": "image"}]}).status_code == 200
        class DimensionRunner(SyntheticRunner):
            def run(self, stage, request, scratch):
                result = super().run(stage, request, scratch)
                if stage == "embedding":
                    result["dimensions"] = 256
                return result
        # Completed vectors must describe themselves even if settings now select 768D.
        engine = PcEngine(pc.PC_STORE, DimensionRunner(config={"embedding_dimensions": 768}))
        with patch.object(pc, "_pc_engine", return_value=engine):
            drain_one(pc)
        pulled = client.get("/sync/pull-delta", headers=headers, params={"batch_id": "batch-test"})
        assert pulled.status_code == 200
        delta = pulled.json()
        assert delta["embedding_dimensions"] == 256
        assert delta["embedding_profile"].endswith("-mrl256")
        assert delta["people_updates"][0]["status"] == "needs_review"
        observation = delta["people_updates"][0]["observations"][0]
        decision = {"decision_id": "manual", "edit_revision": 1, "confirmed": True,
            "observation_id": observation["observation_id"], "person_uuid": "mom"}
        applied = client.post("/sync/identity-decisions", headers=headers, json={"people_edits": [{"person_uuid": "mom", "edit_revision": 1, "display_name": "Mom"}], "decisions": [decision]})
        assert applied.json()["people_updates"][0]["display_name"] == "Mom"
        digest = pulled.headers["X-Delta-Sha256"]
        assert hashlib.sha256(pulled.content).hexdigest() == digest
        ack = client.post("/sync/ack", headers=headers, json={"batch_id": "batch-test", "delta_sha256": digest})
        assert ack.json()["cleaned"]
        assert client.post("/sync/ack", headers=headers, json={"batch_id": "batch-test", "delta_sha256": digest}).json()["already_acked"]
        assert not (pc.TEMP_UPLOADS_DIR / member["member_id"] / "batch-test").exists()
        with patch.object(pc, "_pc_engine", return_value=engine):
            plan = client.post("/sync/plan", headers=headers, json={"media_items": [{"file_hash": file_hash}]}).json()
        assert not plan["items"][0]["needs_upload"]


def test_api_cross_profile_access_and_locked_file_cleanup_receipt(pc):
    from fastapi.testclient import TestClient
    member = pc.MEMBER_STORE.create_member("Alice")
    other = pc.MEMBER_STORE.create_member("Bob")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-lock"})
        assert client.get("/sync/batch-state", headers={"Authorization": "Bearer " + other["token"]}, params={"batch_id": "batch-lock"}).status_code == 403
        delta = {"items": []}
        _, digest = pc._canonical_delta_bytes(delta)
        pc.BATCHES["batch-lock"].update(state="ready", result_delta=delta, delta_sha256=digest)
        with patch.object(pc, "_wipe_batch_temp_files", return_value=(False, "locked")):
            response = client.post("/sync/ack", headers=headers, json={"batch_id": "batch-lock", "delta_sha256": digest})
        assert response.json()["cleanup_pending"] and not response.json()["cleaned"]
        with pc.PC_STORE.connection() as db:
            assert db.execute("SELECT cleaned FROM receipts").fetchone()[0] == 0
        response = client.post("/sync/ack", headers=headers, json={"batch_id": "batch-lock", "delta_sha256": digest})
        assert response.json()["cleaned"]


def test_admin_api_requires_token_and_rejects_remote_model_server(pc):
    from fastapi.testclient import TestClient
    with TestClient(pc.ui_app) as client:
        assert client.get("/api/settings").status_code == 403
        headers = {"X-Dashboard-Token": pc.DASHBOARD_TOKEN}
        assert client.post("/api/settings", headers=headers, json={"caption_endpoint": "https://outside.invalid"}).status_code == 400
        assert client.get("/api/dashboard", headers=headers).json()["processing_location"] == "pc_only"


def test_acceleration_settings_and_dimension_contract(pc):
    from fastapi.testclient import TestClient
    headers = {"X-Dashboard-Token": pc.DASHBOARD_TOKEN}
    settings = {"embedding_device": "cuda", "embedding_dimensions": 256, "embedding_batch_size": 8,
        "stage_group_items": 8, "ocr_text_gate": "caption", "ocr_mkldnn": True}
    with TestClient(pc.ui_app) as client:
        assert client.post("/api/settings", headers=headers, json=settings).status_code == 200
        for invalid in ({"embedding_dimensions": 255}, {"embedding_batch_size": True}, {"ocr_text_gate": "guess"}, {"ocr_mkldnn": "true"}):
            assert client.post("/api/settings", headers=headers, json=invalid).status_code == 400
    member = pc.MEMBER_STORE.create_member("Phone")
    with TestClient(pc.sync_app) as client:
        response = client.post("/sync/handshake", headers={"Authorization": "Bearer " + member["token"]}, json={"batch_id": "dimension-contract"})
    assert response.json()["embedding_dimensions"] == 256
    assert response.json()["embedding_normalization"] == "l2"
    assert response.json()["embedding_profile"].endswith("-mrl256")


def test_two_phone_jobs_execute_serially_with_isolated_people(pc):
    execution = []
    class Pipeline:
        def available_models(self):
            return []
        def process_file(self, file_path, file_hash, media_type, input_kind):
            execution.append((file_hash, pc.ACTIVE_JOB["batch_id"]))
            return {"file_hash": file_hash, "ai_upgraded": False}
    for index in range(2):
        member = pc.MEMBER_STORE.create_member(f"Phone {index}")
        batch_id, file_hash = f"batch-phone-{index}", f"{index:064x}"
        directory = pc.TEMP_UPLOADS_DIR / member["member_id"] / batch_id
        directory.mkdir(parents=True)
        path = directory / "media.bin"
        path.write_bytes(b"test")
        pc.BATCHES[batch_id] = {"member_id": member["member_id"], "state": "queued", "files": {file_hash: {"path": str(path)}}, "revoked_hashes": []}
        pc.JOB_QUEUE.put(batch_id)
    with patch.object(pc, "PIPELINE", Pipeline()):
        drain_one(pc)
        drain_one(pc)
    assert execution == [(f"{0:064x}", "batch-phone-0"), (f"{1:064x}", "batch-phone-1")]
    assert all(pc.BATCHES[f"batch-phone-{i}"]["state"] == "ready" for i in range(2))


def test_cached_result_can_be_delivered_in_new_batch_without_upload(pc, tmp_path):
    from fastapi.testclient import TestClient
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    file_hash = "a" * 64
    pc.PC_STORE.authorize(member["member_id"], file_hash, {})
    path = tmp_path / "test.jpg"
    path.touch()
    runner = SyntheticRunner()
    engine = PcEngine(pc.PC_STORE, runner)
    engine.process(member["member_id"], path, file_hash, "image")
    runner.calls.clear()
    with TestClient(pc.sync_app) as client, patch.object(pc, "_pc_engine", return_value=engine):
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-cached"})
        response = client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "batch-cached", "media_items": [{"file_hash": file_hash, "media_type": "image"}]})
        assert response.status_code == 200, response.text
        drain_one(pc)
        delta = client.get("/sync/pull-delta", headers=headers, params={"batch_id": "batch-cached"}).json()
        assert delta["items"][0]["ai_upgraded"]
        assert not runner.calls


def test_two_faces_in_one_frame_cannot_be_assigned_same_pc_person(store):
    observations = discover(store, observations=[face(), face(box=[0.6, 0.1, 0.9, 0.5])])
    assert observations[0]["pc_person_id"] != observations[1]["pc_person_id"]


def test_onnx_nms_retains_separate_faces():
    import numpy as np
    from ai_gallery_pc.face_onnx import nms
    assert nms(np.array([[0, 0, 10, 10], [1, 1, 9, 9], [20, 20, 30, 30]]), np.array([0.9, 0.8, 0.7])) == [0, 2]
