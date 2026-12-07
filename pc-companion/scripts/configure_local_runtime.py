"""Connect downloaded local assets and isolated Python environments to the backend."""
import argparse
import json
import os
import time
from pathlib import Path

from ai_gallery_pc.stage_worker import ollama_call


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--data-dir", type=Path, default=Path(__file__).parent.parent / "test_artifacts/backend-data")
    args = parser.parse_args()
    root = Path(__file__).parent.parent.resolve()
    python = root / ".venv/Scripts/python.exe"
    ocr = root / ".ocr-venv/Scripts/python.exe"
    assert python.is_file() and ocr.is_file(), "Create both inference environments first"
    target = args.data_dir.resolve() / "pipeline_settings.json"
    settings = json.loads(target.read_text(encoding="utf-8")) if target.exists() else {}
    gpu_python = root / ".embedding-gpu-venv/Scripts/python.exe"
    gpu_report_path = root / "test_artifacts/verified-embedding-gpu.json"
    gpu_report = json.loads(gpu_report_path.read_text(encoding="utf-8")) if gpu_report_path.exists() else {}
    gpu_verified = (gpu_python.is_file() and gpu_report.get("status") == "passed" and
        gpu_report.get("model_revision") == "f9972ac22e696a105c482202646979e33e4b5a1e")
    from ai_gallery_pc.engine import query_free_vram_mib
    free_vram = query_free_vram_mib()
    cores = os.cpu_count() or 8
    if gpu_verified:
        emb_bs = 4 if (free_vram is None or free_vram < 5200) else 8
        if free_vram is not None and free_vram < 2600:
            emb_bs = 2
        settings.update(embedding_device="cuda", embedding_batch_size=emb_bs)
    settings.setdefault("embedding_dimensions", 768)
    settings.setdefault("image_group_items", 64)
    settings.setdefault("video_group_items", 8)
    settings.setdefault("caption_num_ctx", 2048 if (free_vram is None or free_vram < 5200) else 4096)
    settings.setdefault("face_cpu_threads", max(4, min(12, cores)))
    settings.setdefault("ocr_cpu_threads", max(4, min(8, cores)))
    settings.setdefault("face_track_reuse", True)
    settings.setdefault("ocr_det_batch_size", 4)
    settings.setdefault("ocr_hi_cascade_thresh", 0.90)
    settings.setdefault("ocr_frame_dedup_mae", 2.5)
    settings.setdefault("gpu_co_residency", "auto")
    settings.setdefault("heterogeneous_pipeline", True)
    gate_pointer = root / "test_artifacts/acceleration/gating-latest.json"
    gate_verified = False
    if gate_pointer.exists():
        gate_dir = Path(json.loads(gate_pointer.read_text(encoding="utf-8"))["directory"])
        report = json.loads((gate_dir / "summary.json").read_text(encoding="utf-8"))
        gate_verified = report.get("items") == 20 and all(not item["dropped_baseline_regions"] for item in report["decisions"])
    settings.setdefault("ocr_text_gate", "qwen_primary" if gate_verified else "off")
    mkldnn_path = root / "test_artifacts/acceleration/ocr-mkldnn/summary.json"
    if mkldnn_path.exists():
        checks = json.loads(mkldnn_path.read_text(encoding="utf-8"))
        if len(checks) == 2 and all(item.get("status") == "passed" for item in checks):
            settings.setdefault("ocr_mkldnn", True)
    model = "qwen3.5:0.8b"
    caption = {"caption_endpoint": "http://127.0.0.1:11434"}
    entry = next((item for item in ollama_call(caption, "/api/tags")["models"] if item["name"] == model), None)
    if entry is None:
        raise RuntimeError(f"Install the default vision model first: ollama pull {model}")
    settings.pop("caption_runtime", None)
    settings.update(caption_backend="ollama", caption_managed=False, caption_model=model,
        caption_endpoint=caption["caption_endpoint"], caption_revision=entry["digest"],
        face_weights_revision="51ca7e153bccebdbae224779e23c9c243e2fec85", speech_device="cuda",
        stage_python={stage: str(ocr if stage == "ocr" else gpu_python if stage == "embedding" and gpu_verified else python) for stage in ("prepare", "faces", "captions", "ocr", "speech", "embedding")},
        cuda_dll_directories=sorted({str(p.parent) for p in (root / ".venv/Lib/site-packages/nvidia").rglob("*.dll")}))
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(json.dumps(settings, indent=2), encoding="utf-8")
    print(f"Configured {target}")
    # Publish readiness only from retained successful real-inference evidence.
    os.environ["AI_GALLERY_SKIP_VENV"] = "1"
    os.environ["AI_GALLERY_DATA_DIR"] = str(target.parent)
    os.environ["AI_GALLERY_MODELS_DIR"] = str(root / "test_artifacts/models")
    from ai_gallery_pc import server as app
    for key, spec in app.INSTALLER.MODEL_SPECS.items():
        report_path = gpu_report_path if key == "embeddings" and gpu_verified else root / "test_artifacts" / ("verified-" + {"embeddings": "embedding", "prepare": "pipeline"}.get(key, key) + ".json")
        if not report_path.exists():
            continue
        report = json.loads(report_path.read_text(encoding="utf-8"))
        if report.get("status") == "passed" and (key != "captions" or report.get("revision") == settings["caption_revision"]):
            marker = {"key": key, "model_ref": spec["model_ref"], "model_revision": spec["model_revision"],
                "verified_at": time.time(), "python_exec": str(ocr if key == "ocr" else gpu_python if key == "embeddings" and gpu_verified else python), "evidence": str(report_path)}
            app.INSTALLER._ready_marker_path(key).write_text(json.dumps(marker, indent=2), encoding="utf-8")


if __name__ == "__main__":
    main()
