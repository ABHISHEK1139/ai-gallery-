"""Tests for Protocol v3 enhancements: library-scoped revoke, live stage progress,
cached delta serialization, and vectorized face matching parity."""
import hashlib
import math
import pytest
from fastapi.testclient import TestClient

from tests.test_pc_backend import pc, store, face, discover


def _unit(vec):
    norm = math.sqrt(sum(v * v for v in vec))
    return [v / norm for v in vec]


def test_library_scoped_revoke_without_batch_id_and_foreign_batch_rejection(pc):
    member = pc.MEMBER_STORE.create_member("PhoneA")
    other = pc.MEMBER_STORE.create_member("PhoneB")
    h_a = {"Authorization": "Bearer " + member["token"]}
    h_b = {"Authorization": "Bearer " + other["token"]}
    file_hash = "d" * 64

    gen = pc.PC_STORE.authorize(member["member_id"], file_hash, {"album": "Private"})
    pc.PC_STORE.ingest_faces(member["member_id"], file_hash, "model", [face()], gen)
    assert len(pc.PC_STORE.identity_state(member["member_id"], "observations")["items"]) == 1

    with TestClient(pc.sync_app) as client:
        # Library-scoped revoke WITHOUT batch_id must succeed and remove derived rows
        resp = client.post(
            "/sync/revoke-items",
            headers=h_a,
            json={"file_hashes": [file_hash], "reason": "album_excluded"},
        )
        assert resp.status_code == 200
        assert resp.json()["revoked_items"] >= 1
        assert pc.PC_STORE.identity_state(member["member_id"], "observations")["items"] == []

        # Foreign active batch_id must still return 403
        pc.BATCHES["foreign_batch"] = {
            "batch_id": "foreign_batch",
            "member_id": other["member_id"],
            "state": "processing",
            "files": {},
        }
        forbidden = client.post(
            "/sync/revoke-items",
            headers=h_a,
            json={"batch_id": "foreign_batch", "file_hashes": [file_hash], "reason": "album_excluded"},
        )
        assert forbidden.status_code == 403


def test_handshake_exposes_hub_revision_and_delta_bytes_cache_matches_sha256(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as client:
        hs = client.post("/sync/handshake", headers=headers, json={"batch_id": "b_hs"}).json()
        assert hs["protocol_version"] == 3
        assert hs["embedding_dimensions"] == 768
        assert hs.get("embedding_hub_revision")

        delta_obj = {"schema": "pc-stages-v1", "batch_id": "b_cached", "items": [], "people_updates": []}
        _, expected_digest = pc._canonical_delta_bytes(delta_obj)
        pc.BATCHES["b_cached"] = {
            "batch_id": "b_cached",
            "member_id": member["member_id"],
            "state": "ready",
            "result_delta": delta_obj,
            "delta_sha256": expected_digest,
            "stage_progress": {"faces": 1.0, "captions": 1.0, "ocr": 1.0, "speech": 1.0, "embedding": 1.0},
            "current_stage": "done",
            "completed_items": 1,
            "total_items": 1,
            "files": {},
        }
        st = client.get("/sync/status?batch_id=b_cached", headers=headers).json()
        assert st["state"] == "ready"
        assert st["current_stage"] == "done"
        assert st["stage_progress"]["embedding"] == 1.0

        d1 = client.get("/sync/pull-delta?batch_id=b_cached", headers=headers)
        d2 = client.get("/sync/pull-delta?batch_id=b_cached", headers=headers)
        assert d1.status_code == 200 and d2.status_code == 200
        assert d1.content == d2.content
        assert d1.headers["X-Delta-Sha256"] == hashlib.sha256(d1.content).hexdigest()


def test_vectorized_face_matching_matches_exact_cosine_across_many_clusters(store):
    # Create 25 distinct orthogonal-ish 32-dim face signatures so vectorized path activates
    member_id = "phone_vec"
    cluster_ids = []
    for i in range(25):
        sig = [0.0] * 32
        sig[i] = 1.0
        fh = f"{i:064x}"
        obs = discover(store, fh, member_id=member_id, observations=[face(sig)])[0]
        cluster_ids.append((obs["pc_person_id"], sig))

    # Re-query with a slightly perturbed version of cluster #17 -> must match cluster #17
    query_sig = list(cluster_ids[17][1])
    query_sig[31] = 0.05
    query_sig = _unit(query_sig)
    matched = discover(store, "f" * 64, member_id=member_id, observations=[face(query_sig)])[0]
    assert matched["pc_person_id"] == cluster_ids[17][0]

    # Revoking the seed item must invalidate the in-memory ref cache cleanly
    store.revoke(member_id, [f"{17:064x}", "f" * 64])
    fresh = discover(store, "e" * 64, member_id=member_id, observations=[face(query_sig)])[0]
    assert fresh["pc_person_id"] != cluster_ids[17][0]
