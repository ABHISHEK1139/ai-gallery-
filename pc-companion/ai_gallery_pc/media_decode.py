"""Streaming FFmpeg fallback retaining decoder presentation timestamps."""
import math
import queue
import re
import subprocess
import threading


def ffmpeg_frames(path, scratch, executable, width, height):
    import numpy as np
    if width <= 0 or height <= 0:
        raise RuntimeError(f"Invalid video dimensions ({width}x{height}) for FFmpeg fallback")
    scale = min(1, 768 / max(width, height))
    width, height = max(1, round(width * scale)), max(1, round(height * scale))
    command = [executable, "-hide_banner", "-i", str(path), "-map", "0:v:0", "-an",
        "-vf", f"scale={width}:{height},showinfo", "-fps_mode", "passthrough",
        "-pix_fmt", "bgr24", "-f", "rawvideo", "pipe:1"]
    process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    timestamps = queue.Queue()
    pattern = re.compile(rb"\bn:\s*\d+\s+pts:.*?\bpts_time:([^\s]+)")
    def read_log():
        try:
            with (scratch / "ffmpeg-timestamps.log").open("wb") as log:
                for line in process.stderr:
                    log.write(line)
                    match = pattern.search(line)
                    if match:
                        try:
                            timestamps.put(float(match[1]))
                        except ValueError:
                            timestamps.put(math.nan)
        finally:
            timestamps.put(None)
    reader = threading.Thread(target=read_log, daemon=True)
    reader.start()
    try:
        previous = -1.0
        while True:
            raw = process.stdout.read(width * height * 3)
            if not raw:
                break
            if len(raw) != width * height * 3:
                raise RuntimeError("FFmpeg returned a truncated video frame")
            timestamp = timestamps.get(timeout=30)
            if timestamp is None or not math.isfinite(timestamp):
                raise RuntimeError("FFmpeg cannot recover monotonic presentation timestamps")
            if -1.0 <= timestamp < 0.0:
                timestamp = 0.0
            if timestamp < previous:
                raise RuntimeError("FFmpeg cannot recover monotonic presentation timestamps")
            previous = timestamp
            yield np.frombuffer(raw, dtype=np.uint8).reshape(height, width, 3), timestamp
        if process.wait(timeout=30) != 0:
            raise RuntimeError("FFmpeg timestamp recovery failed; inspect ffmpeg-timestamps.log")
    finally:
        if process.poll() is None:
            process.kill()
        try:
            process.wait(timeout=10)
        except Exception:
            pass
        reader.join(timeout=5)
        for stream in (process.stdout, process.stderr):
            try:
                if stream:
                    stream.close()
            except Exception:
                pass
