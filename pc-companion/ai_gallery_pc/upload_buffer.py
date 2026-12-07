"""Bounded disk staging shared by every paired phone; callers hold the batch lock."""
GIB = 1024 ** 3


def file_reservation(meta):
    if meta.get("cache_only"):
        return 0
    return max(int(meta.get("total_bytes", 0)), int(meta.get("bytes_received", 0)))


def batch_reservation(batch):
    files = [*(batch.get("files") or {}).values(), *(batch.get("cleanup_files") or {}).values()]
    return max(sum(file_reservation(meta) for meta in files), int(batch.get("total_batch_bytes", 0)))


def snapshot(batches, capacity):
    reserved = sum(batch_reservation(batch) for batch in batches.values())
    received = sum(int(batch.get("total_batch_bytes", 0)) for batch in batches.values())
    return {"storage": "disk", "scope": "all_phones", "capacity_bytes": capacity,
        "received_bytes": received, "reserved_bytes": reserved, "available_bytes": max(0, capacity - reserved),
        "prefetch_low_bytes": min(GIB, capacity), "prefetch_high_bytes": capacity,
        "recommended_batch_bytes": min(256 * 1024 ** 2, capacity // 8),
        "retry_after_seconds": 2, "release_policy": "verified_ack_and_cleanup"}
