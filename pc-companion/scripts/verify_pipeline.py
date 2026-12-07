"""Run the real checkpointed pipeline and prove a second pass reuses all stages."""
import hashlib
import json
import sys
import time
from pathlib import Path

from ai_gallery_pc.engine import PcEngine, StageRunner, STAGES
from ai_gallery_pc.store import PcStore


def main():
    root = Path(__file__).parent.parent.resolve()
    artifacts = root / "test_artifacts"
    config = json.loads((artifacts / "backend-data/pipeline_settings.json").read_text(encoding="utf-8"))
    store = PcStore(artifacts / "pipeline-verification.sqlite3")
    library = "real-fixture-verification-" + str(time.time_ns())
    image = artifacts / "astronaut.png"
    digest = hashlib.sha256(image.read_bytes()).hexdigest()
    store.authorize(library, digest, {"input_kind": "original", "media_type": "image"})
    engine = PcEngine(store, StageRunner(sys.executable, artifacts / "models", config))
    started = time.perf_counter()
    result = engine.process(library, image, digest, "image")
    elapsed = time.perf_counter() - started
    assert result["all_required_stages_ok"], result["errors"]
    assert result["faces"] and result["stage_results"]["captions"]["captions"]
    assert result["stage_results"]["embedding"]["dimensions"] == 768
    cached = engine.process(library, image, digest, "image")
    assert set(cached["reused_stages"]) == set(STAGES), cached
    plan = engine.plan(library, [{"file_hash": digest, "input_kind": "original"}])
    assert not plan[0]["needs_upload"], plan
    report = {"status": "passed", "accuracy_benchmark": False, "elapsed_sec": round(elapsed, 3),
        "result": result, "cached_stages": cached["reused_stages"], "plan": plan,
        "managed_qwen": True, "phone_integration_tested": False}
    (artifacts / "verified-pipeline.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps({k: v for k, v in report.items() if k != "result"}))


if __name__ == "__main__":
    main()
