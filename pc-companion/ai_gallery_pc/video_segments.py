"""Explicit source identity/timeline for independently uploaded lossless video parts."""
import math
import re


def validate_segment(metadata):
    part = metadata.get("video_segment")
    if metadata.get("media_type") != "video" or not isinstance(part, dict):
        raise ValueError("original_segment requires video media and video_segment metadata")
    if not re.fullmatch(r"[0-9a-f]{64}", str(part.get("source_file_hash", ""))):
        raise ValueError("video_segment requires the original source_file_hash")
    index, count = part.get("index"), part.get("count")
    if type(index) is not int or type(count) is not int or not 0 <= index < count <= 100000:
        raise ValueError("Invalid segment index/count")
    start, end = part.get("source_start_sec"), part.get("source_end_sec")
    if any(type(value) not in (int, float) or not math.isfinite(value) for value in (start, end)) or not 0 <= start < end:
        raise ValueError("Invalid segment source timeline")
    audio_start = part.get("source_audio_start_sec", start)
    if type(audio_start) not in (int, float) or not math.isfinite(audio_start) or audio_start > end:
        raise ValueError("Invalid segment audio timeline")
    return part


def source_mapping(metadata):
    if metadata.get("input_kind") == "original_segment":
        return validate_segment(metadata)
    return None


def map_prepared(payload, metadata):
    part = source_mapping(metadata)
    if not part:
        return payload
    offset = part["source_start_sec"]
    for frame in payload["frames"]:
        frame["timestamp_sec"] = round(frame["timestamp_sec"] + offset, 6)
    payload["scene_cuts_sec"] = [round(value + offset, 6) for value in payload.get("scene_cuts_sec", [])]
    payload["segment_duration_sec"] = payload["duration_sec"]
    payload["duration_sec"] += offset
    payload["timeline"] = "original_source"
    return payload
