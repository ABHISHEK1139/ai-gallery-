"""Isolated model worker; a stage-group owner may reuse weights across requests."""
import contextlib
import base64
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import urllib.error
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


def _load_oriented_image_rgb(path, retries=4):
    import time
    from PIL import Image, ImageOps, UnidentifiedImageError
    last_exc = None
    for attempt in range(retries):
        try:
            with Image.open(path) as source:
                return ImageOps.exif_transpose(source).convert("RGB")
        except PermissionError as exc:
            last_exc = exc
            if attempt == retries - 1:
                raise
            time.sleep(0.15)
        except (UnidentifiedImageError, OSError, EOFError, SyntaxError, ValueError):
            try:
                import cv2
                bgr = cv2.imread(str(path))
                if bgr is not None:
                    return Image.fromarray(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB))
            except Exception:
                pass
            try:
                import av
                with av.open(str(path)) as container:
                    frame = next(container.decode(video=0))
                    return frame.to_image().convert("RGB")
            except Exception:
                pass
            raise
    raise last_exc


def _prepare(req):
    scratch, path = Path(req["scratch"]), Path(req["file_path"])
    if req["media_type"] == "image":
        image = _load_oriented_image_rgb(path, retries=4)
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
    try:
        scenes = detect(str(path), AdaptiveDetector(), show_progress=False)
        cuts = sorted({round(s[0].get_seconds(), 6) for s in scenes})
    except Exception:
        cuts = []
    cap = cv2.VideoCapture(str(path))
    frame_width, frame_height = (
        (int(cap.get(cv2.CAP_PROP_FRAME_WIDTH)), int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT)))
        if cap.isOpened() else (0, 0)
    )
    est_duration = 0.0
    if cap.isOpened():
        fps = float(cap.get(cv2.CAP_PROP_FPS) or 0.0)
        frame_count = float(cap.get(cv2.CAP_PROP_FRAME_COUNT) or 0.0)
        if fps > 0.0 and frame_count > 0.0 and math.isfinite(fps) and math.isfinite(frame_count):
            est_duration = frame_count / fps
    if frame_width <= 0 or frame_height <= 0 or est_duration <= 0.0:
        try:
            import av
            with av.open(str(path), metadata_errors="replace") as container:
                if container.streams.video:
                    vstream = container.streams.video[0]
                    if frame_width <= 0 or frame_height <= 0:
                        frame_width = int(vstream.width or 0)
                        frame_height = int(vstream.height or 0)
                if est_duration <= 0.0 and getattr(container, "duration", None):
                    est_duration = float(container.duration) / 1_000_000.0
        except Exception:
            pass
    if frame_width <= 0 or frame_height <= 0:
        cap.release()
        raise RuntimeError("Cannot decode video")
    max_video_frames = max(12, int((req.get("config") or {}).get("max_video_frames", 72)))
    sample_interval = 0.5
    if est_duration > max_video_frames * 0.5:
        sample_interval = min(5.0, max(0.5, round(est_duration / float(max_video_frames), 2)))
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
    def sample(decoded, empty_exc=RuntimeError):
        frames = []
        next_sample, shot, last_time, index, last = 0.0, 0, -1.0, 0, None
        scratch_bytes = 0
        active_step = sample_interval
        try:
            for frame, timestamp in decoded:
                if frame is None or getattr(frame, "size", 0) == 0:
                    continue
                if not math.isfinite(timestamp):
                    raise TimestampError("Decoder returned nonmonotonic presentation timestamps")
                if -1.0 <= timestamp < 0.0:
                    timestamp = 0.0
                if timestamp < last_time:
                    raise TimestampError("Decoder returned nonmonotonic presentation timestamps")
                last_time = timestamp
                old_shot = shot
                while shot + 1 < len(cuts) and timestamp >= cuts[shot + 1]:
                    shot += 1
                last = (frame, timestamp, shot)
                if timestamp + 1e-6 >= next_sample or shot != old_shot:
                    target = scratch / f"frame_{index:07d}.jpg"
                    if not cv2.imwrite(str(target), resize(frame, 768)):
                        raise RuntimeError(f"Failed to write sampled video frame: {target}")
                    scratch_bytes += target.stat().st_size
                    frames.append({"path": str(target), "timestamp_sec": round(timestamp, 6), "shot_id": shot})
                    index += 1
                    if est_duration <= 0.0 and len(frames) >= max_video_frames:
                        active_step = max(active_step, 2.5)
                    next_sample = timestamp + active_step
                    if scratch_bytes > 512 * 1024 * 1024:
                        raise RuntimeError("Video scratch budget exceeded (512 MiB); split this clip")
            if last is None:
                raise empty_exc("Video has no decoded frames")
            frame, duration, shot = last
            if not frames or duration > frames[-1]["timestamp_sec"] + 0.05:
                target = scratch / f"frame_{index:07d}.jpg"
                if not cv2.imwrite(str(target), resize(frame, 768)):
                    raise RuntimeError(f"Failed to write final video frame: {target}")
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
            "sampling_interval_sec": sample_interval, "timestamp_source": "segment_relative_presentation_time"}
    try:
        if not cap.isOpened():
            raise TimestampError("OpenCV VideoCapture failed; falling back to FFmpeg")
        frames, duration = sample(opencv_frames(), empty_exc=TimestampError)
    except TimestampError:
        cap.release()
        # Legacy AVI/OpenCV combinations sometimes report 0 for the final frame or fail to open.
        # Recover via FFmpeg best-effort PTS, never frame_number / assumed_fps.
        from ai_gallery_pc.media_decode import ffmpeg_frames
        for target in scratch.glob("frame_*.jpg"):
            target.unlink()
        frames, duration = sample(ffmpeg_frames(path, scratch, ffmpeg_executable(), frame_width, frame_height))
        timestamp_source = "ffmpeg_best_effort_presentation_time"
    return {"frames": frames, "duration_sec": duration, "width": frame_width, "height": frame_height,
        "orientation": 0, "coordinate_space": "display_oriented_normalized", "scene_cuts_sec": cuts,
        "sampling_interval_sec": sample_interval, "timestamp_source": timestamp_source}


def resize(frame, longest):
    import cv2
    if frame is None or getattr(frame, "size", 0) == 0:
        raise RuntimeError("Cannot resize empty video frame")
    height, width = frame.shape[:2]
    if height <= 0 or width <= 0:
        raise RuntimeError(f"Invalid frame dimensions ({width}x{height})")
    scale = min(1, longest / max(height, width))
    return cv2.resize(frame, (max(1, round(width * scale)), max(1, round(height * scale))))


def faces(req):
    import cv2
    import numpy as np
    from ai_gallery_pc.face_onnx import AntelopeFaces
    model_dir = Path(req["models_dir"]) / "models" / "antelopev2"
    if not model_dir.exists() or len(list(model_dir.glob("*.onnx"))) < 2:
        raise Unavailable("Place licensed antelopev2 ONNX weights in models/models/antelopev2; weights are not bundled")
    config = req.get("config", {})
    threads = int(config.get("face_cpu_threads", max(4, min(12, os.cpu_count() or 8))))
    reuse_tracks = bool(config.get("face_track_reuse", True))
    min_score = float(config.get("face_det_min_score", 0.68))
    min_raw_norm = float(config.get("face_min_raw_norm", 15.0))
    # Restrict modules to detection + recognition. CPU avoids competing CUDA runtimes on 4 GB hardware.
    analyzer = loaded(("faces", str(model_dir), threads), lambda: AntelopeFaces(model_dir, intra_op_threads=threads))
    observations = []
    exact_frames = {}
    previous, previous_shot, next_track = [], None, 0
    from ai_gallery_pc.store import iou, similarity, unit
    for frame in req["prepared"]["frames"]:
        image = cv2.imread(frame["path"])
        if image is None:
            raise RuntimeError(f"Unable to read face frame image: {frame['path']}")
        height, width = image.shape[:2]
        digest = frame_digest(frame)
        if frame["shot_id"] != previous_shot:
            previous = []
        if digest in exact_frames:
            detections = exact_frames[digest]
        else:
            def _reuse_signature(bbox, det_score):
                if not reuse_tracks or frame["timestamp_sec"] is None or not previous or det_score < 0.75:
                    return None
                x1, y1, x2, y2 = [float(v) for v in bbox]
                if min(x2 - x1, y2 - y1) < 40:
                    return None
                box = [max(0, min(1, v)) for v in (x1 / width, y1 / height, x2 / width, y2 / height)]
                matches = [
                    p for p in previous
                    if p.get("_reuse_streak", 0) < 2 and iou(box, p["bbox_norm"]) >= 0.85
                ]
                if len(matches) == 1:
                    return matches[0]["signature"]
                return None

            detections = analyzer.get(
                image,
                should_embed=_reuse_signature if previous else None,
                min_score=min_score,
                reject_flat_cartoons=True,
            )
            exact_frames[digest] = detections
        current, used = [], set()
        for face in detections:
            x1, y1, x2, y2 = [float(v) for v in face.bbox]
            if min(x2 - x1, y2 - y1) < 40:
                continue
            raw_norm = getattr(face, "raw_norm", None)
            if raw_norm is not None and float(raw_norm) < min_raw_norm:
                continue
            vector = unit(face.normed_embedding.tolist())
            box = [max(0, min(1, v)) for v in (x1 / width, y1 / height, x2 / width, y2 / height)]
            # Conservative association: require both spatial and signature evidence and a unique candidate.
            # This deliberately does not claim to be ByteTrack; crossings create new tracks when ambiguous.
            candidates = [p for p in previous if p["track_id"] not in used and iou(box, p["bbox_norm"]) >= 0.3 and similarity(vector, p["signature"]) >= 0.65]
            if len(candidates) == 1:
                matched_prev = candidates[0]
                track = matched_prev["track_id"]
                reused_same_vec = matched_prev["signature"] == vector
                reuse_streak = (matched_prev.get("_reuse_streak", 0) + 1) if reused_same_vec else 0
            else:
                next_track += 1
                track = next_track
                reuse_streak = 0
            used.add(track)
            obs = {"bbox_norm": box, "timestamp_sec": frame["timestamp_sec"], "shot_id": frame["shot_id"],
                "track_id": track, "orientation": 0, "quality": round(float(face.det_score), 5), "signature": vector}
            if raw_norm is not None:
                obs["raw_norm"] = round(float(raw_norm), 4)
            observations.append(obs)
            current.append({**obs, "_reuse_streak": reuse_streak})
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
    import http.client
    import time
    import urllib.error
    import urllib.parse
    endpoint = config.get("caption_endpoint", "http://127.0.0.1:11434")
    parsed = urllib.parse.urlparse(endpoint)
    if parsed.hostname not in ("localhost", "127.0.0.1", "::1") or parsed.scheme != "http" or parsed.path not in ("", "/"):
        raise ValueError("Ollama endpoint must be a local HTTP base URL")
    request = urllib.request.Request(endpoint.rstrip("/") + route,
        data=json.dumps(body).encode() if body is not None else None, headers={"Content-Type": "application/json"})
    for attempt in range(2):
        try:
            with urllib.request.urlopen(request, timeout=180) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            if exc.code >= 500 and attempt == 0:
                time.sleep(0.25)
                continue
            raise
        except (urllib.error.URLError, http.client.HTTPException, ConnectionResetError) as exc:
            if isinstance(getattr(exc, "reason", None), TimeoutError):
                raise
            if attempt == 0:
                time.sleep(0.25)
                continue
            raise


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
        # Release VRAM before Whisper (or the next model stage) starts, unless co-residency keeps it resident.
        if not config.get("keep_caption_resident", False):
            try:
                ollama_call(config, "/api/generate", {"model": model, "keep_alive": 0})
            except Exception:
                pass


def _caption_requests(req):
    config = req.get("config", {})
    native = config.get("caption_backend") == "ollama"
    qwen_primary_ocr = config.get("ocr_text_gate") == "qwen_primary"
    num_ctx = int(config.get("caption_num_ctx", 4096))
    endpoint = config.get("caption_endpoint", "http://127.0.0.1:8080/v1/chat/completions")
    import urllib.parse
    parsed = urllib.parse.urlparse(endpoint)
    if parsed.hostname not in ("localhost", "127.0.0.1", "::1") or parsed.scheme != "http":
        raise ValueError("Caption endpoint must be a local HTTP model server")
    output = []
    metrics = []
    if qwen_primary_ocr:
        prompt_text = (
            'Describe only visible actions, objects and setting. Frames are in time order. Do not infer names or who performs an action. '
            'Only set has_readable_text to true if ANY frame clearly shows readable words, numbers, signs, labels, or documents; '
            'for plain photos, nature scenes, or people with no readable text, set has_readable_text to false, visible_text to "", and needs_precise_ocr to false. '
            'Transcribe short visible English/Latin text literally in visible_text (empty string if none; keep visible_text under 60 words—if longer, copy opening lines only). '
            'Set needs_precise_ocr to true ONLY if a frame is a document/table/spreadsheet/card/receipt/bill/form/screenshot/ID/notice OR contains dense/tiny/non-Latin/Hindi text. '
            'Classify media_kind as one of photo|screenshot|document|card|receipt|spreadsheet|illustration, and set is_illustrated_or_cartoon true ONLY for cartoons, anime, mascots, drawings, logos, or symbol art without real human photographs. '
            'Return JSON {"description":"...","uncertain":true,"has_readable_text":false,"visible_text":"","needs_precise_ocr":false,"media_kind":"photo","is_illustrated_or_cartoon":false}. No reasoning.'
        )
        ollama_format = {
            "type": "object",
            "properties": {
                "description": {"type": "string"},
                "uncertain": {"type": "boolean"},
                "has_readable_text": {"type": "boolean"},
                "visible_text": {"type": "string"},
                "needs_precise_ocr": {"type": "boolean"},
                "media_kind": {"type": "string", "enum": ["photo", "screenshot", "document", "card", "receipt", "spreadsheet", "illustration"]},
                "is_illustrated_or_cartoon": {"type": "boolean"},
            },
            "required": ["description", "uncertain", "has_readable_text", "visible_text", "needs_precise_ocr", "media_kind", "is_illustrated_or_cartoon"],
        }
        num_predict = 512
    else:
        prompt_text = (
            'Describe only visible actions, objects and setting. Frames are in time order. Do not infer names or who performs an action. '
            'Set has_readable_text to true if ANY frame contains readable text, including small labels, signs or handwriting; when unsure use true. '
            'Return JSON {"description":"...","uncertain":true,"has_readable_text":true}. No reasoning.'
        )
        ollama_format = {
            "type": "object",
            "properties": {"description": {"type": "string"}, "uncertain": {"type": "boolean"}, "has_readable_text": {"type": "boolean"}},
            "required": ["description", "uncertain", "has_readable_text"],
        }
        num_predict = 160
    for window in caption_windows(req["prepared"]["frames"]):
        effective_ctx = num_ctx if len(window) <= 1 else max(num_ctx, 4096)
        content = [{"type": "text", "text": prompt_text}]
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
                    "keep_alive": -1, "format": ollama_format,
                    "options": {"temperature": 0, "num_ctx": effective_ctx, "num_predict": num_predict},
                    "messages": [{"role": "user", "content": prompt, "images": images}]})
                if response.get("done_reason") == "length":
                    if qwen_primary_ocr:
                        fallback_resp = ollama_call(config, "/api/chat", {
                            "model": body["model"], "think": False, "stream": False, "keep_alive": -1,
                            "format": {"type": "object", "properties": {"description": {"type": "string"}, "uncertain": {"type": "boolean"}}, "required": ["description", "uncertain"]},
                            "options": {"temperature": 0, "num_ctx": effective_ctx, "num_predict": 160},
                            "messages": [{"role": "user", "content": 'Describe the visible scene briefly in JSON {"description":"...","uncertain":true}.', "images": images}],
                        })
                        if fallback_resp.get("done_reason") == "length":
                            raise RuntimeError("Caption generation reached its token limit")
                        fb_obj = json.loads(fallback_resp["message"]["content"])
                        fb_obj.update(has_readable_text=True, visible_text="", needs_precise_ocr=True, media_kind="document", is_illustrated_or_cartoon=False)
                        answer = json.dumps(fb_obj)
                    else:
                        raise RuntimeError("Caption generation reached its token limit")
                else:
                    answer = response["message"]["content"]
                metrics.append({k: response[k] for k in ("total_duration", "load_duration", "prompt_eval_count", "prompt_eval_duration", "eval_count", "eval_duration") if k in response})
            else:
                request = urllib.request.Request(endpoint, data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(request, timeout=180) as response:
                    answer = json.load(response)["choices"][0]["message"]["content"]
        except TimeoutError as exc:
            raise RuntimeError(f"Caption server timed out at {endpoint}: {exc}") from exc
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                raise Unavailable(f"Caption model unavailable at {endpoint}: HTTP 404") from exc
            raise RuntimeError(f"Caption server returned HTTP {exc.code} at {endpoint}: {exc}") from exc
        except OSError as exc:
            if isinstance(getattr(exc, "reason", None), TimeoutError):
                raise RuntimeError(f"Caption server timed out at {endpoint}: {exc}") from exc
            raise Unavailable(f"Start a local Qwen vision server at {endpoint}: {exc}") from exc
        try:
            value = json.loads(answer.strip().removeprefix("```json").removesuffix("```").strip())
            text = value["description"]
            if not isinstance(text, str) or not text.strip():
                raise ValueError("Empty description")
        except (ValueError, KeyError, TypeError) as exc:
            raise RuntimeError("Caption server returned invalid structured output") from exc
        entry_out = {"text": text, "start_sec": window[0]["timestamp_sec"], "end_sec": window[-1]["timestamp_sec"],
            "actor_person_uuid": None, "actor_uncertain": True,
            "has_readable_text": value.get("has_readable_text") if isinstance(value.get("has_readable_text"), bool) else None}
        if qwen_primary_ocr:
            raw_vt = value.get("visible_text")
            entry_out["visible_text"] = raw_vt.strip() if isinstance(raw_vt, str) else ""
            if isinstance(value.get("media_kind"), str):
                entry_out["media_kind"] = value["media_kind"].strip().lower()
            if isinstance(value.get("is_illustrated_or_cartoon"), bool):
                entry_out["is_illustrated_or_cartoon"] = value["is_illustrated_or_cartoon"]
            raw_precise = value.get("needs_precise_ocr") if isinstance(value.get("needs_precise_ocr"), bool) else None
            entry_out["needs_precise_ocr"] = True if should_force_precise_ocr(req.get("file_path", ""), {**entry_out, "needs_precise_ocr": raw_precise}) else raw_precise
        output.append(entry_out)
    return {"captions": output, "model": body["model"], "thinking": False, "max_image_side": 768,
        "num_ctx": num_ctx, "runtime_metrics": metrics, "revision": config.get("caption_revision")}


STRUCTURED_TEXT_KEYWORDS = {
    "table", "spreadsheet", "excel", "sheet", "grid", "receipt", "invoice", "bill",
    "form", "application", "id card", "identity card", "aadhaar", "aadhar", "pan card",
    "passport", "license", "licence", "ticket", "boarding pass", "marksheet", "transcript",
    "certificate", "timetable", "schedule", "menu", "screenshot", "document", "webpage",
    "website", "dashboard", "terminal", "code", "chart", "report", "bank", "statement",
    "payment", "upi", "transaction", "roll number", "registration", "enrollment", "enrolment",
    "exam", "examination", "result", "portal", "resume", "email", "chat", "message",
    "whatsapp", "telegram", "notice", "circular", "syllabus", "slide", "poster", "flyer",
}

STRUCTURED_TEXT_RE = re.compile(
    r"\b(?:" + "|".join(re.escape(kw) for kw in sorted(STRUCTURED_TEXT_KEYWORDS, key=len, reverse=True)) + r")\b",
    re.IGNORECASE,
)
NO_VISIBLE_TEXT_RE = re.compile(r"\bno (?:visible|readable) text\b", re.IGNORECASE)

SCREENSHOT_NAME_RE = re.compile(
    r"(screenshot|screen[_-]|scan|receipt|invoice|bill|doc|card|pdf|img-wa)",
    re.IGNORECASE,
)
ID_LIKE_TOKEN_RE = re.compile(r"\b(?:\d{4,}|(?=[A-Za-z0-9-]{5,}\b)[A-Za-z]+\d+[A-Za-z0-9-]*)\b")


def should_force_precise_ocr(file_path, caption_json):
    """OR across explicit flags, whole-word keywords, visible ID-like tokens, and screenshot/doc filenames."""
    raw_vt = caption_json.get("visible_text") or ""
    visible_joined = " ".join(str(x) for x in raw_vt) if isinstance(raw_vt, (list, tuple)) else str(raw_vt)
    visible_joined = visible_joined.strip()

    tags = caption_json.get("tags") or []
    tags_joined = " ".join(str(x) for x in tags) if isinstance(tags, (list, tuple)) else str(tags)
    desc = str(caption_json.get("text") or caption_json.get("description") or "").strip()
    caption_text = " ".join((desc, tags_joined, visible_joined)).lower()

    if caption_json.get("text_status") == "partial":
        return True
    if caption_json.get("media_kind") in {"document", "screenshot", "card", "receipt", "spreadsheet"}:
        return True
    if STRUCTURED_TEXT_RE.search(caption_text):
        return True
    if visible_joined and ID_LIKE_TOKEN_RE.search(visible_joined):
        return True
    if file_path and SCREENSHOT_NAME_RE.search(Path(str(file_path)).name) and caption_json.get("has_readable_text", False):
        return True
    if not visible_joined and NO_VISIBLE_TEXT_RE.search(desc):
        return False
    if caption_json.get("needs_precise_ocr") is True:
        return True
    if caption_json.get("has_readable_text") is False:
        return False
    if caption_json.get("needs_precise_ocr") is None:
        return True
    if caption_json.get("has_readable_text") is True and (not visible_joined or len(visible_joined.split()) >= 40):
        return True

    return False


def ocr_frames(req):
    """Only explicit negatives covering a frame may skip OCR; unknown coverage runs it."""
    frames = req["prepared"]["frames"]
    gate_mode = req.get("config", {}).get("ocr_text_gate", "off")
    if gate_mode not in ("caption", "qwen_primary"):
        return frames
    captions = req.get("prior", {}).get("captions", {}).get("captions", [])
    file_path = req.get("file_path", "")
    selected = []
    for frame in frames:
        timestamp = frame["timestamp_sec"]
        covering = [item for item in captions if
            (timestamp is None and item.get("start_sec") is None and item.get("end_sec") is None) or
            (timestamp is not None and isinstance(item.get("start_sec"), (int, float)) and
             isinstance(item.get("end_sec"), (int, float)) and item["start_sec"] <= timestamp <= item["end_sec"])]
        if not covering:
            selected.append(frame)
            continue
        if gate_mode == "qwen_primary":
            if any(should_force_precise_ocr(file_path, item) for item in covering):
                selected.append(frame)
        elif any(item.get("has_readable_text") is not False for item in covering):
            selected.append(frame)
    return selected


def _qwen_caption_ocr_fallback(req):
    entries = []
    seen = set()
    for item in req.get("prior", {}).get("captions", {}).get("captions", []):
        txt = (item.get("visible_text") or "").strip()
        if not txt:
            continue
        ts = item.get("start_sec")
        key = (ts, txt)
        if key in seen:
            continue
        seen.add(key)
        lang = "hi" if any("\u0900" <= ch <= "\u097f" for ch in txt) else "en"
        entries.append({
            "text": txt,
            "confidence": 0.85,
            "language": lang,
            "bbox_norm": [0.0, 0.0, 1.0, 1.0],
            "timestamp_sec": ts,
            "recognizer_language": "qwen_caption",
        })
    return entries


def _detect_ocr_polygons_batched(detector, items_with_images, batch_size=4):
    """Groups frames by (height, width) so PP-OCRv5_server_det can batch identical video shapes safely."""
    groups = {}
    for pos, (frame, img) in enumerate(items_with_images):
        groups.setdefault(img.shape[:2], []).append((pos, img))
    results = [None] * len(items_with_images)
    for _, group in groups.items():
        imgs = [g[1] for g in group]
        if len(imgs) > 1 and batch_size > 1:
            try:
                preds = list(detector.predict(imgs, batch_size=min(batch_size, len(imgs))))
                if len(preds) == len(group):
                    for (pos, _), pred in zip(group, preds):
                        results[pos] = pred["dt_polys"]
                    continue
            except Exception:
                pass
        for pos, img in group:
            results[pos] = list(detector.predict(img))[0]["dt_polys"]
    return results


def _ensure_windows_cuda_dll_dirs(config):
    if os.name != "nt" or "_dll_handles" in _MODELS:
        return
    handles = []
    candidates = [Path(p) for p in (config.get("cuda_dll_directories") or []) if p]
    nv_root = Path(sys.prefix) / "Lib" / "site-packages" / "nvidia"
    if nv_root.is_dir():
        candidates.extend(sorted(nv_root.glob("*/bin")))
    path_parts = os.environ.get("PATH", "").split(os.pathsep) if os.environ.get("PATH") else []
    for folder in candidates:
        try:
            if folder.is_dir():
                folder_str = str(folder)
                if folder_str not in path_parts:
                    path_parts.insert(0, folder_str)
                if hasattr(os, "add_dll_directory"):
                    handles.append(os.add_dll_directory(folder_str))
        except Exception:
            pass
    if path_parts:
        os.environ["PATH"] = os.pathsep.join(path_parts)
    _MODELS["_dll_handles"] = handles


def ocr(req):
    config = req.get("config", {})
    frames = ocr_frames(req)
    frames_total = len(req["prepared"]["frames"])
    skipped = frames_total - len(frames)
    if not frames:
        qwen_entries = _qwen_caption_ocr_fallback(req) if config.get("ocr_text_gate") == "qwen_primary" else []
        reason = "qwen_handled_caption_text" if qwen_entries else "caption_reports_no_readable_text"
        return {"ocr": qwen_entries, "languages": ["en", "hi"], "model": "PP-OCRv5", "device": "none",
            "skipped_frames": skipped, "frames_total": frames_total, "frames_gated_skip": skipped,
            "frames_dedup_skip": 0, "frames_detected": 0, "boxes_count": len(qwen_entries),
            "skip_reason": reason, "detection_passes_per_frame": 0}
    requested_device = str(config.get("ocr_device", "cpu")).strip().lower()
    use_gpu = requested_device in ("gpu", "cuda", "gpu:0", "cuda:0")
    if use_gpu:
        _ensure_windows_cuda_dll_dirs(config)
    # Keep Paddle's downloaded assets under the backend's configured model root.
    os.environ.setdefault("PADDLE_PDX_CACHE_HOME", str(Path(req["models_dir"]) / "paddlex"))
    os.environ.setdefault("DISABLE_MODEL_SOURCE_CHECK", "True")
    from paddleocr import TextDetection, TextRecognition
    import cv2
    import numpy as np
    from paddlex.inference.pipelines.components import CropByPolys
    root = Path(req["models_dir"])
    cpu_threads = int(config.get("ocr_cpu_threads", min(8, max(4, os.cpu_count() or 8))))
    options = {"device": "gpu:0"} if use_gpu else {
        "device": "cpu", "enable_mkldnn": bool(config.get("ocr_mkldnn", False)), "cpu_threads": cpu_threads
    }
    detector = loaded(("ocr-det", str(root), options["device"], options.get("enable_mkldnn"), cpu_threads), lambda: TextDetection(
        model_name="PP-OCRv5_server_det", model_dir=str(root / "ocr-det"), **options))
    def recognizer(lang):
        return loaded(("ocr-rec", lang, str(root), options["device"], options.get("enable_mkldnn"), cpu_threads), lambda: TextRecognition(
            model_name="en_PP-OCRv5_mobile_rec" if lang == "en" else "devanagari_PP-OCRv5_mobile_rec",
            model_dir=str(root / ("ocr-" + lang)), **options))
    from ai_gallery_pc.store import iou

    dedup_mae = float(config.get("ocr_frame_dedup_mae", 2.5))
    hi_cascade_thresh = config.get("ocr_hi_cascade_thresh", 0.90)
    det_batch_size = max(1, int(config.get("ocr_det_batch_size", 4)))

    output = []
    exact_frames = {}
    unique_to_detect = []
    frame_meta = []
    prev_gray_small = None
    captions = req.get("prior", {}).get("captions", {}).get("captions", [])
    orig_file = Path(req["file_path"]) if req.get("file_path") else None
    high_res_image = (
        req.get("media_type") == "image"
        and len(frames) == 1
        and orig_file is not None
        and orig_file.is_file()
        and any(should_force_precise_ocr(str(orig_file), item) for item in captions)
    )
    ocr_max_side = int(config.get("ocr_precise_max_side", 1600))
    for frame in frames:
        digest = frame_digest(frame)
        if digest in exact_frames:
            frame_meta.append(("digest", frame, digest, None))
            continue
        if high_res_image:
            try:
                pil_img = _load_oriented_image_rgb(orig_file, retries=4)
                if max(pil_img.size) > ocr_max_side:
                    pil_img.thumbnail((ocr_max_side, ocr_max_side))
                img = cv2.cvtColor(np.asarray(pil_img), cv2.COLOR_RGB2BGR)
            except Exception:
                img = cv2.imread(frame["path"])
        else:
            img = cv2.imread(frame["path"])
        if img is None:
            raise RuntimeError(f"Unable to read OCR frame image: {frame['path']}")
        if dedup_mae > 0.0 and frame["timestamp_sec"] is not None and unique_to_detect:
            gray_small = cv2.resize(cv2.cvtColor(img, cv2.COLOR_BGR2GRAY), (64, 64), interpolation=cv2.INTER_AREA).astype(np.int16)
            if prev_gray_small is not None and float(np.mean(np.abs(gray_small - prev_gray_small))) <= dedup_mae:
                frame_meta.append(("clone_prev", frame, digest, None))
                continue
            prev_gray_small = gray_small
        elif frame["timestamp_sec"] is not None:
            prev_gray_small = cv2.resize(cv2.cvtColor(img, cv2.COLOR_BGR2GRAY), (64, 64), interpolation=cv2.INTER_AREA).astype(np.int16)
        det_idx = len(unique_to_detect)
        unique_to_detect.append((frame, img))
        frame_meta.append(("detect", frame, digest, det_idx))

    poly_results = _detect_ocr_polygons_batched(detector, unique_to_detect, batch_size=det_batch_size) if unique_to_detect else []
    last_eval_regs = []
    dedup_skipped = 0

    for kind, frame, digest, det_idx in frame_meta:
        if kind == "digest":
            regs = [{**entry, "timestamp_sec": frame["timestamp_sec"]} for entry in exact_frames[digest]]
            output.extend(regs)
            last_eval_regs = exact_frames[digest]
            continue
        if kind == "clone_prev":
            dedup_skipped += 1
            regs = [{**entry, "timestamp_sec": frame["timestamp_sec"]} for entry in last_eval_regs]
            output.extend(regs)
            exact_frames[digest] = last_eval_regs
            continue

        img = unique_to_detect[det_idx][1]
        h, w = img.shape[:2]
        polygons = poly_results[det_idx]
        if len(polygons) == 0:
            exact_frames[digest] = []
            last_eval_regs = []
            continue

        crops = list(CropByPolys(det_box_type="quad")(img, polygons))
        if not crops:
            exact_frames[digest] = []
            last_eval_regs = []
            continue
        raw_frame = []
        rec_batch_size = 16 if use_gpu else 8
        en_preds = recognizer("en").predict(crops, batch_size=rec_batch_size)
        hi_indices = []
        for idx, (polygon, prediction) in enumerate(zip(polygons, en_preds)):
            text, score = prediction["rec_text"], float(prediction["rec_score"])
            if score >= 0.55:
                points = np.asarray(polygon)
                box = [points[:, 0].min(), points[:, 1].min(), points[:, 0].max(), points[:, 1].max()]
                raw_frame.append({"text": text, "confidence": score, "language": "en",
                    "bbox_norm": [float(v) / (w if i % 2 == 0 else h) for i, v in enumerate(box)],
                    "timestamp_sec": frame["timestamp_sec"], "recognizer_language": "en"})
            if hi_cascade_thresh is None or score < float(hi_cascade_thresh) or not text.isascii():
                hi_indices.append(idx)

        if hi_indices:
            hi_crops = [crops[i] for i in hi_indices]
            hi_preds = recognizer("hi").predict(hi_crops, batch_size=rec_batch_size)
            for idx, prediction in zip(hi_indices, hi_preds):
                text, score = prediction["rec_text"], float(prediction["rec_score"])
                if score >= 0.55:
                    points = np.asarray(polygons[idx])
                    box = [points[:, 0].min(), points[:, 1].min(), points[:, 0].max(), points[:, 1].max()]
                    raw_frame.append({"text": text, "confidence": score, "language": "hi",
                        "bbox_norm": [float(v) / (w if i % 2 == 0 else h) for i, v in enumerate(box)],
                        "timestamp_sec": frame["timestamp_sec"], "recognizer_language": "hi"})

        frame_dedup = []
        for candidate in sorted(raw_frame, key=lambda item: item["confidence"], reverse=True):
            if any(iou(other["bbox_norm"], candidate["bbox_norm"]) >= 0.7 for other in frame_dedup):
                continue
            candidate["language"] = "hi" if any("\u0900" <= char <= "\u097f" for char in candidate["text"]) else "en"
            frame_dedup.append(candidate)
        exact_frames[digest] = frame_dedup
        last_eval_regs = frame_dedup
        output.extend(frame_dedup)

    return {"ocr": output, "languages": ["en", "hi"], "model": "PP-OCRv5",
        "device": "gpu" if use_gpu else "cpu", "detection_passes_per_frame": 1,
        "skipped_frames": skipped + dedup_skipped, "frames_total": frames_total,
        "frames_gated_skip": skipped, "frames_dedup_skip": dedup_skipped,
        "frames_detected": len(unique_to_detect), "boxes_count": len(output),
        "document_auxiliary_modules": False}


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
    utterances = [
        {"start_sec": max(0.0, float(s.start)), "end_sec": max(0.0, float(s.end)), "transcript": s.text.strip(), "language": info.language}
        for s in segments
        if s.text and s.text.strip() and math.isfinite(float(s.start)) and math.isfinite(float(s.end))
    ]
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
    if device == "cuda":
        dtype = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
    else:
        dtype = torch.float32
    model = loaded(("embedding", str(local_model), device, str(dtype)), lambda: SentenceTransformer(
        str(local_model) if (local_model / "config.json").exists() else model_id,
        revision=revision, cache_folder=req["models_dir"], device=device, config_kwargs={"audio_config": None},
        model_kwargs={"dtype": dtype}))
    image_batch_size = max(1, min(16, int(config.get("embedding_batch_size", 4))))
    text_batch_size = max(image_batch_size, int(config.get("embedding_batch_size", 8)))
    batch_size = image_batch_size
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
        active_bs = image_batch_size if image_inputs else text_batch_size
        batch_size = active_bs
        result, offset = [], 0
        while offset < len(values):
            count = min(active_bs, len(values) - offset)
            try:
                with contextlib.ExitStack() as resources:
                    inputs = values[offset:offset + count]
                    if image_inputs:
                        inputs = [resources.enter_context(Image.open(path)).convert("RGB") for path in inputs]
                        for image in inputs:
                            resources.callback(image.close)
                    with torch.inference_mode():
                        encoded = model.encode(inputs, batch_size=count, normalize_embeddings=True,
                            truncate_dim=dimensions, show_progress_bar=False, convert_to_numpy=True)
                    matrix = np.asarray(encoded, dtype=np.float32)
                    norms = np.linalg.norm(matrix, axis=1, keepdims=True)
                    if not np.all(np.isfinite(matrix)) or np.any(norms < 1e-12):
                        raise RuntimeError("Embedding model returned nonfinite or zero vectors")
                    result.extend(matrix / norms)
                offset += count
            except torch.cuda.OutOfMemoryError:
                if device == "cuda":
                    torch.cuda.empty_cache()
                if device != "cuda" or count == 1:
                    raise
                active_bs = max(1, count // 2)
                batch_size = active_bs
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
    for attempt in range(5):
        try:
            temporary.replace(response_path)
            break
        except PermissionError:
            if attempt == 4:
                raise
            import time
            time.sleep(0.03 * (attempt + 1))


def main():
    global _RESOURCES
    if sys.argv[1] == "--serve":
        with contextlib.ExitStack() as resources:
            _RESOURCES = resources
            for line in sys.stdin:
                if not line.strip():
                    continue
                request_path, response_path = json.loads(line)
                execute_request(request_path, response_path, sys.argv[2])
        _RESOURCES = None
        _MODELS.clear()
    else:
        execute_request(sys.argv[1], sys.argv[2])


if __name__ == "__main__":
    main()
