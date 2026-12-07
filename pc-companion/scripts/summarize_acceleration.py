"""Compare retained execution timings and OCR candidates without treating either as ground truth."""
import argparse
import json
from pathlib import Path

from ai_gallery_pc.store import iou

ROOT = Path(__file__).resolve().parent.parent


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def summarize(destination):
    current = load(destination / "summary.json")
    baseline_dir = ROOT / "test_artifacts/qwen08/pipeline"
    baseline = load(baseline_dir / "summary.json")
    totals, previous_totals, comparisons = {}, {}, []
    for item in current["items"]:
        stages = load(destination / (item["id"] + ".json"))["result"]["stage_results"]
        old = load(baseline_dir / (item["id"] + ".json"))["result"]["stage_results"]
        for stage, payload in stages.items():
            totals[stage] = totals.get(stage, 0) + payload.get("elapsed_sec", 0)
            previous_totals[stage] = previous_totals.get(stage, 0) + old.get(stage, {}).get("elapsed_sec", 0)
        recognized = stages.get("ocr", {}).get("ocr", [])
        prior = old.get("ocr", {}).get("ocr", [])
        missing, changed = [], []
        for region in prior:
            matches = [candidate for candidate in recognized
                if candidate["timestamp_sec"] == region["timestamp_sec"]
                and iou(candidate["bbox_norm"], region["bbox_norm"]) >= 0.7]
            if not matches:
                missing.append(region)
            elif not any(candidate["text"] == region["text"] for candidate in matches):
                changed.append({"before": region, "after": matches})
        before_times = [frame["timestamp_sec"] for frame in old["prepare"]["frames"]]
        after_times = [frame["timestamp_sec"] for frame in stages["prepare"]["frames"]]
        comparisons.append({"id": item["id"], "status": item["status"],
            "original_sample_times_unchanged": before_times == after_times,
            "sampled_frames": len(after_times), "skipped_ocr_frames": stages.get("ocr", {}).get("skipped_frames", 0),
            "baseline_ocr_regions": len(prior), "current_ocr_regions": len(recognized),
            "baseline_regions_without_matching_box": missing, "baseline_regions_with_changed_text": changed,
            "vectors": len(stages.get("embedding", {}).get("vectors", [])),
            "dimensions": stages.get("embedding", {}).get("dimensions")})
    result = {"status": current["status"], "files": current["expected"], "passed": current["passed"],
        "elapsed_sec": current["elapsed_sec"], "baseline_elapsed_sec": baseline["elapsed_sec"],
        "throughput_speedup": round(baseline["elapsed_sec"] / current["elapsed_sec"], 4),
        "stage_total_sec": {key: round(value, 4) for key, value in totals.items()},
        "baseline_stage_total_sec": {key: round(value, 4) for key, value in previous_totals.items()},
        "sampled_frames": sum(item["sampled_frames"] for item in comparisons),
        "skipped_ocr_frames": sum(item["skipped_ocr_frames"] for item in comparisons),
        "baseline_ocr_regions": sum(item["baseline_ocr_regions"] for item in comparisons),
        "current_ocr_regions": sum(item["current_ocr_regions"] for item in comparisons),
        "baseline_regions_without_matching_box": sum(len(item["baseline_regions_without_matching_box"]) for item in comparisons),
        "baseline_regions_with_changed_text": sum(len(item["baseline_regions_with_changed_text"]) for item in comparisons),
        "vectors": sum(item["vectors"] for item in comparisons),
        "original_sample_times_unchanged": all(item["original_sample_times_unchanged"] for item in comparisons),
        "accuracy_benchmark": False, "comparison_is_ground_truth": False, "items": comparisons}
    (destination / "acceleration-summary.json").write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({key: value for key, value in result.items() if key != "items"}))
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=ROOT / "test_artifacts/accelerated-pipeline")
    summarize(parser.parse_args().output)
