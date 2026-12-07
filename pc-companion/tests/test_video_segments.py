"""Real CPU codec checks with a small synthetic fixture, not an accuracy corpus."""
import subprocess
from types import SimpleNamespace
from unittest.mock import patch

import pytest

from ai_gallery_pc.stage_worker import ffmpeg_executable, prepare, speech
from ai_gallery_pc.video_segments import validate_segment
from scripts.split_video import split_video, verify_frames


@pytest.fixture(scope="module")
def split_fixture(tmp_path_factory):
    root = tmp_path_factory.mktemp("lossless-segments")
    source = root / "fixture.mp4"
    subprocess.run([ffmpeg_executable(), "-v", "error", "-nostdin", "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=10",
        "-f", "lavfi", "-i", "sine=frequency=600:sample_rate=16000", "-t", "6", "-c:v", "libx264",
        "-preset", "veryfast", "-g", "10", "-bf", "0", "-sc_threshold", "0", "-flags", "+cgop",
        "-c:a", "aac", str(source)], check=True, capture_output=True, timeout=30)
    maximum = source.stat().st_size // 2
    result = split_video(source, root / "parts", maximum)
    return root, source, maximum, result


def test_stream_copy_preserves_packets_pixels_and_bounded_part_sizes(split_fixture):
    root, source, maximum, result = split_fixture
    assert len(result["items"]) >= 2
    assert result["decoded_frames_identical"] and result["encoded_primary_av_packets_identical"]
    assert sum(item["total_bytes"] for item in result["items"]) > maximum
    assert all(item["total_bytes"] <= maximum for item in result["items"])
    assert split_video(source, root / "parts", maximum) == result
    for index, item in enumerate(result["items"]):
        part = validate_segment(item)
        assert part["index"] == index and part["count"] == len(result["items"])
        if index:
            assert part["source_start_sec"] > result["items"][index - 1]["video_segment"]["source_start_sec"]
            assert part["source_audio_start_sec"] > result["items"][index - 1]["video_segment"]["source_audio_start_sec"]


def test_visual_and_speech_results_use_original_source_time(split_fixture, tmp_path):
    _, _, _, result = split_fixture
    item = result["items"][1]
    prepared = prepare({"file_path": item["path"], "media_type": "video", "metadata": item, "scratch": str(tmp_path)})
    assert prepared["timeline"] == "original_source"
    assert prepared["frames"][0]["timestamp_sec"] == item["video_segment"]["source_start_sec"]
    assert all(frame["timestamp_sec"] >= item["video_segment"]["source_start_sec"] for frame in prepared["frames"])
    segment = SimpleNamespace(start=0.1, end=0.5, text="Fixture speech")
    fake_model = SimpleNamespace(transcribe=lambda *args, **kwargs: ([segment], SimpleNamespace(language="en")))
    with patch("ai_gallery_pc.stage_worker.loaded", return_value=fake_model):
        payload = speech({"file_path": item["path"], "media_type": "video", "models_dir": str(tmp_path),
            "metadata": item, "config": {"speech_device": "cpu"}})
    assert payload["utterances"][0]["start_sec"] == round(0.1 + item["video_segment"]["source_audio_start_sec"], 6)


def test_frame_verifier_rejects_missing_boundary_context(split_fixture):
    _, source, _, result = split_fixture
    # Dropping a whole part must never be accepted as a faithful lossless split.
    with pytest.raises(ValueError, match="decoded frames"):
        verify_frames(source, [item["path"] for item in result["items"][1:]])
