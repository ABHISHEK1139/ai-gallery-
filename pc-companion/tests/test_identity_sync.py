"""Phone-authoritative names, startup pages, and reversible merge/split decisions."""
import pytest
from fastapi.testclient import TestClient

from tests.test_pc_backend import pc, store, face, discover


def person(key, revision=1, name=None, **extra):
    return {"person_uuid": key, "display_name": name or key, "edit_revision": revision, **extra}


def link(obs, key, revision=1):
    return {"decision_id": "assignment-" + obs["observation_id"], "observation_id": obs["observation_id"],
        "person_uuid": key, "edit_revision": revision, "confirmed": True, "action": "reassign"}


def test_two_pc_ids_can_share_phone_person_and_merge_can_be_undone_without_media(store):
    a = discover(store)[0]
    b = discover(store, "b" * 64, observations=[face((0, 1, 0))])[0]
    assert a["pc_person_id"] != b["pc_person_id"]
    store.apply_edits("phone", [person("alice"), person("alias")], [link(a, "alice"), link(b, "alias")])
    store.apply_edits("phone", [person("alias", 2, merged_into_uuid="alice")])
    assert {r["person_uuid"] for r in store.people_updates("phone")} == {"alice"}
    store.apply_edits("phone", [person("alias", 3, name="Bob", merged_into_uuid=None)])
    reopened = type(store)(store.path)
    entries = reopened.identity_state("phone", "observations")["items"]
    assert {r["observation_id"]: r["person_uuid"] for r in entries} == {
        a["observation_id"]: "alice", b["observation_id"]: "alias"}
    assert {r["pc_person_id"] for r in entries} == {a["pc_person_id"], b["pc_person_id"]}


def test_false_positive_pc_group_keeps_individual_phone_corrections_and_unresolved_faces(store):
    a = discover(store)[0]
    b = discover(store, "b" * 64)[0]
    unknown = discover(store, "c" * 64)[0]
    assert a["pc_person_id"] == b["pc_person_id"] == unknown["pc_person_id"]
    store.apply_edits("phone", [person("alice"), person("bob")], [link(a, "alice"), link(b, "bob")])
    group = store.people_updates("phone")[0]
    assert group["person_uuid"] is None and group["status"] == "needs_review"
    entries = {r["observation_id"]: r for r in store.identity_state("phone", "observations")["items"]}
    assert entries[a["observation_id"]]["person_uuid"] == "alice"
    assert entries[b["observation_id"]]["person_uuid"] == "bob"
    assert entries[b["observation_id"]]["identity_basis"] == "phone_confirmed"
    assert entries[unknown["observation_id"]]["person_uuid"] is None
    store.apply_edits("phone", decisions=[link(b, "alice", 2)])
    assert store.people_updates("phone")[0]["person_uuid"] == "alice"
    store.apply_edits("phone", decisions=[link(b, "bob", 3)])
    assert store.people_updates("phone")[0]["person_uuid"] is None


def test_preuploaded_phone_face_location_bootstraps_name_after_detection(store):
    mapping = {"decision_id": "phone-face-1", "edit_revision": 1, "file_hash": "a" * 64,
        "bbox_norm": [0.1, 0.1, 0.4, 0.5], "timestamp_sec": None,
        "orientation": 0, "person_uuid": "alice", "confirmed": True, "action": "link"}
    store.apply_edits("phone", [person("alice", name="Alice")], [mapping])
    obs = discover(store)[0]
    assert obs["person_uuid"] == "alice" and obs["identity_basis"] == "phone_confirmed"
    store.apply_edits("phone", [person("alice", 2, name="Alicia")])
    assert store.identity_state("phone", "observations")["items"][0]["display_name"] == "Alicia"


def test_merge_cycle_rolls_back_whole_identity_transaction(store):
    store.apply_edits("phone", [person("alice"), person("bob")])
    version = store.identity_version("phone")
    with pytest.raises(ValueError, match="cycle"):
        store.apply_edits("phone", [person("alice", 2, merged_into_uuid="bob"), person("bob", 2, merged_into_uuid="alice")])
    assert store.identity_version("phone") == version
    assert all(item["edit_revision"] == 1 for item in store.identity_state("phone")["items"])


def test_edit_receipts_distinguish_idempotent_stale_and_conflicting_revisions(store):
    assert store.apply_edits("phone", [person("alice", 2)])["people"][0]["status"] == "applied"
    version = store.identity_version("phone")
    assert store.apply_edits("phone", [person("alice", 2)])["people"][0]["status"] == "unchanged"
    assert store.apply_edits("phone", [person("alice", 1)])["people"][0]["status"] == "stale_ignored"
    assert store.identity_version("phone") == version
    with pytest.raises(ValueError, match="Conflicting"):
        store.apply_edits("phone", [person("alice", 2, name="Changed")])


def test_startup_inventory_is_scoped_paged_versioned_and_uses_fifteen_reference_target(pc):
    member = pc.MEMBER_STORE.create_member("Phone")
    other = pc.MEMBER_STORE.create_member("Other")
    headers = {"Authorization": "Bearer " + member["token"]}
    with TestClient(pc.sync_app) as client:
        assert client.get("/sync/identity-state").status_code == 401
        handshake = client.post("/sync/handshake", headers=headers, json={"batch_id": "identity-start"}).json()
        assert handshake["identity_sync"]["reference_photos_per_person"] == 15
        sent = client.post("/sync/identity-decisions", headers=headers,
            json={"people_edits": [person("alice"), person("bob")], "decisions": []})
        assert sent.status_code == 200 and sent.json()["applied"]["people"][0]["status"] == "applied"
        pc.PC_STORE.apply_edits(other["member_id"], [person("private")])
        page = client.get("/sync/identity-state?entity=people&limit=1", headers=headers).json()
        assert len(page["items"]) == 1 and page["next_after_id"] == "alice"
        version = page["identity_version"]
        following = client.get(f"/sync/identity-state?entity=people&after_id=alice&limit=1&expected_version={version}", headers=headers).json()
        assert [p["person_uuid"] for p in following["items"]] == ["bob"] and following["next_after_id"] is None
        generation = pc.PC_STORE.authorize(member["member_id"], "a" * 64, {})
        obs = pc.PC_STORE.ingest_faces(member["member_id"], "a" * 64, "model", [face()], generation)[0]
        assert client.get(f"/sync/identity-state?expected_version={version}", headers=headers).status_code == 409
        faces = client.get("/sync/identity-state?entity=observations", headers=headers).json()
        assert faces["items"][0]["observation_id"] == obs["observation_id"]
        assert "signature" not in str(faces) and "vector" not in str(faces)
        assert client.get("/sync/identity-state?entity=bad", headers=headers).status_code == 400
        assert client.get("/sync/identity-state?limit=501", headers=headers).status_code == 400


def test_invalid_identity_flags_and_locations_do_not_enter_store(store):
    with pytest.raises(ValueError, match="boolean"):
        store.apply_edits("phone", [person("alice", is_ignored="false")])
    with pytest.raises(ValueError, match="bbox"):
        store.apply_edits("phone", decisions=[{"decision_id": "bad", "edit_revision": 1, "file_hash": "a" * 64,
            "bbox_norm": [0, 0, 0, 1], "person_uuid": "alice", "confirmed": True}])


def test_rejected_alias_tombstones_and_deleted_alias_keep_faces_unresolved(store):
    obs = discover(store)[0]
    store.apply_edits("phone", [person("alice"), person("alias", merged_into_uuid="alice")], [link(obs, "alice")])
    reject = {**link(obs, "alias"), "decision_id": "wrong-person", "action": "reject"}
    store.apply_edits("phone", decisions=[reject])
    assert store.identity_state("phone", "observations")["items"][0]["person_uuid"] is None
    store.apply_edits("phone", decisions=[{**reject, "edit_revision": 2, "deleted": True}])
    assert store.identity_state("phone", "observations")["items"][0]["person_uuid"] == "alice"
    store.apply_edits("phone", decisions=[link(obs, "alias", 2)])
    store.apply_edits("phone", [person("alias", 2, merged_into_uuid="alice", deleted=True)])
    assert store.identity_state("phone", "observations")["items"][0]["person_uuid"] is None
