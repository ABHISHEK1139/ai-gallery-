"""Download labeled OCR samples and compare Qwen sizes with thinking off/on.

Explicit opt-in benchmark; keeps downloaded data and individual answers in ignored
test_artifacts. Never sends reference transcriptions to a model or stores reasoning.
"""
import argparse
import base64
from collections import Counter
import concurrent.futures
import hashlib
import html
import io
import json
import platform
import statistics
import subprocess
import time
import unicodedata
import urllib.parse
import urllib.request
from pathlib import Path

from PIL import Image, ImageOps

ROOT = Path(__file__).resolve().parent.parent
DEST = ROOT / "test_artifacts/qwen-ocr"
DATASETS = [
    ("receipts", "jsdnrs/ICDAR2019-SROIE", "bffe40c26759f3376ec2b3ae9031dbba54cd587c", "test", 4),
    ("forms", "nielsr/funsd", "7e7eeeedd84ce86540eb83cbbf7c75a3fcc7c7a5", "test", 4),
    ("scene_word_crops", "Berzerker/iiit5k_ocr_dataset", "47516ea3ebf502ac01bc7f7dde8dc25aa3b124eb", "train", 4),
    ("hindi_pages", "damerajee/hindi-ocr", "4738974cffd405dfe7517bd51f5f89226587fc17", "train", 2),
    ("hindi_headlines", "UlrickBL/hindi_ocr_clean_rl", "63a919379c0a7c939cddfcf3b2317b0b9c9e0937", "train", 2),
]
PROMPT = (
    "Describe the image in one short factual sentence and transcribe ALL visible text. "
    "Copy text literally in its original language and script, in natural reading order. "
    "Include small print, numbers and punctuation. Separate lines with newline characters. "
    "Do not translate, summarize, correct spelling, complete missing words, or invent text. "
    "If some text is unreadable, transcribe only what you can actually read and set text_status to partial. "
    "If there is no visible text, return an empty visible_text and text_status none. "
    'Return JSON with caption (string), visible_text (string), and text_status (readable, partial, or none).'
)
SCHEMA = {"type": "object", "properties": {"caption": {"type": "string"},
    "visible_text": {"type": "string"}, "text_status": {"type": "string", "enum": ["readable", "partial", "none"]}},
    "required": ["caption", "visible_text", "text_status"], "additionalProperties": False}


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")
    temporary.replace(path)


def request(url, body=None, timeout=120):
    req = urllib.request.Request(url, data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", "User-Agent": "AI-Gallery-local-OCR-benchmark/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as response:
        return response.read()


def api(route, body=None):
    return json.loads(request("http://127.0.0.1:11434" + route, body))


def reading_order(words, boxes):
    """Group approximate horizontal lines; official FUNSD labels are entity ordered."""
    lines = []
    for word, box in sorted(zip(words, boxes), key=lambda pair: ((pair[1][1] + pair[1][3]) / 2, pair[1][0])):
        cy, height = (box[1] + box[3]) / 2, max(1, box[3] - box[1])
        line = next((line for line in reversed(lines) if abs(line["cy"] - cy) <= .45 * min(line["height"], height)), None)
        if line is None:
            line = {"cy": cy, "height": height, "entries": []}
            lines.append(line)
        line["entries"].append((box[0], word))
    return "\n".join(" ".join(word for _, word in sorted(line["entries"])) for line in lines)


def download_dataset(spec, max_side):
    category, dataset, revision, split, count = spec
    metadata = json.loads(request("https://huggingface.co/api/datasets/" + dataset))
    # Cache responses are verified against the exact revision below, not just HEAD.
    query = urllib.parse.urlencode({"dataset": dataset, "config": "default", "split": split, "offset": 0, "length": count})
    rows_url = "https://datasets-server.huggingface.co/rows?" + query
    data = json.loads(request(rows_url))
    if len(data["rows"]) != count:
        raise RuntimeError("Incomplete dataset rows: " + dataset)
    items = []
    for entry in data["rows"]:
        row = entry["row"]
        image = row["image"]
        if f"/--/{revision}/--/" not in image["src"]:
            raise RuntimeError(f"Dataset revision changed: {dataset}; expected {revision}; current {metadata['sha']}")
        identifier = f"{category}-{entry['row_idx']:02d}"
        raw = request(image["src"])
        original = DEST / "corpus/originals" / (identifier + ".image")
        original.parent.mkdir(parents=True, exist_ok=True)
        original.write_bytes(raw)
        picture = ImageOps.exif_transpose(Image.open(io.BytesIO(raw))).convert("RGB")
        original_size = list(picture.size)
        picture.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)
        path = DEST / "corpus/images" / (identifier + ".png")
        path.parent.mkdir(parents=True, exist_ok=True)
        picture.save(path)
        if "words" in row:
            reference = reading_order(row["words"], row["bboxes"])
        elif "output_json_dumpsed" in row:
            reference = json.loads(row["output_json_dumpsed"])
            if not isinstance(reference, str):
                raise TypeError("Expected single scene word string")
        else:
            reference = row["text"]
        items.append({"id": identifier, "category": category, "dataset": dataset, "revision": revision,
            "split": split, "row": entry["row_idx"], "source": rows_url,
            "license": metadata.get("cardData", {}).get("license", "not declared by mirror"),
            "original_size": original_size, "input_size": list(picture.size),
            "sha256_original": hashlib.sha256(raw).hexdigest(),
            "sha256_input": hashlib.sha256(path.read_bytes()).hexdigest(),
            "path": str(path.relative_to(DEST)), "reference": reference,
            "official_words": row.get("words"), "official_boxes": row.get("bboxes")})
    return items


def prepare(max_side):
    manifest_path = DEST / "corpus/manifest.json"
    if manifest_path.exists():
        data = json.loads(manifest_path.read_text(encoding="utf-8"))
        if data["max_side"] != max_side:
            raise ValueError("Existing corpus uses a different input size")
        for item in data["items"]:
            assert hashlib.sha256((DEST / item["path"]).read_bytes()).hexdigest() == item["sha256_input"]
        return data
    items = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        for result in pool.map(lambda spec: download_dataset(spec, max_side), DATASETS):
            items.extend(result)
    for name in ("chelsea.png", "coffee.png"):
        url = "https://raw.githubusercontent.com/imageio/imageio-binaries/f8f64710ea88e7e4a352c0f7d8c0deac9f5fd685/images/" + name
        raw = request(url)
        picture = Image.open(io.BytesIO(raw)).convert("RGB")
        original_size = list(picture.size)
        picture.thumbnail((max_side, max_side), Image.Resampling.LANCZOS)
        path = DEST / "corpus/images" / name
        picture.save(path)
        items.append({"id": "no_text-" + path.stem, "category": "no_text", "source": url,
            "path": str(path.relative_to(DEST)), "reference": "", "original_size": original_size,
            "input_size": list(picture.size), "sha256_original": hashlib.sha256(raw).hexdigest(),
            "sha256_input": hashlib.sha256(path.read_bytes()).hexdigest()})
    manifest = {"max_side": max_side, "selection": "first N rows per source; no outcome-based selection",
        "items": items, "created_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    save(manifest_path, manifest)
    return manifest


def normalized(text):
    return " ".join(unicodedata.normalize("NFC", text).casefold().split())


def words(text):
    # Preserve Devanagari combining marks; Python's \w would split them.
    return "".join(char if unicodedata.category(char)[0] in "LNM" else " " for char in normalized(text)).split()


def edit_distance(a, b):
    if len(a) < len(b):
        a, b = b, a
    previous = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        current = [i]
        for j, cb in enumerate(b, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (ca != cb)))
        previous = current
    return previous[-1]


def score(reference, prediction):
    ref, pred = normalized(reference), normalized(prediction)
    rw, pw = Counter(words(ref)), Counter(words(pred))
    matches = sum((rw & pw).values())
    p = matches / sum(pw.values()) if pw else float(not rw)
    r = matches / sum(rw.values()) if rw else float(not pw)
    edits = edit_distance(ref, pred)
    return {"reference_chars": len(ref), "predicted_chars": len(pred), "char_edits": edits,
        "cer": edits / len(ref) if ref else None, "exact": ref == pred,
        "reference_words": sum(rw.values()), "predicted_words": sum(pw.values()), "matched_words": matches,
        "word_precision": p, "word_recall": r, "word_f1": 2*p*r/(p+r) if p+r else 0,
        "missing_words": list((rw-pw).elements()), "extra_words": list((pw-rw).elements())}


def measure(model, think, item, token_limit, context):
    body = {"model": model, "think": think, "stream": True, "keep_alive": -1, "format": SCHEMA,
        "options": {"temperature": 0, "seed": 42, "num_ctx": context, "num_predict": token_limit},
        "messages": [{"role": "user", "content": PROMPT,
            "images": [base64.b64encode((DEST / item["path"]).read_bytes()).decode()]}]}
    req = urllib.request.Request("http://127.0.0.1:11434/api/chat", data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json"})
    started = time.perf_counter()
    first_any, first_answer, thinking_chars, content, final = None, None, 0, [], {}
    error = None
    try:
        with urllib.request.urlopen(req, timeout=300) as stream:
            for raw in stream:
                chunk = json.loads(raw)
                if chunk.get("error"):
                    raise RuntimeError(chunk["error"])
                message = chunk.get("message", {})
                # Discard reasoning immediately. Retain only counters and final answer.
                thinking_chars += len(message.get("thinking", ""))
                answer = message.get("content", "")
                now = time.perf_counter() - started
                if first_any is None and (message.get("thinking") or answer):
                    first_any = now
                if answer:
                    if first_answer is None:
                        first_answer = now
                    content.append(answer)
                if chunk.get("done"):
                    final = chunk
    except Exception as exc:
        error = str(exc)
    elapsed = time.perf_counter() - started
    text = "".join(content)
    try:
        parsed = json.loads(text)
        valid = isinstance(parsed.get("caption"), str) and isinstance(parsed.get("visible_text"), str) and parsed.get("text_status") in ("readable", "partial", "none")
    except (ValueError, TypeError, AttributeError):
        parsed, valid = None, False
    complete = valid and bool(final) and final.get("done_reason") != "length" and not error
    prediction = parsed["visible_text"] if valid else ""
    return {"id": item["id"], "category": item["category"], "model": model, "thinking": think,
        "elapsed_sec": elapsed, "status": "passed" if complete else "incomplete", "error": error,
        "answer": parsed, "raw_answer": text, "thinking_char_count": thinking_chars,
        "first_token_sec": first_any, "first_answer_sec": first_answer,
        "done_reason": final.get("done_reason"), "valid_json": valid,
        "metrics": {key: final.get(key) for key in ("total_duration", "load_duration", "prompt_eval_count", "prompt_eval_duration", "eval_count", "eval_duration")},
        "score": score(item["reference"], prediction)}


def aggregate(entries):
    text_entries = [e for e in entries if e["score"]["reference_chars"]]
    controls = [e for e in entries if not e["score"]["reference_chars"]]
    chars = sum(e["score"]["reference_chars"] for e in text_entries)
    edits = sum(e["score"]["char_edits"] for e in text_entries)
    rw = sum(e["score"]["reference_words"] for e in text_entries)
    pw = sum(e["score"]["predicted_words"] for e in text_entries)
    matched = sum(e["score"]["matched_words"] for e in text_entries)
    p, r = matched / pw if pw else 0, matched / rw if rw else 0
    return {"requests": len(entries), "completed": sum(e["status"] == "passed" for e in entries),
        "total_sec": sum(e["elapsed_sec"] for e in entries), "mean_sec": statistics.mean(e["elapsed_sec"] for e in entries),
        "median_sec": statistics.median(e["elapsed_sec"] for e in entries),
        "p95_sec": sorted(e["elapsed_sec"] for e in entries)[max(0, int(.95 * len(entries) + .999) - 1)],
        "cer": edits/chars if chars else None, "word_precision": p, "word_recall": r,
        "word_f1": 2*p*r/(p+r) if p+r else 0,
        "macro_word_f1": statistics.mean(e["score"]["word_f1"] for e in text_entries) if text_entries else None,
        "matched_words_per_sec": matched / sum(e["elapsed_sec"] for e in text_entries) if text_entries else None,
        "exact_text_images": sum(e["score"]["exact"] for e in text_entries), "text_images": len(text_entries),
        "correct_empty_controls": sum(e["status"] == "passed" and e["score"]["exact"] for e in controls), "controls": len(controls),
        "thinking_observed": sum(e["thinking_char_count"] > 0 for e in entries),
        "token_limit_hits": sum(e["done_reason"] == "length" for e in entries),
        "total_generated_tokens": sum(e["metrics"].get("eval_count") or 0 for e in entries)}


def summarize(directory, records, metadata, manifest, warmups):
    groups = []
    for model in metadata["models"]:
        for think in (False, True):
            entries = [e for e in records if e["model"] == model and e["thinking"] == think]
            if entries:
                groups.append({"model": model, "thinking": think, **aggregate(entries), "categories": {
                    category: aggregate([e for e in entries if e["category"] == category])
                    for category in dict.fromkeys(e["category"] for e in entries)}})
    summary = {"metadata": metadata, "warmups": warmups, "groups": groups,
        "sample_count": len(manifest["items"]), "record_count": len(records)}
    save(directory / "summary.json", summary)
    header = "| Model | Thinking | Complete | Total s | Mean s/image | Word precision | Word recall | Word F1 | CER | Correct words/s |\n|---|---|---:|---:|---:|---:|---:|---:|---:|---:|\n"
    rows = [f'| {g["model"]} | {"on" if g["thinking"] else "off"} | {g["completed"]}/{g["requests"]} | {g["total_sec"]:.2f} | {g["mean_sec"]:.2f} | {g["word_precision"]:.1%} | {g["word_recall"]:.1%} | {g["word_f1"]:.1%} | {g["cer"]:.1%} | {g["matched_words_per_sec"]:.2f} |' for g in groups]
    methodology = (
        "Each model receives the identical prepared image and joint caption/transcription prompt, "
        "temperature 0, seed 42, JSON schema, and token/context limits. Model warmup is excluded. "
        "Thinking order alternates per image and reverses on pass two. GPU requests are serial. "
        "References never enter the prompt. Reasoning is discarded; only its character count is retained.\n\n"
        "CER is character edit distance / reference characters after NFC normalization, case folding, "
        "and whitespace collapse (lower is better; can exceed 100%). Word precision/recall/F1 use "
        "case-insensitive alphanumeric Unicode tokens with combining marks preserved and multiset matching, "
        "so they tolerate different reading order but penalize missing, substituted, and repeated words. "
        "Correct words/s means matched reference tokens per extraction second, not energy efficiency. "
        "All failed requests stay in denominators; unparseable output scores as empty. "
        "No-text controls are scored separately from text accuracy.\n\n"
        "This is a small convenience sample, not a population accuracy estimate. Receipts/forms use "
        "official word annotations with approximate spatial reading order; labels and reading order can "
        "be imperfect. Hindi mirror labels have not been independently re-annotated. Scene samples are "
        "word crops, not full street scenes. Caption quality, text boxes, video performance, thermal stability, "
        "and energy consumption are not scored. Current production captions use a 768-pixel cap; this "
        "benchmark uses the configured larger cap to evaluate text extraction, so its timings cannot be "
        "subtracted directly from historical OCR pipeline timings.\n"
    )
    doc = "# Qwen caption + visible-text benchmark\n\n" + header + "\n".join(rows) + "\n\n" + methodology
    doc += "\n## Categories\n\n| Model | Thinking | Category | Mean s | Word F1 | CER |\n|---|---|---|---:|---:|---:|\n"
    for g in groups:
        for category, metrics in g["categories"].items():
            cer = f'{metrics["cer"]:.1%}' if metrics["cer"] is not None else "n/a"
            doc += f'| {g["model"]} | {g["thinking"]} | {category} | {metrics["mean_sec"]:.2f} | {metrics["word_f1"]:.1%} | {cer} |\n'
    doc += "\n## Sources\n\n" + "\n".join(f'- {category}: https://huggingface.co/datasets/{dataset}/tree/{revision} ({split}, first {count} rows)' for category, dataset, revision, split, count in DATASETS)
    (directory / "report.md").write_text(doc + "\n", encoding="utf-8")
    cards = []
    for item in manifest["items"]:
        answers = []
        for entry in records:
            if entry["id"] != item["id"]:
                continue
            answer = entry.get("answer") or {}
            answers.append(f'<details><summary>{html.escape(entry["model"])} · thinking {entry["thinking"]} · pass {entry["repeat"]} · {entry["elapsed_sec"]:.2f}s · word F1 {entry["score"]["word_f1"]:.1%} · {entry["status"]}</summary><p>{html.escape(answer.get("caption", ""))}</p><pre>{html.escape(answer.get("visible_text", entry.get("error") or entry["raw_answer"]))}</pre></details>')
        cards.append(f'<article><h2>{html.escape(item["id"])}</h2><img loading="lazy" src="../{html.escape(item["path"])}"><details><summary>Reference transcription</summary><pre>{html.escape(item["reference"])}</pre></details>{"".join(answers)}</article>')
    table = '<table><tr><th>Model</th><th>Thinking</th><th>Mean seconds</th><th>Word F1</th><th>CER</th></tr>' + ''.join(f'<tr><td>{g["model"]}</td><td>{g["thinking"]}</td><td>{g["mean_sec"]:.2f}</td><td>{g["word_f1"]:.1%}</td><td>{g["cer"]:.1%}</td></tr>' for g in groups) + '</table>'
    document = '<!doctype html><meta charset="utf-8"><title>Qwen OCR benchmark</title><style>body{font:16px system-ui;max-width:1200px;margin:30px auto;background:#111827;color:#e5e7eb;padding:15px}td,th{padding:10px;border:1px solid #4b5563}table{border-collapse:collapse}article{padding:16px 0;border-bottom:1px solid #4b5563}img{max-width:100%;max-height:480px}pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#1f2937;padding:16px}details{margin:12px 0}summary{cursor:pointer}</style><h1>Qwen caption + text extraction</h1>' + table + '<p>' + html.escape(methodology).replace('\n\n', '</p><p>') + '</p>' + ''.join(cards)
    (directory / "report.html").write_text(document, encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--models", nargs="+", default=["qwen3.5:0.8b", "qwen3.5:2b"])
    parser.add_argument("--repeats", type=int, default=2)
    parser.add_argument("--max-side", type=int, default=1536)
    parser.add_argument("--token-limit", type=int, default=4096)
    parser.add_argument("--context", type=int, default=8192)
    parser.add_argument("--ids", nargs="+")
    args = parser.parse_args()
    manifest = prepare(args.max_side)
    if args.ids:
        manifest = {**manifest, "items": [i for i in manifest["items"] if i["id"] in args.ids]}
    if args.prepare_only:
        print(json.dumps({"samples": len(manifest["items"]), "manifest": str(DEST / "corpus/manifest.json")}))
        return
    directory = DEST / time.strftime("run-%Y%m%d-%H%M%S")
    directory.mkdir(parents=True)
    tags = {item["name"]: item for item in api("/api/tags")["models"]}
    try:
        gpu = subprocess.check_output(["nvidia-smi", "--query-gpu=name,memory.total,driver_version", "--format=csv,noheader"], text=True).strip()
    except (OSError, subprocess.CalledProcessError):
        gpu = "not available"
    metadata = {"models": {model: tags[model] for model in args.models}, "runtime": api("/api/version"),
        "platform": platform.platform(), "gpu": gpu, "max_side": args.max_side,
        "context": args.context, "token_limit": args.token_limit, "repeats": args.repeats,
        "temperature": 0, "seed": 42, "prompt": PROMPT, "schema": SCHEMA,
        "order": "model grouped; alternating off/on per image, reversed on second pass",
        "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    save(directory / "metadata.json", metadata)
    save(directory / "manifest.json", manifest)
    save(DEST / "latest.json", {"directory": str(directory)})
    print("Evidence: " + str(directory), flush=True)
    records, warmups = [], []
    for resident in api("/api/ps")["models"]:
        api("/api/generate", {"model": resident["name"], "keep_alive": 0})
    for model in args.models:
        try:
            warmup = measure(model, False, manifest["items"][-1], args.token_limit, args.context)
            warmup["residency"] = api("/api/ps")
            warmups.append(warmup)
            save(directory / (model.replace(":", "-") + "-warmup.json"), warmup)
            print(json.dumps({"model": model, "warmup_sec": warmup["elapsed_sec"], "status": warmup["status"]}), flush=True)
            for repeat in range(args.repeats):
                for index, item in enumerate(manifest["items"]):
                    order = (False, True) if (index + repeat) % 2 == 0 else (True, False)
                    for think in order:
                        result = measure(model, think, item, args.token_limit, args.context)
                        result["repeat"] = repeat + 1
                        records.append(result)
                        save(directory / f'{model.replace(":", "-")}-{item["id"]}-{think}-{repeat + 1}.json', result)
                        save(directory / "records.json", records)
                        print(json.dumps({k: result[k] for k in ("model", "id", "thinking", "repeat", "elapsed_sec", "status", "thinking_char_count", "done_reason")}), flush=True)
            summarize(directory, records, metadata, manifest, warmups)
        finally:
            api("/api/generate", {"model": model, "keep_alive": 0})
    summary = summarize(directory, records, metadata, manifest, warmups)
    print(json.dumps(summary["groups"]), flush=True)


if __name__ == "__main__":
    main()
