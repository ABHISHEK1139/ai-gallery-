"""Real sequential model verification with retained requests, outputs, logs and GPU samples."""
import argparse
import json
import os
import subprocess
import sys
import threading
import time
import traceback
import wave
from pathlib import Path

from ai_gallery_pc.engine import StageRunner

ROOT = Path(__file__).parent.parent.resolve()
ARTIFACTS = ROOT / "test_artifacts"


def fixtures():
    from PIL import Image, ImageDraw, ImageFont
    for name, text, font_path in (("english", "GALLERY TEST 2026", "C:/Windows/Fonts/arial.ttf"),
            ("hindi", "भारत में आपका स्वागत है", "C:/Windows/Fonts/Nirmala.ttc")):
        image = Image.new("RGB", (760, 160), "white")
        ImageDraw.Draw(image).text((25, 45), text, font=ImageFont.truetype(font_path, 40), fill="black")
        image.save(ARTIFACTS / (name + ".jpg"))
    audio = ARTIFACTS / "jfk.wav"
    if not audio.exists():
        from scripts.download_models import fetch_file
        fetch_file("https://raw.githubusercontent.com/ggml-org/whisper.cpp/master/samples/jfk.wav", audio)
    with wave.open(str(ARTIFACTS / "silence.wav"), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(16000)
        output.writeframes(b"\0\0" * 16000 * 3)


class GpuSamples:
    def __init__(self):
        self.stop = threading.Event()
        self.samples = []

    def __enter__(self):
        def sample():
            while not self.stop.is_set():
                try:
                    value = subprocess.check_output(["nvidia-smi", "--query-gpu=memory.used,utilization.gpu", "--format=csv,noheader,nounits"], text=True, timeout=5)
                    memory, utilization = map(int, value.strip().splitlines()[0].split(","))
                    self.samples.append({"time": time.time(), "gpu_memory_mib": memory, "gpu_utilization_percent": utilization})
                except Exception:
                    pass
                self.stop.wait(1)
        self.thread = threading.Thread(target=sample, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *args):
        self.stop.set()
        self.thread.join(timeout=6)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("stages", nargs="+", choices=["faces", "captions", "embedding", "ocr", "speech"])
    parser.add_argument("--speech-device", choices=["cpu", "cuda"], default="cuda")
    args = parser.parse_args()
    ARTIFACTS.mkdir(exist_ok=True)
    fixtures()
    settings = ARTIFACTS / "backend-data/pipeline_settings.json"
    config = json.loads(settings.read_text(encoding="utf-8")) if settings.exists() else {}
    config.update({"stage_timeout_sec": 1800, "speech_device": args.speech_device,
        "stage_python": {**config.get("stage_python", {}), "ocr": str(ROOT / ".ocr-venv/Scripts/python.exe")}})
    cuda_dir = ARTIFACTS / "runtime/cuda"
    config["cuda_dll_directories"] = [str(p.parent) for p in cuda_dir.rglob("cublas64_12.dll")]
    config["cuda_dll_directories"] = sorted({str(p.parent) for p in (ROOT / ".venv/Lib/site-packages/nvidia").rglob("*.dll")}) + config["cuda_dll_directories"]
    runner = StageRunner(sys.executable, ARTIFACTS / "models", config)
    reports = {}
    for stage in args.stages:
        scratch = ARTIFACTS / ("verify-" + stage)
        scratch.mkdir(exist_ok=True)
        server, server_log = None, None
        started = time.perf_counter()
        report = {"stage": stage, "status": "failed", "accuracy_benchmark": False}
        with GpuSamples() as gpu:
            try:
                image = str(ARTIFACTS / "astronaut.png")
                frames = [{"path": image, "timestamp_sec": None, "shot_id": 0}]
                request = {"file_path": image, "media_type": "image", "prepared": {"frames": frames},
                    "prior": {"captions": {"captions": [{"text": "An astronaut in a spacesuit", "start_sec": None, "end_sec": None}]}}}
                if stage == "ocr":
                    request["prepared"]["frames"] = [{"path": str(ARTIFACTS / (name + ".jpg")), "timestamp_sec": index, "shot_id": 0} for index, name in enumerate(("english", "hindi"))]
                if stage == "speech":
                    request.update(file_path=str(ARTIFACTS / "jfk.wav"), media_type="video")
                result = runner.run(stage, request, scratch)
                if stage == "faces":
                    assert result["observations"] and len(result["observations"][0]["signature"]) == 512
                elif stage == "embedding":
                    assert result["dimensions"] == config.get("embedding_dimensions", 768) and {v["kind"] for v in result["vectors"]} == {"visual", "caption"}
                elif stage == "ocr":
                    assert any("GALLERY" in item["text"].upper() for item in result["ocr"]), "English expected word not recognized"
                    assert any("भारत" in item["text"] for item in result["ocr"]), "Hindi expected word not recognized"
                elif stage == "speech":
                    transcript = " ".join(item["transcript"] for item in result["utterances"])
                    assert "country" in transcript.lower() and "ask" in transcript.lower(), transcript
                    silence_scratch = scratch / "silence"
                    silence_scratch.mkdir(exist_ok=True)
                    silent = runner.run(stage, {**request, "file_path": str(ARTIFACTS / "silence.wav")}, silence_scratch)
                    assert silent["utterances"] == [], "VAD emitted text for silent audio"
                    report["silence_vad"] = silent
                elif stage == "captions":
                    assert any("suit" in item["text"].lower() or "astronaut" in item["text"].lower() for item in result["captions"]), result
                    windows = [{"path": image, "timestamp_sec": index * 0.5, "shot_id": 0} for index in range(6)]
                    multiple = scratch / "six-frames"
                    multiple.mkdir(exist_ok=True)
                    report["six_frame_result"] = runner.run(stage, {**request, "prepared": {"frames": windows}}, multiple)
                report.update(status="passed", result=result, revision=config.get("caption_revision") if stage == "captions" else None)
            except Exception as exc:
                report.update(error=f"{type(exc).__name__}: {exc}", traceback=traceback.format_exc())
            finally:
                if server is not None:
                    server.terminate()
                    try:
                        server.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        server.kill()
                        server.wait(timeout=5)
                if server_log is not None:
                    server_log.close()
        report.update(elapsed_sec=round(time.perf_counter() - started, 3), gpu_samples=gpu.samples,
            peak_total_gpu_memory_mib=max((s["gpu_memory_mib"] for s in gpu.samples), default=None),
            gpu_memory_note="Total GPU usage includes other applications; sampled once per second.")
        (ARTIFACTS / ("verified-" + stage + ".json")).write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        reports[stage] = {k: report[k] for k in ("status", "elapsed_sec", "peak_total_gpu_memory_mib")}
        if "error" in report:
            reports[stage]["error"] = report["error"]
        print(json.dumps({stage: reports[stage]}, ensure_ascii=True), flush=True)
    return any(r["status"] != "passed" for r in reports.values())


if __name__ == "__main__":
    raise SystemExit(main())
