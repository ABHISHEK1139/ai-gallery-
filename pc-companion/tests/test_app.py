import ast
import hashlib
import importlib
import json
import os
import queue
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import ModuleType
from unittest.mock import patch

import httpx


def _load_isolated_app(tmp_dir: Path):
    os.environ["AI_GALLERY_SKIP_VENV"] = "1"
    os.environ["AI_GALLERY_DATA_DIR"] = str(tmp_dir)
    pc_dir = str(Path(__file__).resolve().parent.parent)
    if pc_dir not in sys.path:
        sys.path.insert(0, pc_dir)
    sys.modules.pop("ai_gallery_pc.server", None)
    return importlib.import_module("ai_gallery_pc.server")


class PcCompanionTestCase(unittest.IsolatedAsyncioTestCase):
    def test_requirements_ai_pins_compatible_versions(self):
        req_path = Path(__file__).resolve().parent.parent / "requirements/ai.txt"
        text = req_path.read_text(encoding="utf-8")
        self.assertIn("sentence-transformers==6.3.0", text)
        self.assertIn("transformers==5.26.0", text)
        self.assertIn("pillow==11.0.0", text)
        self.assertIn("numpy==1.26.4", text)
        self.assertNotIn("transformers==4.51.3", text)
        self.assertNotIn("sentence-transformers==6.1.0", text)

    def test_model_specs_and_revision_pinning(self):
        with tempfile.TemporaryDirectory() as tmp:
            pc = _load_isolated_app(Path(tmp))
            installer = pc.SelfManagedAiInstaller()
            specs = installer._build_model_specs()
            emb_pkgs = specs["embeddings"]["packages"]
            self.assertIn("sentence-transformers==6.3.0", emb_pkgs)
            self.assertIn("transformers==5.26.0", emb_pkgs)
            self.assertIn("pillow==11.0.0", emb_pkgs)
            self.assertIn("pillow==11.0.0", specs["ocr"]["packages"])
            self.assertIn("numpy==1.26.4", specs["speech"]["packages"])
            self.assertIn("faster-whisper==1.1.0", specs["speech"]["packages"])
            self.assertTrue(hasattr(installer, "_install_lock"))

            loaded = []

            class FakeModel:
                def __init__(self, model_id, **kwargs):
                    loaded.append((model_id, kwargs))

                def encode(self, _value, **kwargs):
                    return [0.1] * 256

            fake_st = ModuleType("sentence_transformers")
            fake_st.SentenceTransformer = FakeModel
            with patch.dict(sys.modules, {"sentence_transformers": fake_st}):
                pc.RealAiPipeline()._get_embed_model()

            self.assertTrue(loaded, "Expected SentenceTransformer to be invoked")
            self.assertEqual(loaded[0][0], pc.EMBEDDING_MODEL_ID)
            self.assertEqual(loaded[0][1].get("revision"), pc.EMBEDDING_MODEL_HUB_REVISION)

            worker_script = pc.RealAiPipeline._build_external_worker_loop_script()
            ast.parse(worker_script)
            self.assertIn("revision=revision", worker_script)

    def test_load_batches_ledger_detects_same_size_corruption_on_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("LedgerTest")
            bid = "batch_ledger_corrupt"
            fhash = "a" * 64
            good_bytes = b"authentic-jpeg-payload-1234"
            bad_bytes = b"corrupted-jpeg-payload-1234"
            self.assertEqual(len(good_bytes), len(bad_bytes))
            good_sha = hashlib.sha256(good_bytes).hexdigest()

            batch_dir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid
            batch_dir.mkdir(parents=True, exist_ok=True)
            fpath = batch_dir / f"{fhash}.bin"
            fpath.write_bytes(bad_bytes)

            with pc.BATCHES_LOCK:
                pc.BATCHES.clear()
                pc.BATCHES[bid] = {
                    "batch_id": bid,
                    "member_id": member["member_id"],
                    "state": "queued",
                    "files": {
                        fhash: {
                            "path": str(fpath),
                            "bytes_received": len(good_bytes),
                            "total_bytes": len(good_bytes),
                            "expected_sha256": good_sha,
                            "input_kind": "original",
                            "complete": True,
                            "sha256_verified": True,
                        }
                    },
                    "total_batch_bytes": len(good_bytes),
                    "revoked_hashes": [],
                    "created_at": time.time(),
                    "updated_at": time.time(),
                }
                pc._save_batches_ledger_locked()

            pc._load_batches_ledger()
            reloaded = pc.BATCHES[bid]
            self.assertEqual(reloaded["state"], "uploading")
            self.assertFalse(reloaded["files"][fhash]["complete"])
            self.assertFalse(reloaded["files"][fhash]["sha256_verified"])
            self.assertEqual(reloaded["files"][fhash]["bytes_received"], 0)
            self.assertFalse(fpath.exists())

    async def test_sync_lifecycle_revocation_in_queued_state_and_orphan_pruning(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)

            member = pc.MEMBER_STORE.create_member("Alice")
            pin_info = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)
            pin = pin_info["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55555))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                ex1 = await client.post("/pair/exchange-pin", json={"pin": pin})
                self.assertEqual(ex1.status_code, 200)
                token = ex1.json()["token"]
                ex2 = await client.post("/pair/exchange-pin", json={"pin": pin})
                self.assertEqual(ex2.status_code, 401)

                headers = {"Authorization": f"Bearer {token}"}
                bid = "batch_e2e_01"

                hs = await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})
                self.assertEqual(hs.status_code, 200)
                self.assertIsInstance(hs.json()["available_models"], list)

                keep_bytes = b"keep-payload"
                rev_bytes = b"revoke-payload"
                orphan_bytes = b"orphan-video-payload"
                keep_hash = hashlib.sha256(keep_bytes).hexdigest()
                rev_hash = hashlib.sha256(rev_bytes).hexdigest()
                orphan_hash = hashlib.sha256(orphan_bytes).hexdigest()

                for fh, data, ikind in [
                    (keep_hash, keep_bytes, "original"),
                    (rev_hash, rev_bytes, "original"),
                    (orphan_hash, orphan_bytes, "proxy_720p"),
                ]:
                    up = await client.post(
                        "/sync/upload-drafts",
                        headers={
                            **headers,
                            "X-Batch-Id": bid,
                            "X-File-Hash": fh,
                            "X-Byte-Offset": "0",
                            "X-Total-Bytes": str(len(data)),
                            "X-Payload-Sha256": fh,
                            "X-Input-Kind": ikind,
                        },
                        content=data,
                    )
                    self.assertEqual(up.status_code, 200)
                    self.assertTrue(up.json()["complete"])

                ep = await client.post(
                    "/sync/upload-edits",
                    headers=headers,
                    json={"batch_id": bid, "page_index": 0, "page_total": 1, "note_edits": []},
                )
                self.assertEqual(ep.status_code, 200)
                staged_dir = pc.PROFILES_DIR / member["member_id"] / f"staged_edits_{bid}"
                self.assertTrue(staged_dir.exists())

                trig = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={
                        "batch_id": bid,
                        "revoked_file_hashes": [rev_hash],
                        "media_items": [{"file_hash": keep_hash, "media_type": "image", "input_kind": "original"}],
                    },
                )
                self.assertEqual(trig.status_code, 200)
                self.assertEqual(trig.json()["state"], "queued")
                self.assertNotIn(rev_hash, pc.BATCHES[bid]["files"])
                self.assertNotIn(orphan_hash, pc.BATCHES[bid]["files"])
                self.assertIn(keep_hash, pc.BATCHES[bid]["files"])
                self.assertFalse(staged_dir.exists())

                late = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={
                        "batch_id": bid,
                        "revoked_file_hashes": [keep_hash],
                        "media_items": [],
                    },
                )
                self.assertEqual(late.status_code, 200)
                self.assertNotIn(keep_hash, pc.BATCHES[bid]["files"])
                self.assertIn(keep_hash, pc.BATCHES[bid]["revoked_hashes"])

                staged_dir.mkdir(parents=True, exist_ok=True)
                (staged_dir / "page_0000.json").write_text("{}", encoding="utf-8")
                delta_payload = {"batch_id": bid, "items": []}
                _, digest = pc._canonical_delta_bytes(delta_payload)
                with pc.BATCHES_LOCK:
                    pc.BATCHES[bid]["state"] = "ready"
                    pc.BATCHES[bid]["result_delta"] = delta_payload
                    pc.BATCHES[bid]["delta_sha256"] = digest

                pulled = await client.get(f"/sync/pull-delta?batch_id={bid}", headers=headers)
                self.assertEqual(pulled.status_code, 200)
                self.assertEqual(pulled.headers["X-Delta-Sha256"], digest)

                acked = await client.post(
                    "/sync/ack",
                    headers=headers,
                    json={"batch_id": bid, "delta_sha256": digest},
                )
                self.assertEqual(acked.status_code, 200)
                self.assertTrue(acked.json()["cleaned"])
                self.assertFalse(staged_dir.exists())

    def test_load_batches_ledger_detects_oversized_and_complete_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("OversizeTest")
            bid = "batch_ledger_oversize"
            fhash = "b" * 64
            good_bytes = b"good-1234"
            good_sha = hashlib.sha256(good_bytes).hexdigest()

            batch_dir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid
            batch_dir.mkdir(parents=True, exist_ok=True)
            fpath = batch_dir / f"{fhash}.bin"
            fpath.write_bytes(good_bytes + b"-extra-garbage")

            with pc.BATCHES_LOCK:
                pc.BATCHES.clear()
                pc.BATCHES[bid] = {
                    "batch_id": bid,
                    "member_id": member["member_id"],
                    "state": "queued",
                    "files": {
                        fhash: {
                            "path": str(fpath),
                            "bytes_received": len(good_bytes) + 14,
                            "total_bytes": len(good_bytes),
                            "expected_sha256": good_sha,
                            "input_kind": "original",
                            "complete": True,
                            "sha256_verified": True,
                        }
                    },
                    "total_batch_bytes": len(good_bytes) + 14,
                    "revoked_hashes": [],
                    "created_at": time.time(),
                    "updated_at": time.time(),
                }
                pc._save_batches_ledger_locked()

            pc._load_batches_ledger()
            reloaded = pc.BATCHES[bid]
            self.assertEqual(reloaded["state"], "uploading")
            self.assertFalse(reloaded["files"][fhash]["complete"])
            self.assertEqual(reloaded["files"][fhash]["bytes_received"], 0)
            self.assertFalse(fpath.exists())

    async def test_upload_edits_validation_stale_page_wipe_and_all_revoked_pruning(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("EditsAndRevoke")
            pin = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55556))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                token = (await client.post("/pair/exchange-pin", json={"pin": pin})).json()["token"]
                headers = {"Authorization": f"Bearer {token}"}
                bid = "batch_edits_v6"
                await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})

                for bad_payload in [
                    {"batch_id": bid, "page_index": "not_int", "page_total": 1},
                    {"batch_id": bid, "page_index": 0, "page_total": 0},
                    {"batch_id": bid, "page_index": True, "page_total": 2},
                ]:
                    bad = await client.post("/sync/upload-edits", headers=headers, json=bad_payload)
                    self.assertEqual(bad.status_code, 400, f"Expected 400 for {bad_payload}")

                # Stage 2 pages then retry from page_index=0 with 1 page -> stale page_00001 must be removed
                r0 = await client.post(
                    "/sync/upload-edits",
                    headers=headers,
                    json={"batch_id": bid, "page_index": 0, "page_total": 2, "note_edits": [{"file_hash": "a" * 64, "note_revision": 1, "body": "first"}]},
                )
                r1 = await client.post(
                    "/sync/upload-edits",
                    headers=headers,
                    json={"batch_id": bid, "page_index": 1, "page_total": 2, "note_edits": [{"file_hash": "a" * 64, "note_revision": 999, "body": "stale page"}]},
                )
                self.assertEqual(r0.status_code, 200)
                self.assertEqual(r1.status_code, 200)
                staged_dir = pc.PROFILES_DIR / member["member_id"] / f"staged_edits_{bid}"
                self.assertTrue((staged_dir / "page_00001.json").exists())

                retry0 = await client.post(
                    "/sync/upload-edits",
                    headers=headers,
                    json={"batch_id": bid, "page_index": 0, "page_total": 1, "note_edits": [{"file_hash": "a" * 64, "note_revision": 2, "body": "replacement"}]},
                )
                self.assertEqual(retry0.status_code, 200)
                self.assertFalse((staged_dir / "page_00001.json").exists())

                # Upload two files, then send media_items=[file1] + revoked=[file1] -> built_meta is empty,
                # BOTH file1 (revoked) and file2 (orphan) must be pruned!
                d1 = b"file-one"
                d2 = b"file-two"
                h1 = hashlib.sha256(d1).hexdigest()
                h2 = hashlib.sha256(d2).hexdigest()
                for fh, data in [(h1, d1), (h2, d2)]:
                    up = await client.post(
                        "/sync/upload-drafts",
                        headers={
                            **headers,
                            "X-Batch-Id": bid,
                            "X-File-Hash": fh,
                            "X-Byte-Offset": "0",
                            "X-Total-Bytes": str(len(data)),
                            "X-Payload-Sha256": fh,
                            "X-Input-Kind": "original",
                        },
                        content=data,
                    )
                    self.assertEqual(up.status_code, 200)

                trig = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={
                        "batch_id": bid,
                        "revoked_file_hashes": [h1],
                        "media_items": [{"file_hash": h1, "media_type": "image", "input_kind": "original"}],
                    },
                )
                self.assertEqual(trig.status_code, 200)
                self.assertEqual(pc.BATCHES[bid]["files"], {})
                self.assertTrue(pc.BATCHES[bid]["media_meta_explicit"])
                self.assertEqual(pc.BATCHES[bid]["total_batch_bytes"], 0)
                latest_edits = json.loads((pc.PROFILES_DIR / member["member_id"] / "latest_edits.json").read_text(encoding="utf-8"))
                self.assertEqual(latest_edits["note_edits"], [{"file_hash": "a" * 64, "note_revision": 2, "body": "replacement"}])

                # Uploading a revoked hash must fail with 409; failed/cleanup_pending trigger-upgrade returns 409
                with pc.BATCHES_LOCK:
                    pc.BATCHES[bid]["state"] = "failed"
                trig_fail = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={"batch_id": bid, "revoked_file_hashes": [], "media_items": []},
                )
                self.assertEqual(trig_fail.status_code, 409)

    def test_worker_failure_clears_files_and_staged_edits(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("FailWorker")
            bid = "batch_fail_wipe"
            fhash = "c" * 64
            batch_dir = pc.TEMP_UPLOADS_DIR / member["member_id"] / bid
            batch_dir.mkdir(parents=True, exist_ok=True)
            fpath = batch_dir / f"{fhash}.bin"
            fpath.write_bytes(b"payload")
            staged_dir = pc.PROFILES_DIR / member["member_id"] / f"staged_edits_{bid}"
            staged_dir.mkdir(parents=True, exist_ok=True)
            (staged_dir / "page_00000.json").write_text("{}", encoding="utf-8")

            with pc.BATCHES_LOCK:
                pc.BATCHES.clear()
                pc.BATCHES[bid] = {
                    "batch_id": bid,
                    "member_id": member["member_id"],
                    "state": "queued",
                    "files": {fhash: {"path": str(fpath), "input_kind": "original"}},
                    "media_meta": {fhash: {"file_hash": fhash, "media_type": "image"}},
                    "media_meta_explicit": True,
                    "total_batch_bytes": 7,
                    "revoked_hashes": [],
                    "created_at": time.time(),
                    "updated_at": time.time(),
                }
            pc.JOB_QUEUE = queue.Queue()
            pc.JOB_QUEUE.put(bid)

            class BoomPipeline:
                def process_file(self, *args, **kwargs):
                    raise RuntimeError("boom-stop-loop")

            with patch.object(pc, "PIPELINE", BoomPipeline()):
                # Drain one item then exit loop cleanly via BaseException (not caught by except Exception)
                with patch.object(pc.JOB_QUEUE, "get", side_effect=[bid, SystemExit()]):
                    with self.assertRaises(SystemExit):
                        pc.family_worker_loop()

            b = pc.BATCHES[bid]
            self.assertEqual(b["state"], "failed")
            self.assertEqual(b["files"], {})
            self.assertEqual(b["total_batch_bytes"], 0)
            self.assertIsNone(b["result_delta"])
            self.assertFalse(batch_dir.exists())
            self.assertFalse(staged_dir.exists())

    async def test_upload_drafts_releases_batches_lock_during_io_and_hash(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("LockRelease")
            pin = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55557))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                token = (await client.post("/pair/exchange-pin", json={"pin": pin})).json()["token"]
                headers = {"Authorization": f"Bearer {token}"}
                bid = "batch_lock_test"
                await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})

                lock_held_during_hash = []
                real_sha = pc._sha256_file

                def spy_sha(path):
                    acquired = pc.BATCHES_LOCK.acquire(blocking=False)
                    lock_held_during_hash.append(not acquired)
                    if acquired:
                        pc.BATCHES_LOCK.release()
                    return real_sha(path)

                data = b"chunk-lock-check"
                fhash = hashlib.sha256(data).hexdigest()
                with patch.object(pc, "_sha256_file", side_effect=spy_sha):
                    up = await client.post(
                        "/sync/upload-drafts",
                        headers={
                            **headers,
                            "X-Batch-Id": bid,
                            "X-File-Hash": fhash,
                            "X-Byte-Offset": "0",
                            "X-Total-Bytes": str(len(data)),
                            "X-Payload-Sha256": fhash,
                            "X-Input-Kind": "original",
                        },
                        content=data,
                    )
                self.assertEqual(up.status_code, 200)
                self.assertEqual(lock_held_during_hash, [False])
                self.assertEqual(pc.BATCHES[bid].get("active_uploads"), 0)

    async def test_trigger_upgrade_empty_media_items_and_empty_revoked_prunes_orphans_and_skips_worker(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("EmptyExplicitMedia")
            pin = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55558))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                token = (await client.post("/pair/exchange-pin", json={"pin": pin})).json()["token"]
                headers = {"Authorization": f"Bearer {token}"}
                bid = "batch_empty_explicit_01"
                await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})

                orphan_bytes = b"orphan-file-deselected-mid-sync"
                orphan_hash = hashlib.sha256(orphan_bytes).hexdigest()
                up = await client.post(
                    "/sync/upload-drafts",
                    headers={
                        **headers,
                        "X-Batch-Id": bid,
                        "X-File-Hash": orphan_hash,
                        "X-Byte-Offset": "0",
                        "X-Total-Bytes": str(len(orphan_bytes)),
                        "X-Payload-Sha256": orphan_hash,
                        "X-Input-Kind": "original",
                    },
                    content=orphan_bytes,
                )
                self.assertEqual(up.status_code, 200)
                self.assertTrue(up.json()["complete"])
                uploaded_path = Path(pc.BATCHES[bid]["files"][orphan_hash]["path"])
                self.assertTrue(uploaded_path.exists())

                trig = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={
                        "batch_id": bid,
                        "revoked_file_hashes": [],
                        "media_items": [],
                    },
                )
                self.assertEqual(trig.status_code, 200)
                self.assertEqual(trig.json()["state"], "queued")
                self.assertEqual(pc.BATCHES[bid]["files"], {})
                self.assertEqual(pc.BATCHES[bid]["total_batch_bytes"], 0)
                self.assertTrue(pc.BATCHES[bid]["media_meta_explicit"])
                self.assertFalse(uploaded_path.exists())

            processed_calls = []

            class SpyPipeline:
                def available_models(self):
                    return []

                def process_file(self, *args, **kwargs):
                    processed_calls.append((args, kwargs))
                    return {"file_hash": "unexpected", "ai_upgraded": False}

            orig_get = pc.JOB_QUEUE.get
            queued_items = []

            def pop_once_then_exit():
                if not queued_items:
                    item = orig_get(timeout=1)
                    queued_items.append(item)
                    return item
                raise SystemExit()

            with patch.object(pc, "PIPELINE", SpyPipeline()):
                with patch.object(pc.JOB_QUEUE, "get", side_effect=pop_once_then_exit):
                    with self.assertRaises(SystemExit):
                        pc.family_worker_loop()

            self.assertEqual(queued_items, [bid])
            self.assertEqual(processed_calls, [])
            self.assertEqual(pc.BATCHES[bid]["state"], "ready")
            self.assertEqual(pc.BATCHES[bid]["result_delta"]["items"], [])

    async def test_trigger_upgrade_null_or_omitted_media_items_remains_implicit(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("ImplicitMedia")
            pin = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55559))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                token = (await client.post("/pair/exchange-pin", json={"pin": pin})).json()["token"]
                headers = {"Authorization": f"Bearer {token}"}

                for idx, extra_body in enumerate([{}, {"media_items": None}]):
                    bid = f"batch_implicit_{idx}"
                    await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})
                    payload = f"implicit-payload-{idx}".encode()
                    fhash = hashlib.sha256(payload).hexdigest()
                    up = await client.post(
                        "/sync/upload-drafts",
                        headers={
                            **headers,
                            "X-Batch-Id": bid,
                            "X-File-Hash": fhash,
                            "X-Byte-Offset": "0",
                            "X-Total-Bytes": str(len(payload)),
                            "X-Payload-Sha256": fhash,
                            "X-Input-Kind": "original",
                        },
                        content=payload,
                    )
                    self.assertEqual(up.status_code, 200)

                    trig = await client.post(
                        "/sync/trigger-upgrade",
                        headers=headers,
                        json={"batch_id": bid, "revoked_file_hashes": [], **extra_body},
                    )
                    self.assertEqual(trig.status_code, 200)
                    self.assertIn(fhash, pc.BATCHES[bid]["files"])
                    self.assertFalse(pc.BATCHES[bid]["media_meta_explicit"])

    async def test_trigger_upgrade_and_upload_edits_reject_falsy_non_lists_and_bad_item_hashes(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            pc = _load_isolated_app(tmp_path)
            member = pc.MEMBER_STORE.create_member("ValidationStrict")
            pin = pc.MEMBER_STORE.mint_or_get_active_pin(member["member_id"], force_new=True)["pin"]

            transport = httpx.ASGITransport(app=pc.sync_app, client=("127.0.0.1", 55560))
            async with httpx.AsyncClient(transport=transport, base_url="https://pc.invalid") as client:
                token = (await client.post("/pair/exchange-pin", json={"pin": pin})).json()["token"]
                headers = {"Authorization": f"Bearer {token}"}
                bid = "batch_strict_types_01"
                await client.post("/sync/handshake", headers=headers, json={"batch_id": bid, "device_id": "phone1"})

                payload = b"keep-me-on-400"
                fhash = hashlib.sha256(payload).hexdigest()
                up = await client.post(
                    "/sync/upload-drafts",
                    headers={
                        **headers,
                        "X-Batch-Id": bid,
                        "X-File-Hash": fhash,
                        "X-Byte-Offset": "0",
                        "X-Total-Bytes": str(len(payload)),
                        "X-Payload-Sha256": fhash,
                        "X-Input-Kind": "original",
                    },
                    content=payload,
                )
                self.assertEqual(up.status_code, 200)
                uploaded_path = Path(pc.BATCHES[bid]["files"][fhash]["path"])

                for bad_val in ({}, False, "", 0):
                    bad_edit = await client.post(
                        "/sync/upload-edits",
                        headers=headers,
                        json={"batch_id": bid, "page_index": 0, "page_total": 1, "note_edits": bad_val},
                    )
                    self.assertEqual(bad_edit.status_code, 400)

                    bad_trig = await client.post(
                        "/sync/trigger-upgrade",
                        headers=headers,
                        json={"batch_id": bid, "media_items": bad_val},
                    )
                    self.assertEqual(bad_trig.status_code, 400)
                    self.assertIn(fhash, pc.BATCHES[bid]["files"])
                    self.assertTrue(uploaded_path.exists())

                for bad_hash in (12345, "", {}):
                    bad_hash_resp = await client.post(
                        "/sync/trigger-upgrade",
                        headers=headers,
                        json={"batch_id": bid, "media_items": [{"file_hash": bad_hash}]},
                    )
                    self.assertEqual(bad_hash_resp.status_code, 400)
                    self.assertIn(fhash, pc.BATCHES[bid]["files"])

                # Upload partial (incomplete) second file, trigger with media_items=[partial] ->
                # orphan complete file is pruned & persisted to ledger even though 409 is returned.
                part_total = 32
                part_hash = hashlib.sha256(b"x" * part_total).hexdigest()
                up_part = await client.post(
                    "/sync/upload-drafts",
                    headers={
                        **headers,
                        "X-Batch-Id": bid,
                        "X-File-Hash": part_hash,
                        "X-Byte-Offset": "0",
                        "X-Total-Bytes": str(part_total),
                        "X-Payload-Sha256": part_hash,
                        "X-Input-Kind": "original",
                    },
                    content=b"x" * 10,
                )
                self.assertEqual(up_part.status_code, 200)
                self.assertFalse(up_part.json()["complete"])

                trig_inc = await client.post(
                    "/sync/trigger-upgrade",
                    headers=headers,
                    json={"batch_id": bid, "media_items": [{"file_hash": part_hash}]},
                )
                self.assertEqual(trig_inc.status_code, 409)
                self.assertNotIn(fhash, pc.BATCHES[bid]["files"])
                self.assertFalse(uploaded_path.exists())

                pc._load_batches_ledger()
                self.assertNotIn(fhash, pc.BATCHES[bid]["files"])
                self.assertIn(part_hash, pc.BATCHES[bid]["files"])


if __name__ == "__main__":
    unittest.main()
