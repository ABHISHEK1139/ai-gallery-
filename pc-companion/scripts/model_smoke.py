"""Explicit developer model smoke tests. Downloads test-only weights with --download.

These are runtime checks, not labeled accuracy or VRAM benchmarks. Face weights are
restricted by their upstream license and are never included in the backend executable.
"""
import argparse
import hashlib
import json
import os
import sys
import time
import urllib.request
from pathlib import Path


def download(url, destination):
    if destination.exists():
        return
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(".partial")
    with urllib.request.urlopen(url, timeout=120) as response, temporary.open("wb") as output:
        while chunk := response.read(1024 * 1024):
            output.write(chunk)
    temporary.replace(destination)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--faces", action="store_true")
    parser.add_argument("--embeddings", action="store_true")
    parser.add_argument("--download", action="store_true")
    args = parser.parse_args()
    artifacts = Path(__file__).parent.parent / "test_artifacts"
    artifacts.mkdir(exist_ok=True)
    report = {}
    if args.faces:
        started = time.perf_counter()
        directory = artifacts / "models" / "models" / "antelopev2"
        reference = "51ca7e153bccebdbae224779e23c9c243e2fec85"
        if args.download:
            for source, target in (("detection/model.onnx", "scrfd_10g_bnkps.onnx"), ("recognition/model.onnx", "glintr100.onnx")):
                download(f"https://huggingface.co/immich-app/antelopev2/resolve/{reference}/{source}", directory / target)
            download("https://raw.githubusercontent.com/scikit-image/scikit-image/v0.19.3/skimage/data/astronaut.png", artifacts / "astronaut.png")
        try:
            from ai_gallery_pc.face_onnx import AntelopeFaces
            import cv2
            import numpy as np
            model = AntelopeFaces(directory)
            image = cv2.imread(str(artifacts / "astronaut.png"))
            original = model.get(image)
            changed = cv2.convertScaleAbs(image, alpha=0.9, beta=8)
            variant = model.get(changed)
            assert original and variant, "Expected a face in public NASA portrait and brightness variant"
            similarity = float(np.dot(original[0].normed_embedding, variant[0].normed_embedding))
            assert similarity > 0.7, f"Unexpected self-match similarity: {similarity}"
            assert not model.get(np.zeros((512, 512, 3), dtype=np.uint8))
            report["faces"] = {"status": "passed", "reference": reference,
                "portrait": "NASA astronaut portrait from scikit-image", "detections": len(original),
                "signature_dimensions": int(original[0].normed_embedding.size), "brightness_variant_cosine": similarity,
                "blank_image_faces": 0, "elapsed_sec": time.perf_counter() - started,
                "weights": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in directory.glob("*.onnx")},
                "provider": "CPUExecutionProvider", "accuracy_benchmark": False}
        except Exception as exc:
            report["faces"] = {"status": "failed", "error": f"{type(exc).__name__}: {exc}"}
    if args.embeddings:
        started = time.perf_counter()
        try:
            from PIL import Image
            import numpy as np
            import torch
            from sentence_transformers import SentenceTransformer
            revision = "f9972ac22e696a105c482202646979e33e4b5a1e"
            if not args.download:
                os.environ["HF_HUB_OFFLINE"] = "1"
            local_model = artifacts / "models/embedding"
            model = SentenceTransformer(str(local_model) if local_model.exists() else "google/embeddinggemma-2", revision=revision,
                cache_folder=str(artifacts / "embedding_cache"), device="cpu", config_kwargs={"audio_config": None},
                model_kwargs={"dtype": torch.float32})
            image = Image.open(artifacts / "astronaut.png").convert("RGB")
            vectors = [np.asarray(model.encode(v, normalize_embeddings=True)) for v in (image, "title: none | text: A portrait of an astronaut wearing a spacesuit")]
            assert vectors[0].shape == vectors[1].shape and vectors[0].size == 768
            assert all(abs(float(np.linalg.norm(v)) - 1) < 1e-3 for v in vectors)
            query = np.asarray(model.encode("an astronaut in a spacesuit", prompt_name="SearchQuery", normalize_embeddings=True))
            assert query.shape == vectors[0].shape
            distractor = np.asarray(model.encode("title: none | text: A bowl of vegetable soup on a dining table", normalize_embeddings=True))
            scores = {"matching_caption": float(query @ vectors[1]), "unrelated_caption": float(query @ distractor), "portrait_image": float(query @ vectors[0])}
            assert scores["matching_caption"] > scores["unrelated_caption"], scores
            unrelated_query = np.asarray(model.encode("vegetable soup on a table", prompt_name="SearchQuery", normalize_embeddings=True))
            scores["unrelated_query_portrait"] = float(unrelated_query @ vectors[0])
            assert scores["portrait_image"] > scores["unrelated_query_portrait"], scores
            report["embeddings"] = {"status": "passed", "revision": revision, "dimensions": vectors[0].size,
                "elapsed_sec": time.perf_counter() - started, "device": "cpu", "dtype": "float32", "retrieval_scores": scores,
                "vector_norms": [float(np.linalg.norm(v)) for v in vectors], "android_parity_tested": False, "accuracy_benchmark": False}
        except Exception as exc:
            report["embeddings"] = {"status": "failed", "error": f"{type(exc).__name__}: {exc}"}
    output = artifacts / ("model-smoke-" + ("faces" if args.faces else "embeddings") + ".json")
    output.write_text(json.dumps(report, indent=2, default=int), encoding="utf-8")
    print(json.dumps(report, indent=2, default=int))
    return 0 if report and all(v["status"] == "passed" for v in report.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
