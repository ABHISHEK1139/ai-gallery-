"""Compare Ollama vision thinking on/off, retaining answers and timing counters only."""
import argparse
import base64
import contextlib
import html
import json
import statistics
import shutil
import tempfile
import time
import urllib.request
from pathlib import Path

from ai_gallery_pc.engine import StageRunner
from ai_gallery_pc.stage_worker import ollama_call

ROOT = Path(__file__).resolve().parent.parent
PROMPT = ('Describe only visible actions, objects and setting. Frames are in time order. '
    'Do not infer names or who performs an action. Return JSON {"description":"...","uncertain":true}.')
SCHEMA = {"type": "object", "properties": {"description": {"type": "string"}, "uncertain": {"type": "boolean"}},
    "required": ["description", "uncertain"]}


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False), encoding="utf-8")


def measure(config, model, think, frames, token_limit):
    prompt = PROMPT + "\n" + "\n".join(f"Original timestamp: {frame['timestamp_sec']}" for frame in frames)
    body = {"model": model, "think": think, "stream": True, "keep_alive": -1, "format": SCHEMA,
        "options": {"temperature": 0, "seed": 42, "num_ctx": 4096, "num_predict": token_limit},
        "messages": [{"role": "user", "content": prompt,
            "images": [base64.b64encode(Path(frame["path"]).read_bytes()).decode() for frame in frames]}]}
    request = urllib.request.Request(config["caption_endpoint"].rstrip("/") + "/api/chat",
        data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    started = time.perf_counter()
    first_any, first_answer, thinking_chars, content, final = None, None, 0, [], {}
    try:
        with urllib.request.urlopen(request, timeout=240) as stream:
            for raw in stream:
                chunk = json.loads(raw)
                if chunk.get("error"):
                    raise RuntimeError(chunk["error"])
                message = chunk.get("message", {})
                reasoning, answer = message.get("thinking", ""), message.get("content", "")
                # Do not retain private reasoning text; count it only to verify the toggle.
                thinking_chars += len(reasoning)
                if (reasoning or answer) and first_any is None:
                    first_any = time.perf_counter() - started
                if answer:
                    if first_answer is None:
                        first_answer = time.perf_counter() - started
                    content.append(answer)
                if chunk.get("done"):
                    final = chunk
        text = "".join(content)
        try:
            parsed = json.loads(text)
            valid = isinstance(parsed.get("description"), str) and bool(parsed["description"].strip())
        except (ValueError, TypeError, AttributeError):
            parsed, valid = None, False
        complete = valid and bool(final) and final.get("done_reason") != "length"
        result = {"status": "passed" if complete else "incomplete", "answer": parsed, "raw_answer": text,
            "thinking_char_count": thinking_chars, "done_reason": final.get("done_reason"),
            "first_visible_token_sec": first_any, "first_answer_token_sec": first_answer,
            "metrics": {key: final.get(key) for key in ("total_duration", "load_duration", "prompt_eval_count",
                "prompt_eval_duration", "eval_count", "eval_duration")}}
    except Exception as exc:
        result = {"status": "failed", "error": str(exc), "thinking_char_count": thinking_chars,
            "first_visible_token_sec": first_any, "first_answer_token_sec": first_answer, "metrics": {}}
    result.update(model=model, thinking=think, elapsed_sec=round(time.perf_counter() - started, 4))
    return result


def summarize(destination, model_info, records, warmups, token_limit):
    review_path = destination / "quality-review.json"
    reviews = json.loads(review_path.read_text(encoding="utf-8")) if review_path.exists() else {}
    groups = []
    for model in model_info:
        for think in (False, True):
            entries = [item for item in records if item["model"] == model and item["thinking"] == think]
            if not entries:
                continue
            counts = sum(item["metrics"].get("eval_count") or 0 for item in entries)
            seconds = sum(item["metrics"].get("eval_duration") or 0 for item in entries) / 1e9
            group = {"model": model, "thinking": think, "requests": len(entries),
                "completed": sum(item["status"] == "passed" for item in entries),
                "mean_sec": round(statistics.mean(item["elapsed_sec"] for item in entries), 4),
                "median_sec": round(statistics.median(item["elapsed_sec"] for item in entries), 4),
                "mean_first_answer_sec": round(statistics.mean(item["first_answer_token_sec"] for item in entries if item["first_answer_token_sec"] is not None), 4) if any(item["first_answer_token_sec"] is not None for item in entries) else None,
                "generated_tokens": counts, "generation_tokens_per_sec": round(counts / seconds, 2) if seconds else None,
                "thinking_observed_requests": sum(item["thinking_char_count"] > 0 for item in entries)}
            for kind, prefix in (("photos", "image-"), ("video_windows", "video-")):
                subset = [item for item in entries if item["id"].startswith(prefix)]
                if subset:
                    group[kind] = {"requests": len(subset),
                        "mean_sec": round(statistics.mean(item["elapsed_sec"] for item in subset), 4),
                        "min_sec": min(item["elapsed_sec"] for item in subset),
                        "max_sec": max(item["elapsed_sec"] for item in subset)}
            groups.append(group)
    summary = {"model_info": model_info, "settings": {"context": 4096, "token_limit": token_limit,
        "temperature": 0, "seed": 42, "streaming": True, "order": "alternating off/on then on/off",
        "timing": "warm requests; model warm-up measured separately", "accuracy_benchmark": False},
        "warmups": warmups, "groups": groups, "manual_review": reviews}
    save(destination / "summary.json", summary)
    rows = "".join(f'<tr><td>{html.escape(g["model"])}</td><td>{g["thinking"]}</td><td>{g["completed"]}/{g["requests"]}</td><td>{g["mean_sec"]}</td><td>{g["mean_first_answer_sec"]}</td><td>{g["generation_tokens_per_sec"]}</td></tr>' for g in groups)
    cards = []
    for item in records:
        text = (item.get("answer") or {}).get("description") or item.get("error") or "No complete answer"
        source = ROOT / "test_artifacts/corpus20/previews" / (item["id"] + ".jpg")
        preview = ""
        if source.is_file():
            (destination / "previews").mkdir(exist_ok=True)
            shutil.copyfile(source, destination / "previews" / source.name)
            preview = f'<img style="float:right;width:180px;margin:10px" src="previews/{source.name}">'
        note = reviews.get(item["model"], {}).get(item["id"], "")
        cards.append(f'<article><h3>{html.escape(item["model"])} · {item["id"]} · thinking {item["thinking"]} · repetition {item["repeat"]}</h3>'
            f'{preview}<p>{item["status"]} · {item["elapsed_sec"]} s · first answer {item["first_answer_token_sec"]} s · reasoning characters {item["thinking_char_count"]}</p><p>{html.escape(text)}</p><p><strong>Visual review:</strong> {html.escape(note)}</p></article>')
    document = '<!doctype html><meta charset="utf-8"><title>Qwen thinking comparison</title><style>body{font:16px system-ui;max-width:1200px;margin:30px auto;background:#111827;color:#e5e7eb}td,th{padding:10px;border:1px solid #4b5563}article{padding:14px;border-bottom:1px solid #4b5563}table{border-collapse:collapse}</style><h1>Qwen thinking on/off</h1><p>Identical images, prompt, output schema and token budget. Warm model, two orders. Reasoning text is not retained. Completion checks do not establish accuracy.</p><table><tr><th>Model</th><th>Thinking</th><th>Completed</th><th>Mean total s</th><th>Mean first answer s</th><th>Generated tokens/s</th></tr>' + rows + '</table>' + ''.join(cards)
    (destination / "report.html").write_text(document, encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--models", nargs="+", default=["qwen3.5:0.8b", "qwen3.5:2b"])
    parser.add_argument("--ids", nargs="+", default=["image-01", "image-06", "image-09", "image-10", "video-01", "video-06"])
    parser.add_argument("--repeats", type=int, default=2)
    parser.add_argument("--token-limit", type=int, default=1024)
    args = parser.parse_args()
    config = {"caption_endpoint": "http://127.0.0.1:11434"}
    tags = {item["name"]: item for item in ollama_call(config, "/api/tags")["models"]}
    model_info = {model: tags[model] for model in args.models}
    items = json.loads((ROOT / "test_artifacts/corpus20/manifest.json").read_text(encoding="utf-8"))["items"]
    items = [item for item in items if item["id"] in args.ids]
    destination = ROOT / "test_artifacts/thinking-comparison" / str(time.time_ns())
    destination.mkdir(parents=True)
    print("Evidence: " + str(destination), flush=True)
    runner = StageRunner(str(ROOT / ".venv/Scripts/python.exe"), ROOT / "test_artifacts/models")
    records, warmups = [], []
    with contextlib.ExitStack() as resources:
        prepared = []
        with runner.stage_group("prepare"):
            for item in items:
                scratch = Path(resources.enter_context(tempfile.TemporaryDirectory(prefix="thinking_", dir=destination)))
                data = runner.run("prepare", {"file_path": item["path"], "media_type": item["media_type"]}, scratch)
                # Same six-frame clip window for both settings/models; full videos were tested separately.
                prepared.append((item, data["frames"][:6]))
        for model in args.models:
            ollama_call(config, "/api/generate", {"model": model, "keep_alive": 0})
            try:
                warmup = measure(config, model, False, prepared[0][1], args.token_limit)
                warmup["residency"] = ollama_call(config, "/api/ps")
                warmups.append(warmup)
                save(destination / (model.replace(":", "-") + "-warmup.json"), warmup)
                for repeat in range(args.repeats):
                    for item, frames in prepared:
                        for think in ((False, True) if repeat % 2 == 0 else (True, False)):
                            result = measure(config, model, think, frames, args.token_limit)
                            result.update(id=item["id"], repeat=repeat + 1,
                                timestamps=[frame["timestamp_sec"] for frame in frames])
                            records.append(result)
                            save(destination / f'{model.replace(":", "-")}-{item["id"]}-{think}-{repeat + 1}.json', result)
                            print(json.dumps({key: result[key] for key in ("model", "id", "thinking", "repeat", "status", "elapsed_sec", "thinking_char_count")}), flush=True)
                summarize(destination, model_info, records, warmups, args.token_limit)
            finally:
                ollama_call(config, "/api/generate", {"model": model, "keep_alive": 0})
    summary = summarize(destination, model_info, records, warmups, args.token_limit)
    save(destination.parent / "latest.json", {"directory": str(destination)})
    print(json.dumps(summary), flush=True)


if __name__ == "__main__":
    main()
