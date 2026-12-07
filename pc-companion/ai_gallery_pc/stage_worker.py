"""Isolated model worker; a stage-group owner may reuse weights across requests."""
import contextlib
import base64
import hashlib
import json
import math
import os
import shutil
import subprocess
import sys
import urllib.request
from pathlib import Path

_MODELS = {}
_RESOURCES = None


def loaded(key, factory):
    if key not in _MODELS:
        _MODELS[key] = factory()
    return _MODELS[key]


def frame_digest(frame):
    # Exact encoded-frame reuse only: perceptual similarity can hide small faces or text.
    return hashlib.sha256(Path(frame["path"]).read_bytes()).hexdigest()

# The worker is also launched as a disposable script in separate model environments.
if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent))


class Unavailable(RuntimeError):
    pass


def ffmpeg_executable():
    executable = shutil.which("ffmpeg")
    if not executable:
        try:
            import imageio_ffmpeg
            executable = imageio_ffmpeg.get_ffmpeg_exe()
        except ImportError as exc:
            raise Unavailable("Install the Media preparation pack (FFmpeg)") from exc
    return executable


def prepare(req):
    from ai_gallery_pc.video_segments import map_prepared
    return map_prepared(_prepare(req), req.get("metadata", {}))


def _prepare(req):
    from PIL import Image, ImageOps
    scratch, path = Path(req["scratch"]), Path(req["file_path"])
    if req["media_type"] == "image":
        with Image.open(path) as source:
            image = ImageOps.exif_transpose(source).convert("RGB")
            original_size = image.size
            image.thumbnail((768, 768))
            target = scratch / "photo.jpg"
            image.save(target, quality=92)
        return {"frames": [{"path": str(target), "timestamp_sec": None, "shot_id": 0}],
            "width": original_size[0], "height": original_size[1], "orientation": 0,
            "coordinate_space": "display_oriented_normalized", "duration_sec": 0}
    import cv2
    from scenedetect import detect, AdaptiveDetector
    # PySceneDetect decodes the original timeline; no constant-fps proxy conversion is performed.
    scenes = detect(str(path), AdaptiveDetector(), show_progress=False)
    cuts = sorted({round(s[0].get_seconds(), 6) for s in scenes})
    cap = cv2.VideoCapture(str(path))
    if not cap.isOpened():
        raise RuntimeError("Cannot decode video")
    frame_width, frame_height = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)), int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    class TimestampError(RuntimeError):
        pass
    def opencv_frames():
        try:
            while True:
                ok, frame = cap.read()
                if not ok:
                    break
                yield frame, float(cap.get(cv2.CAP_PROP_POS_MSEC)) / 1000
        finally:
            cap.release()
    def sample(decoded):
        frames = []
        next_sample, shot, last_time, index, last = 0.0, 0, -1.0, 0, None
        scratch_bytes = 0
        try:
            for frame, timestamp in decoded:
                if not math.isfinite(timestamp) or timestamp < last_time:
                    raise TimestampError("Decoder returned nonmonotonic presentation timestamps")
                last_time = timestamp
                old_shot = shot
                while shot + 1 < len(cuts) and timestamp >= cuts[shot + 1]:
                    shot += 1
                last = (frame, timestamp, shot)
                if timestamp + 1e-6 >= next_sample or shot != old_shot:
                    target = scratch / f"frame_{index:07d}.jpg"
                    cv2.imwrite(str(target), resize(frame, 768))
                    scratch_bytes += target.stat().st_size
                    frames.append({"path": str(target), "timestamp_sec": round(timestamp, 6), "shot_id": shot})
                    index += 1
                    next_sample = timestamp + 0.5
                    if scratch_bytes > 512 * 1024 * 1024:
                        raise RuntimeError("Video scratch budget exceeded (512 MiB); split this clip")
            if last is None:
                raise RuntimeError("Video has no decoded frames")
            frame, duration, shot = last
            if duration > frames[-1]["timestamp_sec"] + 0.05:
                target = scratch / f"frame_{index:07d}.jpg"
                cv2.imwrite(str(target), resize(frame, 768))
                frames.append({"path": str(target), "timestamp_sec": round(duration, 6), "shot_id": shot})
            return frames, duration
        finally:
            decoded.close()
    timestamp_source = "decoder_presentation_time"
    if req.get("metadata", {}).get("input_kind") == "original_segment":
        # Container remuxing can introduce a local start offset. Normalize actual
        # presentation times before mapping to the explicit source timeline.
        import av
        def segment_frames():
            with av.open(str(path)) as container:
                origin = None
                for frame in container.decode(video=0):
                    if frame.pts is None or frame.is_corrupt:
                        raise RuntimeError("Segment has corrupt frames or missing presentation timestamps")
                    timestamp = float(frame.pts * frame.time_base)
                    origin = timestamp if origin is None else origin
                    yield frame.to_ndarray(format="bgr24"), timestamp - origin
        cap.release()
        frames, duration = sample(segment_frames())
        return {"frames": frames, "duration_sec": duration, "width": frame_width, "height": frame_height,
            "orientation": 0, "coordinate_space": "display_oriented_normalized", "scene_cuts_sec": cuts,
            "sampling_interval_sec": 0.5, "timestamp_source": "segment_relative_presentation_time"}
    try:
        frames, duration = sample(opencv_frames())
    except TimestampError:
        # Legacy AVI/OpenCV combinations sometimes report 0 for the final frame.
        # Recover via FFmpeg best-effort PTS, never frame_number / assumed_fps.
        from ai_gallery_pc.media_decode import ffmpeg_frames
        for target in scratch.glob("frame_*.jpg"):
            target.unlink()
        frames, duration = sample(ffmpeg_frames(path, scratch, ffmpeg_executable(), frame_width, frame_height))
        timestamp_source = "ffmpeg_best_effort_presentation_time"
    return {"frames": frames, "duration_sec": duration, "width": frame_width, "height": frame_height,
        "orientation": 0, "coordinate_space": "display_oriented_normalized", "scene_cuts_sec": cuts,
        "sampling_interval_sec": 0.5, "timestamp_source": timestamp_source}


def resize(frame, longest):
    import cv2
    height, width = frame.shape[:2]
    scale = min(1, longest / max(height, width))
    return cv2.resize(frame, (max(1, round(width * scale)), max(1, round(height * scale))))


def faces(req):
    import cv2
    import numpy as np
    from ai_gallery_pc.face_onnx import AntelopeFaces
    model_dir = Path(req["models_dir"]) / "models" / "antelopev2"
    if not model_dir.exists() or len(list(model_dir.glob("*.onnx"))) < 2:
        raise Unavailable("Place licensed antelopev2 ONNX weights in models/models/antelopev2; weights are not bundled")
    # Restrict modules to detection + recognition. CPU avoids competing CUDA runtimes on 4 GB hardware.
    analyzer = loaded(("faces", str(model_dir)), lambda: AntelopeFaces(model_dir))
    observations = []
    exact_frames = {}
    previous, previous_shot, next_track = [], None, 0
    from ai_gallery_pc.store import iou, similarity, unit
    for frame in req["prepared"]["frames"]:
        image = cv2.imread(frame["path"])
        height, width = image.shape[:2]
        digest = frame_digest(frame)
        if digest not in exact_frames:
            exact_frames[digest] = analyzer.get(image)
        detections = exact_frames[digest]
        current, used = [], set()
        if frame["shot_id"] != previous_shot:
            previous = []
        for face in detections:
            x1, y1, x2, y2 = [float(v) for v in face.bbox]
            if min(x2 - x1, y2 - y1) < 40:
                continue
            vector = unit(face.normed_embedding.tolist())
            box = [max(0, min(1, v)) for v in (x1 / width, y1 / height, x2 / width, y2 / height)]
            # Conservative association: require both spatial and signature evidence and a unique candidate.
            # This deliberately does not claim to be ByteTrack; crossings create new tracks when ambiguous.
            candidates = [p for p in previous if p["track_id"] not in used and iou(box, p["bbox_norm"]) >= 0.3 and similarity(vector, p["signature"]) >= 0.65]
            if len(candidates) == 1:
                track = candidates[0]["track_id"]
            else:
                next_track += 1
                track = next_track
            used.add(track)
            obs = {"bbox_norm": box, "timestamp_sec": frame["timestamp_sec"], "shot_id": frame["shot_id"],
                "track_id": track, "orientation": 0, "quality": round(float(face.det_score), 5), "signature": vector}
            observations.append(obs)
            current.append(obs)
        previous, previous_shot = current, frame["shot_id"]
    return {"observations": observations, "model": "insightface-antelopev2", "tracking": "spatial-and-signature-v1"}


def caption_windows(frames):
    if not frames:
        return []
    if frames[0]["timestamp_sec"] is None:
        return [frames]
    shots = {}
    for frame in frames:
        shots.setdefault(frame["shot_id"], []).append(frame)
    windows = []
    for shot_frames in shots.values():
        # Six frames span 2.5 sec at the sampling floor; overlap two frames.
        for start in range(0, len(shot_frames), 4):
            windows.append(shot_frames[start:start + 6])
            if start + 6 >= len(shot_frames):
                break
    return windows


def captions(req):
    config = req.get("config", {})
    if config.get("caption_backend") == "ollama":
        if _RESOURCES is not None:
            loaded(("ollama-session", config.get("caption_model")), lambda: _RESOURCES.enter_context(ollama_session(config)))
            return _caption_requests(req)
        with ollama_session(config):
            return _caption_requests(req)
    local_weights = Path(req.get("models_dir", ".")) / "qwen/Qwen3.5-2B-Q4_K_M.gguf"
    if config.get("caption_managed", local_weights.is_file() and "caption_endpoint" not in config):
        from ai_gallery_pc.qwen_runtime import managed_qwen
        if _RESOURCES is not None:
            endpoint = loaded(("captions", str(req["models_dir"])),
                lambda: _RESOURCES.enter_context(managed_qwen(req["models_dir"], Path(req["scratch"]), config)))
            return _caption_requests({**req, "config": {**config, "caption_endpoint": endpoint}})
        with managed_qwen(req["models_dir"], req["scratch"], config) as endpoint:
            return _caption_requests({**req, "config": {**config, "caption_endpoint": endpoint}})
    return _caption_requests(req)


def ollama_call(config, route, body=None):
    import urllib.parse
    endpoint = config.get("caption_endpoint", "http://127.0.0.1:11434")
    parsed = urllib.parse.urlparse(endpoint)
    if parsed.hostname not in ("localhost", "127.0.0.1", "::1") or parsed.scheme != "http" or parsed.path not in ("", "/"):
        raise ValueError("Ollama endpoint must be a local HTTP base URL")
    request = urllib.request.Request(endpoint.rstrip("/") + route,
        data=json.dumps(body).encode() if body is not None else None, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=180) as response:
        return json.load(response)


@contextlib.contextmanager
def ollama_session(config):
    model = config.get("caption_model", "qwen3.5:0.8b")
    entry = next((item for item in ollama_call(config, "/api/tags")["models"] if item["name"] == model), None)
    if entry is None:
        raise Unavailable(f"Ollama model is not installed: {model}")
    revision = config.get("caption_revision")
    if not revision or entry["digest"] != revision:
        raise RuntimeError("Ollama model digest changed; verify and configure its new revision before inference")
    try:
        yield model
    finally:
        # Release VRAM before Whisper (or the next model stage) starts.
        ollama_call(config, "/api/generate", {"model": model, "keep_alive": 0})


def _caption_requests(req):
    config = req.get("config", {})
    native = config.get("caption_backend") == "ollama"
    endpoint = config.get("caption_endpoint", "http://127.0.0.1:8080/v1/chat/completions")
    import urllib.parse
    parsed = urllib.parse.urlparse(endpoint)
    if parsed.hostname not in ("localhost", "127.0.0.1", "::1") or parsed.scheme != "http":
        raise ValueError("Caption endpoint must be a local HTTP model server")
    output = []
    metrics = []
    for window in caption_windows(req["prepared"]["frames"]):
        content = [{"type": "text", "text": 'Describe only visible actions, objects and setting. Frames are in time order. Do not infer names or who performs an action. Set has_readable_text to true if ANY frame contains readable text, including small labels, signs or handwriting; when unsure use true. Return JSON {"description":"...","uncertain":true,"has_readable_text":true}. No reasoning.'}]
        for frame in window:
            content.append({"type": "text", "text": f"Original timestamp: {frame['timestamp_sec']}"})
            data = base64.b64encode(Path(frame["path"]).read_bytes()).decode()
            content.append({"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + data}})
        body = {"model": req.get("config", {}).get("caption_model", "Qwen3.5-2B-Q4_K_M"),
            "messages": [{"role": "user", "content": content}], "temperature": 0, "max_tokens": 256,
            "chat_template_kwargs": {"enable_thinking": False}, "stream": False}
        try:
            if native:
                prompt = "\n".join(part["text"] for part in content if part["type"] == "text")
                images = [part["image_url"]["url"].split(",", 1)[1] for part in content if part["type"] == "image_url"]
                response = ollama_call(config, "/api/chat", {"model": body["model"], "think": False, "stream": False,
                    "keep_alive": -1, "format": {"type": "object", "properties": {"description": {"type": "string"},
                        "uncertain": {"type": "boolean"}, "has_readable_text": {"type": "boolean"}},
                        "required": ["description", "uncertain", "has_readable_text"]},
                    "options": {"temperature": 0, "num_ctx": 4096, "num_predict": 160},
                    "messages": [{"role": "user", "content": prompt, "images": images}]})
                if response.get("done_reason") == "length":
                    raise RuntimeError("Caption generation reached its token limit")
                answer = response["message"]["content"]
                metrics.append({k: response[k] for k in ("total_duration", "load_duration", "prompt_eval_count", "prompt_eval_duration", "eval_count", "eval_duration") if k in response})
            else:
                request = urllib.request.Request(endpoint, data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(request, timeout=180) as response:
                    answer = json.load(response)["choices"][0]["message"]["content"]
        except OSError as exc:
            raise Unavailable(f"Start a local Qwen vision server at {endpoint}: {exc}") from exc
        try:
            value = json.loads(answer.strip().removeprefix("```json").removesuffix("```").strip())
            text = value["description"]
            if not isinstance(text, str) or not text.strip():
                raise ValueError("Empty description")
        except (ValueError, KeyError, TypeError) as exc:
            raise RuntimeError("Caption server returned invalid structured output") from exc
        output.append({"text": text, "start_sec": window[0]["timestamp_sec"], "end_sec": window[-1]["timestamp_sec"],
            "actor_person_uuid": None, "actor_uncertain": True,
            "has_readable_text": value.get("has_readable_text") if isinstance(value.get("has_readable_text"), bool) else None})
    return {"captions": output, "model": body["model"], "thinking": False, "max_image_side": 768,
        "runtime_metrics": metrics, "revision": config.get("caption_revision")}


def ocr_frames(req):
    """Only explicit negatives covering a frame may skip OCR; unknown coverage runs it."""
    frames = req["prepared"]["frames"]
    if req.get("config", {}).get("ocr_text_gate", "off") != "caption":
        return frames
    captions = req.get("prior", {}).get("captions", {}).get("captions", [])
    selected = []
    for frame in frames:
        timestamp = frame["timestamp_sec"]
        covering = [item for item in captions if
            (timestamp is None and item.get("start_sec") is None and item.get("end_sec") is None) or
            (timestamp is not None and isinstance(item.get("start_sec"), (int, float)) and
             isinstance(item.get("end_sec"), (int, float)) and item["start_sec"] <= timestamp <= item["end_sec"])]
        if not covering or any(item.get("has_readable_text") is not False for item in covering):
            selected.append(frame)
    return selected


def ocr(req):
    frames = ocr_frames(req)
    skipped = len(req["prepared"]["frames"]) - len(frames)
    if not frames:
        return {"ocr": [], "languages": ["en", "hi"], "model": "PP-OCRv5", "skipped_frames": skipped,
            "skip_reason": "caption_reports_no_readable_text", "detection_passes_per_frame": 0}
    # Keep Paddle's downloaded assets under the backend's configured model root.
    os.environ.setdefault("PADDLE_PDX_CACHE_HOME", str(Path(req["models_dir"]) / "paddlex"))
    os.environ.setdefault("DISABLE_MODEL_SOURCE_CHECK", "True")
    from paddleocr import TextDetection, TextRecognition
    import cv2
    import numpy as np
    from paddlex.inference.pipelines.components import CropByPolys
    root = Path(req["models_dir"])
    options = {"device": "cpu", "enable_mkldnn": bool(req.get("config", {}).get("ocr_mkldnn", False)), "cpu_threads": 4}
    detector = loaded(("ocr-det", str(root), options["enable_mkldnn"]), lambda: TextDetection(model_name="PP-OCRv5_server_det",
        model_dir=str(root / "ocr-det"), **options))
    def recognizer(lang):
        return loaded(("ocr-rec", lang, str(root), options["enable_mkldnn"]), lambda: TextRecognition(
            model_name="en_PP-OCRv5_mobile_rec" if lang == "en" else "devanagari_PP-OCRv5_mobile_rec",
            model_dir=str(root / ("ocr-" + lang)), **options))
    output = []
    exact_frames = {}
    for frame in frames:
        digest = frame_digest(frame)
        if digest in exact_frames:
            output.extend({**entry, "timestamp_sec": frame["timestamp_sec"]} for entry in exact_frames[digest])
            continue
        frame_start = len(output)
        image = cv2.imread(frame["path"])
        h, w = image.shape[:2]
        # Detect once. Empty detections skip both recognizers without relying on a caption.
        detection = detector.predict(image)[0]
        polygons = detection["dt_polys"]
        if len(polygons) == 0:
            exact_frames[digest] = []
            continue
        crops = list(CropByPolys(det_box_type="quad")(image, polygons))
        for language in ("en", "hi"):
            predictions = recognizer(language).predict(crops, batch_size=8)
            for polygon, prediction in zip(polygons, predictions):
                text, score = prediction["rec_text"], float(prediction["rec_score"])
                if score >= 0.55:
                    points = np.asarray(polygon)
                    box = [points[:, 0].min(), points[:, 1].min(), points[:, 0].max(), points[:, 1].max()]
                    output.append({"text": text, "confidence": score, "language": language,
                        "bbox_norm": [float(v) / (w if i % 2 == 0 else h) for i, v in enumerate(box)],
                        "timestamp_sec": frame["timestamp_sec"]})
        exact_frames[digest] = output[frame_start:]
    # Both recognizers may emit a result for the same line, including English text
    # from the Devanagari recognizer. Retain the strongest overlapping candidate.
    from ai_gallery_pc.store import iou
    deduplicated = []
    for candidate in sorted(output, key=lambda item: item["confidence"], reverse=True):
        if any(other["timestamp_sec"] == candidate["timestamp_sec"] and iou(other["bbox_norm"], candidate["bbox_norm"]) >= 0.7 for other in deduplicated):
            continue
        candidate["recognizer_language"] = candidate["language"]
        candidate["language"] = "hi" if any("\u0900" <= char <= "\u097f" for char in candidate["text"]) else "en"
        deduplicated.append(candidate)
    return {"ocr": deduplicated, "languages": ["en", "hi"], "model": "PP-OCRv5", "detection_passes_per_frame": 1,
        "skipped_frames": skipped, "document_auxiliary_modules": False}


def speech(req):
    if req["media_type"] == "image":
        return {"utterances": [], "transcript_status": "not_applicable"}
    # Probe audio streams using PyAV (also used by faster-whisper), preserving the difference
    # between no audio and a corrupt/unsupported file.
    import av
    # Legacy AVI tags may use a non-UTF8 encoding even when the media streams are valid.
    with av.open(req["file_path"], metadata_errors="replace") as source:
        if not source.streams.audio:
            return {"utterances": [], "transcript_status": "silent", "audio_status": "no_stream"}
    config = req.get("config", {})
    dll_handles = []
    directories = config.get("cuda_dll_directories", [])
    if os.name == "nt":
        # CTranslate2 loads CUDA libraries with the Windows loader at inference time.
        # PATH is needed in addition to Python's extension-module DLL directories.
        os.environ["PATH"] = os.pathsep.join([*directories, os.environ.get("PATH", "")])
        for directory in directories:
            dll_handles.append(loaded(("dll", directory), lambda: os.add_dll_directory(directory)))
    from faster_whisper import WhisperModel
    import ctranslate2
    device = config.get("speech_device", "cuda" if ctranslate2.get_cuda_device_count() > 0 else "cpu")
    model_path = Path(req["models_dir"]) / "speech"
    model = loaded(("speech", str(model_path), device), lambda: WhisperModel(
        str(model_path) if (model_path / "model.bin").exists() else "large-v3-turbo",
        device=device, compute_type="int8_float16" if device == "cuda" else "int8", download_root=req["models_dir"]))
    segments, info = model.transcribe(req["file_path"], beam_size=3, vad_filter=True,
        vad_parameters={"min_silence_duration_ms": 500})
    utterances = [{"start_sec": float(s.start), "end_sec": float(s.end), "transcript": s.text.strip(), "language": info.language}
        for s in segments if s.text.strip()]
    from ai_gallery_pc.video_segments import source_mapping
    part = source_mapping(req.get("metadata", {}))
    if part:
        offset = part.get("source_audio_start_sec", part["source_start_sec"])
        for utterance in utterances:
            utterance["start_sec"] = round(max(0, utterance["start_sec"] + offset), 6)
            utterance["end_sec"] = round(max(0, utterance["end_sec"] + offset), 6)
    return {"utterances": utterances, "transcript_status": "ready" if utterances else "silent", "model": "large-v3-turbo", "device": device, "vad_filter": True}


def embedding(req):
    return embedding_many([req])[0]


def embedding_many(requests):
    import numpy as np
    import torch
    from PIL import Image
    from sentence_transformers import SentenceTransformer
    model_id, revision = "google/embeddinggemma-2", "f9972ac22e696a105c482202646979e33e4b5a1e"
    req = requests[0]
    config = req.get("config", {})
    local_model = Path(req["models_dir"]) / "embedding"
    device = config.get("embedding_device", "cpu")
    if device == "cuda" and not torch.cuda.is_available():
        raise Unavailable("CUDA PyTorch is required for embedding_device=cuda")
    dimensions = int(config.get("embedding_dimensions", 768))
    if dimensions not in (256, 768):
        raise ValueError("Embedding dimensions must be 256 or 768")
    torch.set_num_threads(int(config.get("embedding_cpu_threads", 4)))
    dtype = torch.bfloat16 if device == "cuda" and torch.cuda.is_bf16_supported() else torch.float32
    model = loaded(("embedding", str(local_model), device, str(dtype)), lambda: SentenceTransformer(
        str(local_model) if (local_model / "config.json").exists() else model_id,
        revision=revision, cache_folder=req["models_dir"], device=device, config_kwargs={"audio_config": None},
        model_kwargs={"dtype": dtype}))
    batch_size = max(1, min(16, int(config.get("embedding_batch_size", 8))))
    if device == "cuda":
        torch.cuda.reset_peak_memory_stats()
    images, texts, references, plans = [], [], {}, []
    for request in requests:
        plan = []
        for frame in request["prepared"]["frames"]:
            key = ("visual", frame_digest(frame))
            if key not in references:
                references[key] = ("images", len(images))
                images.append(frame["path"])
            plan.append((references[key], "visual", frame["timestamp_sec"], frame["timestamp_sec"]))
        for stage, entries, field, kind in (("captions", "captions", "text", "caption"), ("speech", "utterances", "transcript", "speech")):
            for entry in request.get("prior", {}).get(stage, {}).get(entries, []):
                text = "title: none | text: " + entry[field]
                key = ("text", text)
                if key not in references:
                    references[key] = ("texts", len(texts))
                    texts.append(text)
                plan.append((references[key], kind, entry["start_sec"], entry["end_sec"]))
        plans.append(plan)

    def encode(values, image_inputs=False):
        nonlocal batch_size
        result, offset = [], 0
        while offset < len(values):
            count = min(batch_size, len(values) - offset)
            try:
                with contextlib.ExitStack() as resources:
                    inputs = values[offset:offset + count]
                    if image_inputs:
                        inputs = [resources.enter_context(Image.open(path)).convert("RGB") for path in inputs]
                        for image in inputs:
                            resources.callback(image.close)
                    encoded = model.encode(inputs, batch_size=count, normalize_embeddings=True,
                        truncate_dim=dimensions, show_progress_bar=False, convert_to_numpy=True)
                    matrix = np.asarray(encoded, dtype=np.float32)
                    norms = np.linalg.norm(matrix, axis=1, keepdims=True)
                    if not np.all(np.isfinite(matrix)) or np.any(norms < 1e-12):
                        raise RuntimeError("Embedding model returned nonfinite or zero vectors")
                    result.extend(matrix / norms)
                offset += count
            except torch.cuda.OutOfMemoryError:
                if device != "cuda" or count == 1:
                    raise
                batch_size = max(1, count // 2)
                torch.cuda.empty_cache()
        return result

    encoded = {"images": encode(images, True), "texts": encode(texts)}
    for group in encoded.values():
        for vector in group:
            if len(vector) != dimensions or not np.all(np.isfinite(vector)) or abs(float(np.linalg.norm(vector)) - 1) > 1e-3:
                raise RuntimeError(f"Invalid {dimensions}D embedding or normalization")
    peak = torch.cuda.max_memory_allocated() if device == "cuda" else 0
    return [{"vectors": [{"kind": kind, "start_sec": start, "end_sec": end,
                "vector": encoded[reference[0]][reference[1]].tolist()} for reference, kind, start, end in plan],
        "model": model_id, "revision": revision, "dimensions": dimensions, "native_dimensions": 768,
        "normalization": "l2", "document_prompt": "title: none | text: ", "image_preprocessing": "display-oriented-rgb-max768-v1",
        "device": device, "dtype": str(dtype), "audio_encoder_loaded": False, "batch_size": batch_size,
        "group_files": len(requests), "peak_allocated_gpu_bytes": peak} for plan in plans]


def execute_request(request_path, response_path, expected_stage=None):
    request = json.loads(Path(request_path).read_text(encoding="utf-8"))
    try:
        if expected_stage and request["stage"] != expected_stage:
            raise ValueError("Stage worker received a different stage")
        if request["stage"] == "embedding" and "requests" in request:
            result = embedding_many([{**request, **item} for item in request["requests"]])
        else:
            result = globals()[request["stage"]](request)
        response = {"result": result}
    except (ImportError, Unavailable) as exc:
        response = {"unavailable": True, "error": str(exc)}
    except Exception as exc:
        response = {"error": f"{type(exc).__name__}: {exc}"}
    response_path = Path(response_path)
    temporary = response_path.with_suffix(".pending")
    temporary.write_text(json.dumps(response, allow_nan=False), encoding="utf-8")
    temporary.replace(response_path)


def main():
    global _RESOURCES
    if sys.argv[1] == "--serve":
        with contextlib.ExitStack() as resources:
            _RESOURCES = resources
            for line in sys.stdin:
                request_path, response_path = json.loads(line)
                execute_request(request_path, response_path, sys.argv[2])
        _RESOURCES = None
        _MODELS.clear()
    else:
        execute_request(sys.argv[1], sys.argv[2])


if __name__ == "__main__":
    main()
