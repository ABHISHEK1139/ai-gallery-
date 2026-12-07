"""Behavioral transport tests: upload ahead, bounded reservations and durable release."""
import asyncio
import hashlib
import importlib
import queue
import sys
import threading
from unittest.mock import patch

import httpx
import pytest
from fastapi.testclient import TestClient
from tests.test_video_segments import split_fixture


@pytest.fixture
def pc(tmp_path, monkeypatch):
    monkeypatch.setenv("AI_GALLERY_SKIP_VENV", "1")
    monkeypatch.setenv("AI_GALLERY_DATA_DIR", str(tmp_path / "backend"))
    sys.modules.pop("ai_gallery_pc.server", None)
    application = importlib.import_module("ai_gallery_pc.server")
    monkeypatch.setattr(application, "UPLOAD_BUFFER_BYTES", 12)
    return application


def pairing(pc, name="Phone"):
    member = pc.MEMBER_STORE.create_member(name)
    return member, {"Authorization": "Bearer " + member["token"]}


def upload(client, headers, batch, payload, offset=0, chunk=None):
    return client.post("/sync/upload-drafts", headers={**headers, "X-Batch-Id": batch,
        "X-File-Hash": hashlib.sha256(payload).hexdigest(), "X-Payload-Sha256": hashlib.sha256(payload).hexdigest(),
        "X-Byte-Offset": str(offset), "X-Total-Bytes": str(len(payload))}, content=payload if chunk is None else chunk)


def test_whole_file_reservation_finishes_and_survives_restart(pc):
    member, headers = pairing(pc)
    _, other = pairing(pc, "Other")
    with TestClient(pc.sync_app) as client:
        assert client.get("/sync/buffer").status_code == 401
        handshake = client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-reserve"}).json()
        assert handshake["upload_buffer"]["capacity_bytes"] == 12
        client.post("/sync/handshake", headers=other, json={"batch_id": "batch-other"})
        payload = b"abcdefgh"
        assert upload(client, headers, "batch-reserve", payload, chunk=payload[:3]).status_code == 200
        capacity = client.get("/sync/buffer", headers=other).json()
        assert (capacity["reserved_bytes"], capacity["received_bytes"], capacity["available_bytes"]) == (8, 3, 4)
        blocked = upload(client, other, "batch-other", b"12345")
        assert blocked.status_code == 429 and blocked.headers["Retry-After"] == "2"
        assert blocked.json()["detail"]["code"] == "upload_buffer_full"
        assert pc.BATCHES["batch-other"]["files"] == {}
        # Reconstruct capacity from the ledger, not an in-memory reservation counter.
        pc.BATCHES["batch-reserve"]["active_uploads"] = 99
        pc._save_batches_ledger_locked()
        pc.BATCHES.clear()
        pc._load_batches_ledger()
        assert pc.BATCHES["batch-reserve"]["active_uploads"] == 0
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 8
        assert upload(client, headers, "batch-reserve", payload, offset=3, chunk=payload[3:]).json()["sha256_verified"]
        # Peer callers see only aggregate capacity, with no phone identifiers.
        assert member["member_id"] not in str(capacity)


def test_simultaneous_phones_cannot_overbook_buffer(pc):
    _, alice = pairing(pc, "Alice")
    _, bob = pairing(pc, "Bob")
    async def exercise():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=pc.sync_app), base_url="https://pc.test") as client:
            for headers, batch in ((alice, "batch-alice"), (bob, "batch-bob")):
                await client.post("/sync/handshake", headers=headers, json={"batch_id": batch})
            async def send(headers, batch, data):
                return await client.post("/sync/upload-drafts", headers={**headers, "X-Batch-Id": batch,
                    "X-File-Hash": hashlib.sha256(data).hexdigest(), "X-Total-Bytes": str(len(data))}, content=data)
            responses = await asyncio.gather(send(alice, "batch-alice", b"abcdefgh"), send(bob, "batch-bob", b"12345678"))
            assert sorted(response.status_code for response in responses) == [200, 429]
            assert (await client.get("/sync/buffer", headers=alice)).json()["reserved_bytes"] == 8
    asyncio.run(exercise())


def test_upload_next_batch_while_processing_and_release_only_after_ack(pc):
    member, headers = pairing(pc)
    started, release = threading.Event(), threading.Event()
    class Pipeline:
        def available_models(self):
            return []
        def process_file(self, path, digest, media_type, input_kind):
            started.set()
            assert release.wait(5), "Test did not release inference"
            return {"file_hash": digest, "ai_upgraded": True}
    with TestClient(pc.sync_app) as client, patch.object(pc, "PIPELINE", Pipeline()):
        for bid in ("batch-first", "batch-next"):
            client.post("/sync/handshake", headers=headers, json={"batch_id": bid})
        assert upload(client, headers, "batch-first", b"abcdefgh").status_code == 200
        assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "batch-first"}).status_code == 200
        first = pc.JOB_QUEUE.get_nowait()
        worker_errors = []
        def worker():
            try:
                with patch.object(pc.JOB_QUEUE, "get", side_effect=[first, SystemExit()]):
                    pc.family_worker_loop()
            except SystemExit:
                pass
            except Exception as error:
                worker_errors.append(error)
        thread = threading.Thread(target=worker)
        thread.start()
        try:
            assert started.wait(3)
            assert upload(client, headers, "batch-next", b"1234").status_code == 200
            assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "batch-next"}).json()["state"] == "queued"
            assert pc.BATCHES["batch-first"]["state"] == "processing"
            assert client.get("/sync/buffer", headers=headers).json()["available_bytes"] == 0
        finally:
            release.set()
            thread.join(timeout=5)
        assert not thread.is_alive() and not worker_errors
        pulled = client.get("/sync/pull-delta?batch_id=batch-first", headers=headers)
        assert pulled.status_code == 200
        assert client.get("/sync/buffer", headers=headers).json()["available_bytes"] == 0
        ack = {"batch_id": "batch-first", "delta_sha256": pulled.headers["X-Delta-Sha256"]}
        with patch.object(pc, "_wipe_batch_temp_files", return_value=(False, "locked")):
            assert client.post("/sync/ack", headers=headers, json=ack).json()["cleanup_pending"]
        assert client.get("/sync/buffer", headers=headers).json()["available_bytes"] == 0
        assert client.post("/sync/ack", headers=headers, json=ack).json()["cleaned"]
        assert client.get("/sync/buffer", headers=headers).json()["available_bytes"] == 8
        assert not (pc.TEMP_UPLOADS_DIR / member["member_id"] / "batch-first").exists()


def test_bad_hash_releases_reservation_and_oversized_file_is_rejected(pc):
    _, headers = pairing(pc)
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-errors"})
        oversized = upload(client, headers, "batch-errors", b"a" * 13)
        assert oversized.status_code == 413
        assert oversized.json()["detail"]["code"] == "file_exceeds_buffer"
        assert oversized.json()["detail"]["retryable"] is False
        assert upload(client, headers, "batch-errors", b"abcdefgh", chunk=b"12345678").status_code == 422
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 0


def test_final_chunk_crash_recovers_verified_eof(pc):
    _, headers = pairing(pc)
    payload = b"abcdefgh"
    digest = hashlib.sha256(payload).hexdigest()
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-crash"})
        upload(client, headers, "batch-crash", payload, chunk=payload[:3])
        # The bytes reached disk, but the process died before metadata commit.
        meta = pc.BATCHES["batch-crash"]["files"][digest]
        from pathlib import Path
        Path(meta["path"]).write_bytes(payload)
        pc.BATCHES.clear()
        pc._load_batches_ledger()
        recovered = client.get("/sync/batch-state?batch_id=batch-crash", headers=headers).json()["files"][digest]
        assert recovered["bytes_received"] == len(payload)
        assert recovered["complete"] and recovered["sha256_verified"]
        assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "batch-crash"}).status_code == 200


def test_locked_revocation_keeps_reservation_until_reaper_verifies_delete(pc):
    _, headers = pairing(pc)
    payload = b"abcdefgh"
    digest = hashlib.sha256(payload).hexdigest()
    from pathlib import Path
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-revoke"})
        upload(client, headers, "batch-revoke", payload)
        with patch.object(Path, "unlink", side_effect=PermissionError("locked")):
            response = client.post("/sync/revoke-items", headers=headers, json={"batch_id": "batch-revoke", "file_hashes": [digest]})
        assert response.status_code == 200
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 8
        pc.BATCHES.clear()
        pc._load_batches_ledger()
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 8
        pc.reap_expired_batches()
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 0


def test_removing_phone_keeps_locked_originals_charged_and_revokes_access(pc):
    member, headers = pairing(pc)
    _, other = pairing(pc, "Other phone")
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "batch-unpair"})
        upload(client, headers, "batch-unpair", b"abcdefgh")
        with patch.object(pc, "_wipe_batch_temp_files", return_value=(False, "locked")):
            pc.MEMBER_STORE.delete_member(member["member_id"])
        assert client.get("/sync/buffer", headers=headers).status_code == 401
        assert pc.BATCHES["batch-unpair"]["state"] == "cleanup_pending"
        assert client.get("/sync/buffer", headers=other).json()["reserved_bytes"] == 8
        pc.reap_expired_batches()
        assert client.get("/sync/buffer", headers=other).json()["reserved_bytes"] == 0


def test_last_photo_cannot_cross_capacity_and_can_be_retried_later(pc):
    _, headers = pairing(pc)
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "boundary-first"})
        assert upload(client, headers, "boundary-first", b"a" * 8).status_code == 200
        rejected = upload(client, headers, "boundary-first", b"b" * 5)
        assert rejected.status_code == 413
        assert rejected.json()["detail"]["code"] == "batch_exceeds_buffer"
        assert len(pc.BATCHES["boundary-first"]["files"]) == 1
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 8
        assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": "boundary-first"}).status_code == 200
        client.post("/sync/handshake", headers=headers, json={"batch_id": "boundary-next"})
        assert upload(client, headers, "boundary-next", b"b" * 5).status_code == 429


def test_declared_video_larger_than_two_gib_is_not_read_or_reserved(pc, monkeypatch):
    monkeypatch.setattr(pc, "UPLOAD_BUFFER_BYTES", 2 * 1024 ** 3)
    _, headers = pairing(pc)
    with TestClient(pc.sync_app) as client:
        client.post("/sync/handshake", headers=headers, json={"batch_id": "large-video"})
        response = client.post("/sync/upload-drafts", headers={**headers, "X-Batch-Id": "large-video",
            "X-File-Hash": "a" * 64, "X-Total-Bytes": str(2 * 1024 ** 3 + 1)}, content=b"not-admitted")
        assert response.status_code == 413
        assert response.json()["detail"]["max_file_bytes"] == 2 * 1024 ** 3
        assert not pc.BATCHES["large-video"]["files"]
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 0


def test_segment_manifest_source_binding_timeline_and_source_revocation(pc):
    member, headers = pairing(pc)
    source = "c" * 64
    payloads = [b"part-1", b"part-2"]
    with TestClient(pc.sync_app) as client:
        handshake = client.post("/sync/handshake", headers=headers, json={"batch_id": "segment-0"}).json()
        assert "video_segments_v1" in handshake["capabilities"]
        assert handshake["media_scheduling"]["order"] == ["image", "video"]
        invalid = client.post("/sync/plan", headers=headers, json={"media_items": [
            {"file_hash": "d" * 64, "input_kind": "original_segment", "media_type": "video"}]})
        assert invalid.status_code == 400
        for index, payload in enumerate(payloads):
            bid = "segment-" + str(index)
            client.post("/sync/handshake", headers=headers, json={"batch_id": bid})
            digest = hashlib.sha256(payload).hexdigest()
            sent = client.post("/sync/upload-drafts", headers={**headers, "X-Batch-Id": bid,
                "X-File-Hash": digest, "X-Total-Bytes": str(len(payload)), "X-Input-Kind": "original_segment",
                "X-Source-File-Hash": source}, content=payload)
            assert sent.status_code == 200
            meta = {"file_hash": digest, "media_type": "video", "input_kind": "original_segment",
                "video_segment": {"source_file_hash": source, "index": index, "count": 2,
                    "source_start_sec": index * 10, "source_end_sec": (index + 1) * 10}}
            if index == 0:
                assert client.post("/sync/trigger-upgrade", headers=headers, json={"batch_id": bid}).status_code == 400
                mismatch = {**meta, "video_segment": {**meta["video_segment"], "source_file_hash": "a" * 64}}
                assert client.post("/sync/trigger-upgrade", headers=headers,
                    json={"batch_id": bid, "media_items": [mismatch]}).status_code == 409
                assert client.post("/sync/trigger-upgrade", headers=headers,
                    json={"batch_id": bid, "media_items": [meta]}).status_code == 200
                pc.PC_STORE.authorize(member["member_id"], digest, meta)
        # Excluding the original also removes queued and currently uploading parts.
        response = client.post("/sync/revoke-items", headers=headers,
            json={"batch_id": "segment-0", "file_hashes": [source]})
        assert response.status_code == 200
        assert client.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 0
        for payload in payloads:
            assert pc.PC_STORE.generation(member["member_id"], hashlib.sha256(payload).hexdigest()) is None


def test_reference_phone_seals_partial_batch_and_drains_without_deadlock(pc, tmp_path, monkeypatch, split_fixture):
    import json
    from examples.phone_sync_client import sync
    monkeypatch.setattr(pc, "UPLOAD_BUFFER_BYTES", 18)
    _, headers = pairing(pc)
    _, other = pairing(pc, "Other")
    processed = []
    rejected_uploads = []
    class Pipeline:
        def available_models(self):
            return []
        def process_pc_batch(self, library, work, on_complete):
            results = []
            for item in work:
                result = {"file_hash": item["file_hash"], "ai_upgraded": True}
                processed.append(item["file_hash"])
                results.append(result)
                on_complete(result)
            return results
    photos = []
    for index in range(3):
        path = tmp_path / f"photo-{index}.jpg"
        path.write_bytes(bytes([index]) * 8)
        photos.append(path)
    with TestClient(pc.sync_app) as transport, patch.object(pc, "PIPELINE", Pipeline()):
        transport.post("/sync/handshake", headers=other, json={"batch_id": "occupied"})
        assert upload(transport, other, "occupied", b"busy").status_code == 200
        class Phone:
            def request(self, method, path, value=None, data=None, headers=None):
                response = transport.request(method, path, headers={**auth, **(headers or {})}, json=value, content=data)
                if path == "/sync/upload-drafts" and response.status_code == 429:
                    rejected_uploads.append(response.json()["detail"]["code"])
                if path == "/sync/handshake" and response.status_code == 200:
                    payload = response.json()
                    payload["upload_buffer"]["recommended_batch_bytes"] = 18
                    payload["media_scheduling"]["image_batch_bytes"] = 18
                    payload["oversized_media"]["segment_target_bytes"] = payload["max_file_bytes"]
                    return 200, dict(response.headers), json.dumps(payload).encode()
                return response.status_code, dict(response.headers), response.content
            def json(self, method, path, value=None):
                code, _, raw = self.request(method, path, value=value)
                assert code == 200, raw
                return json.loads(raw)
        auth = headers
        def worker():
            try:
                pc.family_worker_loop()
            except SystemExit:
                pass
        original_get = pc.JOB_QUEUE.get
        def next_job(*args, **kwargs):
            value = original_get(*args, **kwargs)
            if value is None:
                raise SystemExit()
            return value
        with patch.object(pc.JOB_QUEUE, "get", side_effect=next_job):
            thread = threading.Thread(target=worker, daemon=True)
            thread.start()
            try:
                sync(Phone(), photos, tmp_path / "phone")
                # Exercise the same oversized-source path at a smaller byte budget,
                # recovering the unsent source from durable state with no CLI paths.
                _, source, maximum, _ = split_fixture
                monkeypatch.setattr(pc, "UPLOAD_BUFFER_BYTES", maximum)
                video_state = tmp_path / "video-phone"
                video_state.mkdir()
                (video_state / "session.json").write_text(json.dumps({"pending": {}, "completed": {},
                    "waiting": [{"path": str(source), "media_type": "video", "total_bytes": source.stat().st_size}]}))
                sync(Phone(), [], video_state)
                restored = json.loads((video_state / "session.json").read_text())
                source_hash = hashlib.sha256(source.read_bytes()).hexdigest()
                assert source_hash in restored["completed"] and not restored["pending"] and not restored["waiting"]
                assert len(restored["sources"][source_hash]["segment_hashes"]) >= 2
            finally:
                pc.JOB_QUEUE.put(None)
                thread.join(5)
        assert not thread.is_alive()
        state = json.loads((tmp_path / "phone/session.json").read_text())
        assert len(state["completed"]) == 3 and not state["pending"] and not state["waiting"]
        assert len(set(processed)) == len(processed) and len(processed) > 3
        assert "upload_buffer_full" in rejected_uploads
        assert transport.get("/sync/buffer", headers=headers).json()["reserved_bytes"] == 4
        # Reconnecting with the same paths does not create empty unacknowledged batches.
        before = len(pc.BATCHES)
        sync(Phone(), photos, tmp_path / "phone")
        assert len(pc.BATCHES) == before
