"""Download a public 10-image/10-video corpus and exercise the real PC pipeline.

Explicit developer command, not collected as an inference test by pytest.
Source originals and full inference evidence remain under test_artifacts/corpus20.
"""
import argparse
import concurrent.futures
import hashlib
import html
import json
import shutil
import sys
import time
from pathlib import Path

from ai_gallery_pc.engine import PcEngine, StageRunner, STAGES
from ai_gallery_pc.store import PcStore

ROOT = Path(__file__).parent.parent.resolve()
CORPUS = ROOT / "test_artifacts/corpus20"
PINS = {"imageio": ("imageio/imageio-binaries", "f8f64710ea88e7e4a352c0f7d8c0deac9f5fd685"),
    "vision": ("pytorch/vision", "4174d08e42fb04453a373a1208bb086913347adf"),
    "ultralytics": ("ultralytics/ultralytics", "a8aeae8b79dd7ddb51eb6e6657ba637445b10ec2")}


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")


def assets():
    images = [("imageio", "images/" + name) for name in (
        "astronaut.png", "coffee.png", "chelsea.png", "coins.png", "hubble_deep_field.png", "page.png", "text.png", "camera.png")]
    images += [("ultralytics", "ultralytics/assets/" + name) for name in ("bus.jpg", "zidane.jpg")]
    videos = [("imageio", "images/" + name) for name in ("cockatoo.mp4", "realshort.mp4")]
    videos += [("vision", "test/assets/videos/" + name) for name in (
        "R6llTwEh07w.mp4", "RATRACE_wave_f_nm_np1_fr_goo_37.avi", "SOX5yA1l24A.mp4",
        "SchoolRulesHowTheyHelpUs_wave_f_nm_np1_ba_med_0.avi", "TrumanShow_wave_f_nm_np1_fr_med_26.avi",
        "WUzgd7C1pWA.mp4", "hmdb51_Turnk_r_Pippi_Michel_cartwheel_f_cm_np2_le_med_6.avi", "v_SoccerJuggling_g23_c01.avi")]
    for kind, items in (("image", images), ("video", videos)):
        for index, (source, name) in enumerate(items, 1):
            repo, pin = PINS[source]
            key = f"{kind}-{index:02d}"
            yield {"id": key, "media_type": kind, "source_repo": repo, "revision": pin,
                "source_url": f"https://raw.githubusercontent.com/{repo}/{pin}/{name}",
                "path": str(CORPUS / "media" / (key + "-" + Path(name).name))}


def probe(item):
    path = Path(item["path"])
    item["bytes"] = path.stat().st_size
    item["sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
    if item["media_type"] == "image":
        from PIL import Image
        with Image.open(path) as image:
            image.load()
            item.update(width=image.width, height=image.height, mode=image.mode)
    else:
        import av
        with av.open(str(path), metadata_errors="replace") as container:
            video = container.streams.video[0]
            item.update(width=video.width, height=video.height, codec=video.codec_context.name,
                audio_streams=len(container.streams.audio), duration_sec=round(float(container.duration or 0) / av.time_base, 3))
            count = 0
            for frame in container.decode(video):
                count += 1
            assert count > 0, "No decodable video frames"
            item["decoded_frames"] = count
    return item


def contact_sheets(items):
    from PIL import Image, ImageDraw, ImageFont, ImageOps
    import av
    font = ImageFont.truetype("C:/Windows/Fonts/arial.ttf", 16)
    thumb_dir = CORPUS / "previews"
    thumb_dir.mkdir(exist_ok=True)
    for kind in ("image", "video"):
        chosen = [item for item in items if item["media_type"] == kind]
        sheet = Image.new("RGB", (1250, 720), "#172033")
        drawing = ImageDraw.Draw(sheet)
        for index, item in enumerate(chosen):
            if kind == "image":
                with Image.open(item["path"]) as original:
                    image = ImageOps.exif_transpose(original).convert("RGB")
            else:
                with av.open(item["path"], metadata_errors="replace") as source:
                    for frame in source.decode(video=0):
                        image = frame.to_image()
                        if frame.time is not None and frame.time >= item["duration_sec"] / 2:
                            break
            image.thumbnail((235, 285))
            image.save(thumb_dir / (item["id"] + ".jpg"), quality=90)
            x, y = (index % 5) * 250, (index // 5) * 360
            sheet.paste(image, (x + (250 - image.width) // 2, y + 30))
            drawing.text((x + 10, y + 5), item["id"], fill="white", font=font)
            label = Path(item["path"]).name.split("-", 2)[-1]
            drawing.text((x + 8, y + 320), label[:26], fill="white", font=font)
        sheet.save(CORPUS / (kind + "-contact-sheet.jpg"), quality=92)


def download():
    from scripts.download_models import fetch_file
    CORPUS.mkdir(parents=True, exist_ok=True)
    items = list(assets())
    def task(item):
        fetch_file(item["source_url"], Path(item["path"]))
        return probe(item)
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        items = list(pool.map(task, items))
    assert len(items) == 20 and len({item["sha256"] for item in items}) == 20
    write_json(CORPUS / "manifest.json", {"items": items, "source_note": "Publicly accessible upstream test samples; upstream rights apply. No generated or trimmed media."})
    contact_sheets(items)
    print(json.dumps({"downloaded": len(items), "images": 10, "videos": 10,
        "total_bytes": sum(item["bytes"] for item in items),
        "videos_duration_sec": sum(item.get("duration_sec", 0) for item in items)}, indent=2), flush=True)


class EvidenceRunner(StageRunner):
    def __init__(self, *args, evidence_dir, **kwargs):
        super().__init__(*args, **kwargs)
        self.evidence_dir = evidence_dir

    def run(self, stage, request, scratch):
        started = time.perf_counter()
        print(json.dumps({"stage_start": stage, "item": self.evidence_dir.name}), flush=True)
        try:
            return super().run(stage, request, scratch)
        finally:
            destination = self.evidence_dir / stage
            destination.mkdir(parents=True, exist_ok=True)
            for name in ("request.json", "response.json", "worker.log", "server.log", "server-command.json"):
                if (scratch / name).exists():
                    shutil.copyfile(scratch / name, destination / name)
            print(json.dumps({"stage_end": stage, "item": self.evidence_dir.name, "elapsed_sec": round(time.perf_counter() - started, 3)}), flush=True)


def validate(item, result):
    import math
    checks, errors = [], list(result.get("errors", []))
    if result.get("all_required_stages_ok"):
        checks.append("all_six_stages_done")
    else:
        errors.append("Not all six stages completed")
    stages = result.get("stage_results", {})
    captions = stages.get("captions", {}).get("captions", [])
    if captions and all(isinstance(c.get("text"), str) and c["text"].strip() for c in captions):
        checks.append("nonempty_captions")
    else:
        errors.append("Missing or empty visual captions")
    vectors = stages.get("embedding", {}).get("vectors", [])
    dimensions = stages.get("embedding", {}).get("dimensions", 768)
    if dimensions in (256, 768) and vectors and all(len(v["vector"]) == dimensions and all(math.isfinite(x) for x in v["vector"]) and abs(sum(x*x for x in v["vector"]) - 1) < 0.003 for v in vectors):
        checks.append(f"finite_normalized_{dimensions}d_vectors")
    else:
        errors.append("Invalid or missing embedding vectors")
    boxes = [f["bbox_norm"] for f in result.get("faces", [])] + [o["bbox_norm"] for o in stages.get("ocr", {}).get("ocr", [])]
    if all(len(b) == 4 and all(0 <= value <= 1 for value in b) and b[0] <= b[2] and b[1] <= b[3] for b in boxes):
        checks.append("valid_normalized_boxes")
    else:
        errors.append("Invalid face/OCR box coordinates")
    if item["media_type"] == "video":
        frames = stages.get("prepare", {}).get("frames", [])
        times = [f["timestamp_sec"] for f in frames]
        if times and times == sorted(times) and times[0] >= 0 and times[-1] <= item["duration_sec"] + 0.2:
            checks.append("ordered_original_video_timestamps")
        else:
            errors.append("Invalid sampled frame timestamps")
        for segment in [*captions, *stages.get("speech", {}).get("utterances", [])]:
            if not (0 <= segment["start_sec"] <= segment["end_sec"] <= item["duration_sec"] + 0.2):
                errors.append("Invalid caption/speech time range")
        if item["audio_streams"] == 0 and stages.get("speech", {}).get("utterances"):
            errors.append("Transcription produced for video without an audio stream")
    return {"passed": not errors, "checks": checks, "errors": errors}


def run(ids):
    from scripts.verify_models import GpuSamples
    manifest = json.loads((CORPUS / "manifest.json").read_text(encoding="utf-8"))
    items = [item for item in manifest["items"] if not ids or item["id"] in ids]
    config = json.loads((ROOT / "test_artifacts/backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    config["stage_timeout_sec"] = 1800
    store = PcStore(CORPUS / "pc_index.sqlite3")
    library = "downloaded-public-corpus-20-v1"
    failures = 0
    for item in items:
        evidence = CORPUS / "logs" / item["id"]
        previous = CORPUS / "results" / (item["id"] + ".json")
        if previous.exists():
            attempt = CORPUS / "attempts" / item["id"] / str(time.time_ns())
            attempt.mkdir(parents=True)
            shutil.copyfile(previous, attempt / "result.json")
            if evidence.exists():
                shutil.copytree(evidence, attempt / "logs")
        engine = PcEngine(store, EvidenceRunner(sys.executable, ROOT / "test_artifacts/models", config, evidence_dir=evidence))
        store.authorize(library, item["sha256"], {"media_type": item["media_type"], "input_kind": "original"})
        started = time.perf_counter()
        with GpuSamples() as gpu:
            result = engine.process(library, Path(item["path"]), item["sha256"], item["media_type"])
        validation = validate(item, result)
        if validation["passed"]:
            cached = engine.process(library, Path(item["path"]), item["sha256"], item["media_type"])
            if set(cached["reused_stages"]) != set(STAGES):
                validation["errors"].append("Cache replay failed")
                validation["passed"] = False
            else:
                validation["checks"].append("all_stages_reused_on_replay")
        report = {"item": item, "status": "passed" if validation["passed"] else "failed", "accuracy_benchmark": False,
            "elapsed_sec": round(time.perf_counter() - started, 3), "validation": validation, "result": result,
            "gpu_samples": gpu.samples, "peak_total_gpu_memory_mib": max((s["gpu_memory_mib"] for s in gpu.samples), default=None)}
        write_json(CORPUS / "results" / (item["id"] + ".json"), report)
        failures += report["status"] != "passed"
        print(json.dumps({"completed": item["id"], "status": report["status"], "elapsed_sec": report["elapsed_sec"], "errors": validation["errors"]}), flush=True)
    summary()
    return bool(failures)


def summary():
    reports = [json.loads(path.read_text(encoding="utf-8")) for path in sorted((CORPUS / "results").glob("*.json"))]
    entries = []
    for report in reports:
        result = report["result"]
        stages = result["stage_results"]
        entries.append({"id": report["item"]["id"], "media_type": report["item"]["media_type"], "status": report["status"],
            "elapsed_sec": report["elapsed_sec"], "stages": result["stages"], "errors": report["validation"]["errors"],
            "sampled_frames": len(stages.get("prepare", {}).get("frames", [])), "faces": len(result.get("faces", [])),
            "captions": [c["text"] for c in stages.get("captions", {}).get("captions", [])],
            "ocr": [o["text"] for o in stages.get("ocr", {}).get("ocr", [])],
            "speech": [s["transcript"] for s in stages.get("speech", {}).get("utterances", [])],
            "transcript_status": stages.get("speech", {}).get("transcript_status"),
            "vectors": len(stages.get("embedding", {}).get("vectors", [])), "peak_total_gpu_memory_mib": report["peak_total_gpu_memory_mib"]})
    report = {"expected": 20, "completed": len(entries), "passed": sum(e["status"] == "passed" for e in entries),
        "failed": sum(e["status"] != "passed" for e in entries), "accuracy_benchmark": False, "items": entries}
    report["totals"] = {
        "elapsed_sec": round(sum(entry["elapsed_sec"] for entry in entries), 3),
        "sampled_frames": sum(entry["sampled_frames"] for entry in entries),
        "face_observations": sum(entry["faces"] for entry in entries),
        "captions": sum(len(entry["captions"]) for entry in entries),
        "ocr_regions": sum(len(entry["ocr"]) for entry in entries),
        "speech_segments": sum(len(entry["speech"]) for entry in entries),
        "embedding_vectors": sum(entry["vectors"] for entry in entries),
        "peak_total_gpu_memory_mib": max((entry["peak_total_gpu_memory_mib"] for entry in entries if entry["peak_total_gpu_memory_mib"] is not None), default=None),
    }
    review_path = CORPUS / "quality-review.json"
    reviews = json.loads(review_path.read_text(encoding="utf-8")) if review_path.exists() else {}
    write_json(CORPUS / "summary.json", report)
    cards = []
    for entry in entries:
        key = entry["id"]
        e = html.escape
        text = entry["captions"][0] if entry["captions"] else "No caption produced"
        lines = [f'<article><img src="previews/{key}.jpg" alt="{key}"><h2>{key} · {entry["status"]}</h2>',
            f'<p>{e(text)}</p><p class="meta">{entry["elapsed_sec"]:.1f} s · {entry["sampled_frames"]} sampled frames · {entry["faces"]} face observations · {entry["vectors"]} vectors</p>']
        if entry["errors"]:
            lines.append('<p class="error">' + e("; ".join(entry["errors"])) + '</p>')
        if key in reviews:
            lines.append('<p><strong>Visual review:</strong> ' + e(reviews[key]) + '</p>')
        details = {"captions": entry["captions"], "ocr": entry["ocr"], "speech": entry["speech"], "transcript_status": entry["transcript_status"], "stages": entry["stages"]}
        lines.append('<details><summary>All outputs</summary><pre>' + e(json.dumps(details, indent=2, ensure_ascii=False)) + '</pre></details>')
        lines.append(f'<p><a href="results/{key}.json">Full evidence JSON</a></p></article>')
        cards.append("\n".join(lines))
    document = '<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>20-file backend validation</title>'
    document += '<style>body{font:16px system-ui;background:#101827;color:#edf3ff;margin:32px;line-height:1.5}h1{margin-bottom:8px}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(290px,1fr));gap:20px}article{background:#1c293d;padding:18px;border-radius:14px}img{width:100%;height:210px;object-fit:contain;background:#0b1220}h2{font-size:18px}a{color:#81ccff}.meta{color:#b1bfd4;font-size:14px}pre{white-space:pre-wrap;overflow-wrap:anywhere;font-size:12px}.error{color:#ffb7ae}</style>'
    document += f'<h1>10 images + 10 videos · real backend validation</h1><p>{report["completed"]}/20 completed · {report["passed"]} passed · {report["failed"]} failed</p>'
    document += '<p>Public upstream samples, processed in full. Checks cover execution, timestamps, vector shape/normalization and cache replay. This is not a labeled accuracy benchmark. GPU samples include other applications.</p><p><a href="manifest.json">Source URLs and hashes</a> · <a href="summary.json">Summary JSON</a></p><div class="grid">' + '\n'.join(cards) + '</div></html>'
    (CORPUS / "report.html").write_text(document, encoding="utf-8")
    print(json.dumps({k:v for k,v in report.items() if k != "items"}), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("download", "run", "summary"))
    parser.add_argument("--ids", nargs="*")
    args = parser.parse_args()
    if args.action == "download":
        download()
    elif args.action == "run":
        return run(args.ids)
    else:
        summary()


if __name__ == "__main__":
    raise SystemExit(main())
