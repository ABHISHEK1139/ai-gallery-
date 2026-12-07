"""Media scheduling and byte-boundary behavior without loading inference models."""
from collections import deque

from ai_gallery_pc.engine import PcEngine, STAGES
from ai_gallery_pc.scheduling import media_groups
from ai_gallery_pc.store import PcStore
from examples.phone_sync_client import take_batch
from tests.test_pc_backend import SyntheticRunner


def test_mixed_input_uses_homogeneous_stage_passes_and_keeps_result_order(tmp_path):
    store = PcStore(tmp_path / "index.sqlite3")
    items = []
    for index, kind in enumerate(["video", "image", "video", "image", "image"]):
        key = f"{index:064x}"
        store.authorize("phone", key, {})
        items.append(dict(file_path=tmp_path / f"{index}.bin", file_hash=key, media_type=kind))
    runner = SyntheticRunner()
    runner.config.update(image_group_items=64, video_group_items=2)
    completions = []
    results = PcEngine(store, runner).process_many("phone", items, completions.append)
    assert [r["file_hash"] for r in results] == [item["file_hash"] for item in items]
    assert [r["file_hash"] for r in completions] == [items[i]["file_hash"] for i in [1, 3, 4, 0, 2]]
    assert runner.calls == [stage for count in (3, 2) for stage in STAGES for _ in range(count)]
    assert all(result["ai_upgraded"] for result in results)
    assert not list(tmp_path.glob("analysis_*"))


def test_larger_photo_group_amortizes_model_loads_and_video_groups_stay_bounded():
    items = [{"media_type": "image"} for _ in range(64)] + [{"media_type": "video"} for _ in range(19)]
    groups = list(media_groups(items))
    assert [len(group) for group in groups] == [64, 8, 8, 3]
    # 64 available photos now need one set of stage workers, rather than eight.
    assert len(list(media_groups(items[:64], {"stage_group_items": 8}))) == 8
    assert len(list(media_groups(items[:1]))) == 1


def test_phone_seals_batch_before_last_image_would_cross_two_gib():
    gib = 1024 ** 3
    waiting = deque([{"media_type": "image", "total_bytes": 1950 * 1024 ** 2},
        {"media_type": "image", "total_bytes": 100 * 1024 ** 2}])
    assert len(take_batch(waiting, {"image_group_items": 64}, 2 * gib)) == 1
    assert len(waiting) == 1
    assert len(take_batch(waiting, {"image_group_items": 64}, 2 * gib)) == 1


def test_phone_does_not_mix_video_with_photos_or_wait_for_full_group():
    waiting = deque([{"media_type": kind, "total_bytes": 10} for kind in ["image", "image", "video"]])
    policy = {"image_group_items": 64, "video_group_items": 2}
    assert len(take_batch(waiting, policy, 100)) == 2
    assert take_batch(waiting, policy, 100)[0]["media_type"] == "video"
