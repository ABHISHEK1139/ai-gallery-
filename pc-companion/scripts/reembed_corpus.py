"""Regenerate full vectors while preserving separate historical acceleration evidence."""
import argparse
import json
import sqlite3
import time
from pathlib import Path

from ai_gallery_pc.engine import PcEngine, StageRunner
from ai_gallery_pc.store import PcStore
from scripts.benchmark_grouped_pipeline import report, save
from scripts.test_downloaded_media import validate

ROOT = Path(__file__).resolve().parent.parent


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=Path, default=ROOT / "test_artifacts/accelerated-pipeline")
    parser.add_argument("--output", type=Path, default=ROOT / "test_artifacts/accelerated-pipeline-768")
    args = parser.parse_args()
    destination = args.output.resolve()
    if destination == args.source.resolve():
        parser.error("Use a separate output directory to retain historical evidence")
    destination.mkdir(parents=True, exist_ok=True)
    target_db = destination / "index.sqlite3"
    if not target_db.exists():
        with sqlite3.connect(args.source / "index.sqlite3") as source, sqlite3.connect(target_db) as target:
            source.backup(target)
    config = json.loads((ROOT / "test_artifacts/backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    config["embedding_dimensions"] = 768
    save(destination / "settings.json", config)
    items = json.loads((ROOT / "test_artifacts/corpus20/manifest.json").read_text(encoding="utf-8"))["items"]
    engine = PcEngine(PcStore(target_db), StageRunner(config["stage_python"]["prepare"], ROOT / "test_artifacts/models", config))
    started, results = time.perf_counter(), []
    for offset in range(0, len(items), 8):
        group = items[offset:offset + 8]
        requests = [dict(file_path=item["path"], file_hash=item["sha256"], media_type=item["media_type"]) for item in group]
        begin = time.perf_counter()
        outputs = engine.process_many("benchmark-phone", requests)
        group_elapsed = round(time.perf_counter() - begin, 4)
        for item, output in zip(group, outputs):
            checks = validate(item, output)
            if not {"prepare", "faces", "captions", "ocr", "speech"}.issubset(output["reused_stages"]):
                checks["passed"] = False
                checks["errors"].append("An upstream checkpoint was unexpectedly invalidated")
            if output["stage_results"].get("embedding", {}).get("dimensions") != 768:
                checks["passed"] = False
                checks["errors"].append("Expected full 768D output")
            replay = engine.process("benchmark-phone", item["path"], item["sha256"], item["media_type"])
            if len(replay["reused_stages"]) != 6:
                checks["passed"] = False
                checks["errors"].append("Cache replay did not reuse all six stages")
            else:
                checks["checks"].append("all_stages_reused_on_replay")
            entry = {"id": item["id"], "status": "passed" if checks["passed"] else "failed",
                "group_elapsed_sec": group_elapsed, "validation": checks, "result": output}
            save(destination / (item["id"] + ".json"), entry)
            results.append(entry)
            print(json.dumps({"id": item["id"], "status": entry["status"], "group_elapsed_sec": group_elapsed}), flush=True)
    summary = {"model": config["caption_model"], "mode": "768d-reembedding-with-upstream-cache",
        "expected": len(items), "passed": sum(entry["status"] == "passed" for entry in results),
        "elapsed_sec": round(time.perf_counter() - started, 4), "full_pipeline_timing": False,
        "embedding_dimensions": 768, "accuracy_benchmark": False, "structural_validation_and_cache_replay": True,
        "source": str(args.source.resolve()), "items": [{k: v for k, v in entry.items() if k != "result"} for entry in results]}
    summary["status"] = "passed" if summary["passed"] == len(items) else "failed"
    save(destination / "summary.json", summary)
    report(destination)
    print(json.dumps({key: value for key, value in summary.items() if key != "items"}), flush=True)
    if summary["status"] != "passed":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
