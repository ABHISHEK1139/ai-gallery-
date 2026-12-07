"""Download pinned runtime/model assets and retain byte counts and SHA-256 evidence."""
import argparse
import concurrent.futures
import hashlib
import json
import time
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).parent.parent / "test_artifacts"
PINS = {
    "qwen": ("unsloth/Qwen3.5-2B-GGUF", "f6d5376be1edb4d416d56da11e5397a961aca8ae"),
    "embedding": ("google/embeddinggemma-2", "f9972ac22e696a105c482202646979e33e4b5a1e"),
    "speech": ("dropbox-dash/faster-whisper-large-v3-turbo", "0a363e9161cbc7ed1431c9597a8ceaf0c4f78fcf"),
    "ocr-det": ("PaddlePaddle/PP-OCRv5_server_det", "ca867c897ecbca8873081573a802ad70d499cb94"),
    "ocr-en": ("PaddlePaddle/en_PP-OCRv5_mobile_rec", "267c36e24c331595590fe7bd72bde2436fd286f2"),
    "ocr-hi": ("PaddlePaddle/devanagari_PP-OCRv5_mobile_rec", "99dcce6d196bd4aaf268c7a5c72c3cc9f3ea4932"),
}


def fetch_file(url, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    start = time.perf_counter()
    if not target.exists():
        temporary = target.with_suffix(target.suffix + ".partial")
        with urllib.request.urlopen(url, timeout=180) as response, temporary.open("wb") as output:
            count = 0
            while chunk := response.read(1024 * 1024):
                output.write(chunk)
                count += len(chunk)
            expected = response.headers.get("Content-Length")
            if expected and count != int(expected):
                raise IOError(f"Incomplete download: {target.name}")
        temporary.replace(target)
    digest = hashlib.sha256()
    with target.open("rb") as source:
        while chunk := source.read(8 * 1024 * 1024):
            digest.update(chunk)
    result = {"path": str(target.resolve()), "url": url, "bytes": target.stat().st_size,
        "sha256": digest.hexdigest(), "elapsed_sec": round(time.perf_counter() - start, 2)}
    print(json.dumps(result), flush=True)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("targets", nargs="+", choices=[*PINS, "runtime"])
    args = parser.parse_args()
    jobs = []
    for name in args.targets:
        if name == "runtime":
            for asset in ("llama-b13043-bin-win-cpu-x64.zip", "llama-b13043-bin-win-cuda-12.4-x64.zip", "cudart-llama-bin-win-cuda-12.4-x64.zip"):
                jobs.append((f"https://github.com/ggml-org/llama.cpp/releases/download/b13043/{asset}", ROOT / "runtime" / asset))
            continue
        repo, revision = PINS[name]
        if name == "qwen":
            files = ["Qwen3.5-2B-Q4_K_M.gguf", "mmproj-F16.gguf"]
        else:
            with urllib.request.urlopen(f"https://huggingface.co/api/models/{repo}/revision/{revision}", timeout=60) as response:
                files = [f["rfilename"] for f in json.load(response)["siblings"] if f["rfilename"] != ".gitattributes"]
        jobs.extend((f"https://huggingface.co/{repo}/resolve/{revision}/{file}", ROOT / "models" / name / file) for file in files)
    results, errors = [], []
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        futures = {pool.submit(fetch_file, *job): job for job in jobs}
        for future in concurrent.futures.as_completed(futures):
            try:
                results.append(future.result())
            except Exception as exc:
                errors.append({"url": futures[future][0], "error": str(exc)})
                print(json.dumps(errors[-1]), flush=True)
    if "runtime" in args.targets:
        for result in results:
            archive = Path(result["path"])
            if archive.suffix != ".zip":
                continue
            with zipfile.ZipFile(archive) as package:
                package.extractall(ROOT / "runtime" / ("cpu" if "cpu-x64" in archive.name else "cuda"))
    ROOT.mkdir(exist_ok=True)
    (ROOT / ("downloads-" + "-".join(args.targets) + ".json")).write_text(json.dumps({"files": results, "errors": errors}, indent=2), encoding="utf-8")
    return bool(errors)


if __name__ == "__main__":
    raise SystemExit(main())
