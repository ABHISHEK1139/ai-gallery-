"""Validate measurement parsing without invoking an inference model."""
import io
import json
from unittest.mock import patch

from scripts.benchmark_thinking import measure, summarize


def test_streaming_metrics_separate_reasoning_from_answer(tmp_path):
    frame = tmp_path / "frame.jpg"
    frame.write_bytes(b"image fixture")
    chunks = [{"message": {"thinking": "private fixture text"}},
        {"message": {"content": '{"description":"A cat.","uncertain":true}'}},
        {"done": True, "done_reason": "stop", "eval_count": 22, "eval_duration": 200000000}]
    stream = io.BytesIO(b"\n".join(json.dumps(item).encode() for item in chunks))
    with patch("urllib.request.urlopen", return_value=stream) as opening:
        result = measure({"caption_endpoint": "http://127.0.0.1:11434"}, "qwen3.5:0.8b", True,
            [{"path": str(frame), "timestamp_sec": None}], 1024)
    body = json.loads(opening.call_args.args[0].data)
    assert body["think"] is True and body["stream"] is True and body["options"]["num_predict"] == 1024
    assert result["status"] == "passed" and result["thinking_char_count"] == len("private fixture text")
    assert result["first_answer_token_sec"] >= result["first_visible_token_sec"]
    assert result["metrics"]["eval_count"] == 22
    assert "private fixture text" not in json.dumps(result)


def test_token_limit_counts_as_incomplete_and_partial_summary_is_valid(tmp_path):
    frame = tmp_path / "frame.jpg"
    frame.write_bytes(b"image fixture")
    chunks = [{"message": {"thinking": "unfinished"}}, {"done": True, "done_reason": "length", "eval_count": 1024}]
    with patch("urllib.request.urlopen", return_value=io.BytesIO(b"\n".join(json.dumps(item).encode() for item in chunks))):
        result = measure({"caption_endpoint": "http://127.0.0.1:11434"}, "qwen3.5:0.8b", True,
            [{"path": str(frame), "timestamp_sec": 0}], 1024)
    assert result["status"] == "incomplete" and result["first_answer_token_sec"] is None
    result.update(id="fixture", repeat=1)
    summary = summarize(tmp_path, {"qwen3.5:0.8b": {}, "qwen3.5:2b": {}}, [result], [], 1024)
    assert len(summary["groups"]) == 1
    assert summary["groups"][0]["completed"] == 0
