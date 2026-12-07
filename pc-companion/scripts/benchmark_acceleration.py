"""Measure caption-gated OCR and batched CUDA embeddings against retained evidence."""
import argparse
import contextlib
import json
import tempfile
import time
from pathlib import Path

from ai_gallery_pc.engine import StageRunner
from ai_gallery_pc.stage_worker import ocr_frames
from scripts.verify_models import GpuSamples

ROOT = Path(__file__).resolve().parent.parent


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("gating", "embedding"))
    parser.add_argument("--ids", nargs="*")
    args = parser.parse_args()
    items = json.loads((ROOT / "test_artifacts/corpus20/manifest.json").read_text(encoding="utf-8"))["items"]
    if args.ids:
        items = [item for item in items if item["id"] in args.ids]
    elif args.mode == "embedding":
        items = items[:8]
    config = json.loads((ROOT / "test_artifacts/backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    config["ocr_text_gate"] = "caption"
    if args.mode == "embedding":
        config.update(embedding_device="cuda", embedding_dimensions=256, embedding_batch_size=8)
        config["stage_python"]["embedding"] = str(ROOT / ".embedding-gpu-venv/Scripts/python.exe")
    destination = ROOT / "test_artifacts/acceleration" / (args.mode + "-" + str(time.time_ns()))
    destination.mkdir(parents=True)
    print("Evidence: " + str(destination), flush=True)
    save(destination / "settings.json", config)
    runner = StageRunner(config["stage_python"]["prepare"], ROOT / "test_artifacts/models", config)
    with contextlib.ExitStack() as resources:
        prepared = []
        with runner.stage_group("prepare"):
            for item in items:
                scratch = Path(resources.enter_context(tempfile.TemporaryDirectory(prefix=item["id"] + "_", dir=destination)))
                baseline = json.loads((ROOT / "test_artifacts/qwen08/pipeline" / (item["id"] + ".json")).read_text(encoding="utf-8"))["result"]["stage_results"]
                request = {"file_path": item["path"], "media_type": item["media_type"], "prior": baseline}
                request["prepared"] = runner.run("prepare", request, scratch)
                prepared.append((item, request, scratch))
        if args.mode == "gating":
            decisions = []
            with runner.stage_group("captions"):
                for item, request, scratch in prepared:
                    started = time.perf_counter()
                    captions = runner.run("captions", request, scratch)
                    request["prior"]["captions"] = captions
                    selected = ocr_frames({**request, "config": config})
                    selected_times = {frame["timestamp_sec"] for frame in selected}
                    dropped = [entry for entry in request["prior"]["ocr"]["ocr"] if entry["timestamp_sec"] not in selected_times]
                    decision = {"id": item["id"], "caption_sec": round(time.perf_counter() - started, 4),
                        "frames": len(request["prepared"]["frames"]), "ocr_frames": len(selected),
                        "baseline_ocr_regions": len(request["prior"]["ocr"]["ocr"]),
                        "dropped_baseline_regions": dropped, "captions": captions}
                    save(destination / (item["id"] + ".json"), decision)
                    decisions.append(decision)
                    print(json.dumps({k: decision[k] for k in ("id", "frames", "ocr_frames", "baseline_ocr_regions")}), flush=True)
            started = time.perf_counter()
            ocr_results = []
            with runner.stage_group("ocr"):
                for item, request, scratch in prepared[:8]:
                    start = time.perf_counter()
                    result = runner.run("ocr", request, scratch)
                    ocr_results.append({"id": item["id"], "elapsed_sec": round(time.perf_counter() - start, 4), "result": result})
            summary = {"mode": args.mode, "items": len(items), "decisions": decisions,
                "first_group_ocr_wall_sec": round(time.perf_counter() - started, 4), "ocr_results": ocr_results,
                "baseline_first_eight_ocr_sec": 93.5854, "accuracy_benchmark": False}
        else:
            with GpuSamples() as gpu:
                with runner.stage_group("embedding"):
                    runs = []
                    for label, dimensions in (("cold256", 256), ("warm256", 256), ("warm768", 768)):
                        runner.config["embedding_dimensions"] = dimensions
                        started = time.perf_counter()
                        result = runner.run_many("embedding", [(request, scratch) for _, request, scratch in prepared])
                        run = {"label": label, "elapsed_sec": round(time.perf_counter() - started, 4), "results": result}
                        runs.append(run)
                        save(destination / (label + ".json"), run)
                        print(json.dumps({"label": label, "elapsed_sec": run["elapsed_sec"],
                            "vectors": sum(len(r["vectors"]) for r in result), "device": result[0]["device"],
                            "dtype": result[0]["dtype"], "batch_size": result[0]["batch_size"],
                            "peak_allocated_gpu_bytes": result[0]["peak_allocated_gpu_bytes"]}), flush=True)
            import numpy as np
            differences = []
            for short, full in zip(runs[1]["results"], runs[2]["results"]):
                for small, large in zip(short["vectors"], full["vectors"]):
                    truncated = np.asarray(large["vector"][:256])
                    truncated /= np.linalg.norm(truncated)
                    differences.append(float(np.dot(small["vector"], truncated)))
            summary = {"mode": args.mode, "items": len(items), "runs": [
                {k: v for k, v in run.items() if k != "results"} for run in runs],
                "minimum_256_vs_truncated768_cosine": min(differences),
                "peak_total_gpu_memory_mib": max((sample["gpu_memory_mib"] for sample in gpu.samples), default=None),
                "baseline_first_eight_embedding_sec": 79.22,
                "accuracy_benchmark": False}
            summary["status"] = "passed" if min(differences) > 0.999 else "failed"
            if summary["status"] == "passed":
                save(ROOT / "test_artifacts/verified-embedding-gpu.json", {**summary,
                    "evidence": str(destination), "dimensions": 256,
                    "model_revision": runs[1]["results"][0]["revision"],
                    "python_exec": config["stage_python"]["embedding"]})
    save(destination / "summary.json", summary)
    save(destination.parent / (args.mode + "-latest.json"), {"directory": str(destination)})
    print(json.dumps(summary), flush=True)


if __name__ == "__main__":
    main()
