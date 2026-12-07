"""Retain real Qwen 0.8B caption and grouped-pipeline measurements on the corpus."""
import argparse
import contextlib
import json
import html
import shutil
import tempfile
import time
from pathlib import Path

from ai_gallery_pc.engine import PcEngine, StageRunner
from ai_gallery_pc.store import PcStore
from scripts.test_downloaded_media import validate

ROOT = Path(__file__).resolve().parent.parent


def save(path, data):
    path.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")


def report(destination):
    summary = json.loads((destination / "summary.json").read_text(encoding="utf-8"))
    reviews_path = destination.parent / "quality-review.json"
    reviews = json.loads(reviews_path.read_text(encoding="utf-8")) if reviews_path.exists() else {}
    cards = []
    (destination / "previews").mkdir(exist_ok=True)
    for item in summary["items"]:
        shutil.copyfile(ROOT / "test_artifacts/corpus20/previews" / (item["id"] + ".jpg"), destination / "previews" / (item["id"] + ".jpg"))
        result = json.loads((destination / (item["id"] + ".json")).read_text(encoding="utf-8"))
        payload = result.get("result", {})
        captions = payload.get("captions", []) if summary["mode"] == "captions" else payload.get("stage_results", {}).get("captions", {}).get("captions", [])
        details = "".join(f'<p>{html.escape(str(c.get("start_sec")))}–{html.escape(str(c.get("end_sec")))}: {html.escape(c["text"])}</p>' for c in captions)
        if item["id"] in reviews:
            details += '<p><strong>Visual review:</strong> ' + html.escape(reviews[item["id"]]) + '</p>'
        cards.append(f'<article><h2>{item["id"]}: {item["status"]}</h2><img src="previews/{item["id"]}.jpg">'
            f'<pre>{html.escape(json.dumps(item, indent=2))}</pre>{details}</article>')
    document = '<!doctype html><meta charset="utf-8"><title>Qwen 0.8B validation</title><style>body{font:16px system-ui;max-width:1200px;margin:30px auto;background:#111827;color:#e5e7eb}article{padding:20px;border:1px solid #4b5563;margin:20px 0;overflow:auto}img{float:right;width:280px;margin:10px}pre{white-space:pre-wrap}</style>'
    document += f'<h1>{html.escape(summary["model"])}: {summary["passed"]}/{summary["expected"]} completed</h1><p>Mode: {summary["mode"]}. Wall time: {summary["elapsed_sec"]} seconds. Thinking disabled. Execution validation; accuracy is reviewed separately.</p>'
    document += "".join(cards)
    (destination / "report.html").write_text(document, encoding="utf-8")


def verify_pipeline_results(destination):
    summary = json.loads((destination / "summary.json").read_text(encoding="utf-8"))
    manifest = json.loads((ROOT / "test_artifacts/corpus20/manifest.json").read_text(encoding="utf-8"))["items"]
    lookup = {item["id"]: item for item in manifest}
    settings_path = destination / "settings.json"
    config = json.loads((settings_path if settings_path.exists() else ROOT / "test_artifacts/backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    engine = PcEngine(PcStore(destination / "index.sqlite3"), StageRunner(config["stage_python"]["prepare"], ROOT / "test_artifacts/models", config))
    for entry in summary["items"]:
        item = lookup[entry["id"]]
        path = destination / (item["id"] + ".json")
        data = json.loads(path.read_text(encoding="utf-8"))
        validation = validate(item, data["result"])
        if validation["passed"]:
            cached = engine.process("benchmark-phone", item["path"], item["sha256"], item["media_type"])
            if len(cached["reused_stages"]) != 6:
                validation["passed"] = False
                validation["errors"].append("Cache replay did not reuse all stages")
            else:
                validation["checks"].append("all_stages_reused_on_replay")
        data.update(validation=validation, status="passed" if validation["passed"] else "failed")
        entry["status"] = data["status"]
        save(path, data)
    summary["passed"] = sum(item["status"] == "passed" for item in summary["items"])
    summary["status"] = "passed" if summary["passed"] == summary["expected"] else "failed"
    summary["structural_validation_and_cache_replay"] = True
    save(destination / "summary.json", summary)
    report(destination)
    print(json.dumps({key: value for key, value in summary.items() if key != "items"}))
    if summary["status"] != "passed":
        raise SystemExit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=("captions", "pipeline"), default="captions")
    parser.add_argument("--ids", nargs="*")
    parser.add_argument("--verify-results", action="store_true", help="Validate saved full-pipeline outputs and prove cache replay")
    parser.add_argument("--output", type=Path, help="Separate evidence directory; default retains the original 0.8B run")
    args = parser.parse_args()
    if args.verify_results:
        verify_pipeline_results(args.output or ROOT / "test_artifacts/qwen08/pipeline")
        return
    corpus = ROOT / "test_artifacts/corpus20"
    items = json.loads((corpus / "manifest.json").read_text(encoding="utf-8"))["items"]
    items = [item for item in items if not args.ids or item["id"] in args.ids]
    config = json.loads((ROOT / "test_artifacts/backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    destination = args.output or ROOT / "test_artifacts/qwen08" / args.mode
    destination.mkdir(parents=True, exist_ok=True)
    save(destination / "settings.json", config)
    runner = StageRunner(config["stage_python"]["prepare"], ROOT / "test_artifacts/models", config)
    results = []
    started = time.perf_counter()
    if args.mode == "captions":
        with contextlib.ExitStack() as resources:
            prepared = []
            with runner.stage_group("prepare"):
                for item in items:
                    scratch = Path(resources.enter_context(tempfile.TemporaryDirectory(prefix="caption_benchmark_", dir=destination)))
                    request = {"file_path": item["path"], "media_type": item["media_type"]}
                    request["prepared"] = runner.run("prepare", request, scratch)
                    prepared.append((item, request, scratch))
            with runner.stage_group("captions"):
                for item, request, scratch in prepared:
                    start = time.perf_counter()
                    try:
                        payload = runner.run("captions", request, scratch)
                        assert payload["captions"], "No captions returned"
                        result = {"id": item["id"], "status": "passed", "result": payload}
                    except Exception as exc:
                        result = {"id": item["id"], "status": "failed", "error": str(exc)}
                    result["elapsed_sec"] = round(time.perf_counter() - start, 4)
                    save(destination / (item["id"] + ".json"), result)
                    results.append(result)
                    print(json.dumps({k: result[k] for k in ("id", "status", "elapsed_sec")}), flush=True)
    else:
        store = PcStore(destination / "index.sqlite3")
        engine = PcEngine(store, runner)
        # Retain evidence incrementally for each bounded group.
        for offset in range(0, len(items), 8):
            group = items[offset:offset + 8]
            requests = []
            for item in group:
                store.authorize("benchmark-phone", item["sha256"], {})
                requests.append(dict(file_path=item["path"], file_hash=item["sha256"], media_type=item["media_type"]))
            start = time.perf_counter()
            outputs = engine.process_many("benchmark-phone", requests)
            group_sec = round(time.perf_counter() - start, 4)
            for item, output in zip(group, outputs):
                validation = validate(item, output)
                result = {"id": item["id"], "status": "passed" if validation["passed"] else "failed",
                    "validation": validation, "group_elapsed_sec": group_sec, "group_items": len(group), "result": output}
                save(destination / (item["id"] + ".json"), result)
                results.append(result)
                print(json.dumps({k: result[k] for k in ("id", "status", "group_elapsed_sec", "group_items")}), flush=True)
    summary = {"model": config["caption_model"], "revision": config["caption_revision"], "mode": args.mode,
        "expected": len(items), "passed": sum(r["status"] == "passed" for r in results),
        "elapsed_sec": round(time.perf_counter() - started, 4), "accuracy_benchmark": False,
        "items": [{k: v for k, v in result.items() if k != "result"} for result in results]}
    summary["status"] = "passed" if summary["passed"] == len(items) else "failed"
    save(destination / "summary.json", summary)
    report(destination)
    if args.mode == "captions" and summary["status"] == "passed":
        save(ROOT / "test_artifacts/verified-captions.json", summary)
    print(json.dumps(summary), flush=True)
    if summary["status"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
