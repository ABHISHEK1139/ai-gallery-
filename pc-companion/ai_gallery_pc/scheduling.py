"""Bounded media-specific scheduling; no timer waits for a group to fill."""


def media_policy(config=None):
    config = config or {}
    legacy = config.get("stage_group_items")
    return {
        "image_group_items": max(1, min(128, int(config.get("image_group_items", legacy or 64)))),
        "video_group_items": max(1, min(8, int(config.get("video_group_items", legacy or 8)))),
        "order": ["image", "video"],
        "start_when_available": True,
        "gpu_workers": 1,
        "scope": "within_batch",
    }


def media_groups(items, config=None):
    """Stable partitions retain original result positions and independent file identities."""
    policy = media_policy(config)
    for kind in policy["order"]:
        entries = [(index, item) for index, item in enumerate(items) if item.get("media_type", "image") == kind]
        size = policy[kind + "_group_items"]
        for offset in range(0, len(entries), size):
            yield entries[offset:offset + size]
    if any(item.get("media_type", "image") not in ("image", "video") for item in items):
        raise ValueError("Unsupported media type")
