"""Smoke-test the packaged server using separate ports and disposable local state."""
import json
import hashlib
import os
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.request
from pathlib import Path

from ai_gallery_pc.engine import PcEngine, StageRunner
from ai_gallery_pc.store import PcStore
from examples.phone_sync_client import SyncClient, sync


class CachedFixtureRunner(StageRunner):
    """Transport fixture only: preseed derived stages without invoking GPU models."""
    def run(self, stage, request, scratch):
        return {"prepare": {"frames": []}, "faces": {"observations": []},
            "captions": {"captions": [{"text": "Transport fixture", "start_sec": None, "end_sec": None}]},
            "ocr": {"ocr": []}, "speech": {"utterances": [], "transcript_status": "not_applicable"},
            "embedding": {"vectors": []}}[stage]


def free_port():
    with socket.socket() as endpoint:
        endpoint.bind(("127.0.0.1", 0))
        return endpoint.getsockname()[1]


def main():
    root = Path(__file__).parent.parent.resolve()
    artifacts = root / "test_artifacts"
    with tempfile.TemporaryDirectory(prefix="exe-startup-", dir=artifacts) as temporary:
        data = Path(temporary)
        shutil.copyfile(artifacts / "backend-data/pipeline_settings.json", data / "pipeline_settings.json")
        ui_port, sync_port = free_port(), free_port()
        while sync_port == ui_port:
            sync_port = free_port()
        environment = {**os.environ, "AI_GALLERY_DATA_DIR": str(data), "AI_GALLERY_MODELS_DIR": str(artifacts / "models"),
            "AI_GALLERY_UI_PORT": str(ui_port), "AI_GALLERY_PORT": str(sync_port)}
        with (artifacts / "executable-startup.log").open("w", encoding="utf-8") as log:
            process = subprocess.Popen([str(root / "dist/AI-Gallery-PC-Companion.exe")], env=environment, stdout=log, stderr=log)
            try:
                deadline = time.monotonic() + 45
                while True:
                    try:
                        with urllib.request.urlopen(f"http://127.0.0.1:{ui_port}/", timeout=2) as response:
                            html = response.read().decode()
                        break
                    except OSError:
                        if process.poll() is not None or time.monotonic() > deadline:
                            raise RuntimeError("Packaged server did not become ready; inspect executable-startup.log")
                        threading.Event().wait(0.3)
                assert 'id="installRecBtn"' not in html and "async function installModels" not in html
                token = json.loads((data / "admin_credentials.json").read_text())["token"]
                request = urllib.request.Request(f"http://127.0.0.1:{ui_port}/api/dashboard", headers={"X-Dashboard-Token": token})
                with urllib.request.urlopen(request, timeout=30) as response:
                    dashboard = json.load(response)
                assert len(dashboard["models"]) == 6 and all(model["status"] == "ready" for model in dashboard["models"]), dashboard["models"]
                # The test certificate is locally generated; this probe checks HTTPS startup.
                with urllib.request.urlopen(f"https://127.0.0.1:{sync_port}/health", context=ssl._create_unverified_context(), timeout=5) as response:
                    health = json.load(response)
                assert health["protocol_version"] == 3
                assert dashboard["upload_buffer"]["capacity_bytes"] == 2 * 1024 ** 3
                assert 'id="bufferStatus"' in html
                def admin(path, body):
                    request = urllib.request.Request(f"http://127.0.0.1:{ui_port}" + path,
                        data=json.dumps(body).encode(), headers={"X-Dashboard-Token": token, "Content-Type": "application/json"})
                    with urllib.request.urlopen(request, timeout=10) as response:
                        return json.load(response)
                member = admin("/api/members", {"name": "Executable transport verification"})
                pairing = admin(f"/api/members/{member['member_id']}/reveal-pairing", {})
                origin = f"https://127.0.0.1:{sync_port}"
                try:
                    SyncClient(origin, "0" * 64).request("GET", "/health")
                    raise AssertionError("Incorrect TLS fingerprint was accepted")
                except ssl.SSLError:
                    pass
                phone = SyncClient(origin, dashboard["tls_sha256"])
                paired = phone.json("POST", "/pair/exchange-pin", {"pin": pairing["pin"]})
                phone.token = paired["token"]
                handshake = phone.json("POST", "/sync/handshake", {"batch_id": "exe-buffer-check", "protocol_version": 3})
                assert "upload_buffer_v1" in handshake["capabilities"]
                assert {"media_groups_v1", "video_segments_v1"}.issubset(handshake["capabilities"])
                assert handshake["media_scheduling"]["order"] == ["image", "video"]
                assert handshake["media_scheduling"]["image_group_items"] == 64
                assert handshake["media_scheduling"]["video_group_items"] == 8
                assert {"identity_state_v1", "observation_identity_v1"}.issubset(handshake["capabilities"])
                assert handshake["identity_sync"]["reference_photos_per_person"] == 15
                identity_store = PcStore(data / "pc_index.sqlite3")
                identity_hash = "d" * 64
                generation = identity_store.authorize(member["member_id"], identity_hash, {})
                observation = identity_store.ingest_faces(member["member_id"], identity_hash, "transport-only",
                    [{"signature": [1, 0, 0], "bbox_norm": [0.1, 0.1, 0.4, 0.5], "timestamp_sec": None}], generation)[0]
                assignment = {"decision_id": "fixture-assignment", "edit_revision": 1,
                    "observation_id": observation["observation_id"], "person_uuid": "fixture-alias",
                    "confirmed": True, "action": "link"}
                edited = phone.json("POST", "/sync/identity-decisions", {"people_edits": [
                    {"person_uuid": "fixture-person", "edit_revision": 1, "display_name": "Alice"},
                    {"person_uuid": "fixture-alias", "edit_revision": 1, "display_name": "Bob"}],
                    "decisions": [assignment]})
                assert edited["applied"]["decisions"][0]["status"] == "applied"
                page = phone.json("GET", "/sync/identity-state?entity=observations")
                assert page["items"][0]["person_uuid"] == "fixture-alias"
                phone.json("POST", "/sync/identity-decisions", {"people_edits": [
                    {"person_uuid": "fixture-alias", "edit_revision": 2, "display_name": "Bob",
                        "merged_into_uuid": "fixture-person"}], "decisions": []})
                assert phone.json("GET", "/sync/identity-state?entity=observations")["items"][0]["person_uuid"] == "fixture-person"
                phone.json("POST", "/sync/identity-decisions", {"people_edits": [
                    {"person_uuid": "fixture-alias", "edit_revision": 3, "display_name": "Robert",
                        "merged_into_uuid": None}], "decisions": []})
                restored = phone.json("GET", "/sync/identity-state?entity=observations")["items"][0]
                assert restored["person_uuid"] == "fixture-alias" and restored["display_name"] == "Robert"
                assert restored["identity_basis"] == "phone_confirmed" and "signature" not in restored
                code, _, _ = phone.request("GET", "/sync/identity-state?expected_version=" + str(page["identity_version"]))
                assert code == 409
                code, _, raw = phone.request("POST", "/sync/upload-drafts", data=b"too-large",
                    headers={"X-Batch-Id": "exe-buffer-check", "X-File-Hash": "b" * 64,
                        "X-Total-Bytes": str(handshake["max_file_bytes"] + 1)})
                assert code == 413 and json.loads(raw)["detail"]["code"] == "file_exceeds_buffer"
                assert phone.json("GET", "/sync/buffer")["reserved_bytes"] == 0
                expected_dimensions = json.loads((data / "pipeline_settings.json").read_text())["embedding_dimensions"]
                assert handshake["embedding_dimensions"] == expected_dimensions
                assert handshake["embedding_normalization"] == "l2"
                if expected_dimensions == 256:
                    assert handshake["embedding_profile"].endswith("-mrl256")
                payload = b"verified transport bytes"
                digest = hashlib.sha256(payload).hexdigest()
                code, _, raw = phone.request("POST", "/sync/upload-drafts", data=payload,
                    headers={"X-Batch-Id": "exe-buffer-check", "X-File-Hash": digest,
                        "X-Total-Bytes": str(len(payload)), "X-Byte-Offset": "0"})
                assert code == 200 and json.loads(raw)["sha256_verified"]
                assert phone.json("GET", "/sync/buffer")["reserved_bytes"] == len(payload)
                phone.json("POST", "/sync/revoke-items", {"batch_id": "exe-buffer-check", "file_hashes": [digest]})
                assert phone.json("GET", "/sync/buffer")["reserved_bytes"] == 0
                # Exercise the reference uploader and durable importer against real HTTPS.
                # Preseed six synthetic stage records so this transport check does not
                # compete with the real inference corpus or claim model accuracy.
                store = PcStore(data / "pc_index.sqlite3")
                config = json.loads((data / "pipeline_settings.json").read_text())
                fixture = data / "transport-fixture.jpg"
                fixture.write_bytes(b"cached transport fixture")
                fixture_hash = hashlib.sha256(fixture.read_bytes()).hexdigest()
                store.authorize(member["member_id"], fixture_hash, {"media_type": "image", "input_kind": "original"})
                engine = PcEngine(store, CachedFixtureRunner("unused", artifacts / "models", config))
                assert engine.process(member["member_id"], fixture, fixture_hash, "image")["all_required_stages_ok"]
                fixture_paths, fixture_hashes, fixture_metadata = [fixture], [fixture_hash], {}
                for index, kind in enumerate(("video", "image", "video", "image", "video")):
                    path = data / (f"transport-{index}." + ("mp4" if kind == "video" else "jpg"))
                    path.write_bytes(f"cached transport fixture {index}".encode())
                    key = hashlib.sha256(path.read_bytes()).hexdigest()
                    meta = {"file_hash": key, "media_type": kind, "input_kind": "original"}
                    if index == 4:
                        meta.update(input_kind="original_segment", video_segment={"source_file_hash": "c" * 64,
                            "index": 1, "count": 2, "source_start_sec": 10, "source_end_sec": 20})
                    store.authorize(member["member_id"], key, meta)
                    assert engine.process(member["member_id"], path, key, kind, input_kind=meta["input_kind"], metadata=meta)["all_required_stages_ok"]
                    fixture_paths.append(path)
                    fixture_hashes.append(key)
                    fixture_metadata[str(path)] = meta
                sync(phone, fixture_paths, data / "simulated-phone", fixture_metadata)
                client_state = json.loads((data / "simulated-phone/session.json").read_text())
                assert set(fixture_hashes).issubset(client_state["completed"]) and not client_state["pending"] and not client_state["waiting"]
                delivered = [item for path in (data / "simulated-phone/deltas").glob("*.json") for item in json.loads(path.read_text())["items"]]
                segmented = [item for item in delivered if item.get("input_kind") == "original_segment"]
                assert len(segmented) == 1 and segmented[0]["source_file_hash"] == "c" * 64
                assert segmented[0]["timeline"] == "original_source"
                assert phone.json("GET", "/sync/buffer")["reserved_bytes"] == 0
                report = {"status": "passed", "https_health": health, "ready_engines": len(dashboard["models"]),
                    "manual_install_controls": False, "hardware": dashboard["hardware"],
                    "upload_buffer_bytes": dashboard["upload_buffer"]["capacity_bytes"],
                    "tls_pin_rejection": "passed", "authenticated_upload_and_revocation": "passed",
                    "embedding_dimensions": handshake["embedding_dimensions"], "embedding_profile": handshake["embedding_profile"],
                    "reference_client_cached_delivery_and_ack": "passed", "delivery_fixture": "synthetic_cached_stages",
                    "media_scheduling": handshake["media_scheduling"], "oversized_file_rejection": "passed",
                    "homogeneous_cached_delivery_files": len(delivered), "segment_cached_source_mapping": "passed",
                    "identity_reference_target": 15, "identity_startup_merge_undo_rename": "passed"}
                (artifacts / "verified-executable.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
                print(json.dumps(report))
            finally:
                subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=log, stderr=log, timeout=10)
                process.wait(timeout=10)


if __name__ == "__main__":
    main()
