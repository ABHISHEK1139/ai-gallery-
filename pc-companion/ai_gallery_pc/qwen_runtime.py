"""Own a local llama.cpp vision server for one stage, then release its model memory."""
import contextlib
import json
import os
import socket
import subprocess
import threading
import time
import urllib.request
from pathlib import Path


def _default_llama_binary_name() -> str:
    return "llama-server.exe" if os.name == "nt" else "llama-server"


@contextlib.contextmanager
def managed_qwen(models_dir, scratch, config):
    models_dir, scratch = Path(models_dir), Path(scratch)
    bin_name = _default_llama_binary_name()
    runtime = Path(config.get("caption_runtime", models_dir.parent / "runtime" / "cuda" / bin_name))
    if not runtime.is_file():
        matches = []
        if runtime.parent.exists():
            matches = list(runtime.parent.rglob(bin_name))
            if not matches and bin_name != "llama-server.exe":
                matches = list(runtime.parent.rglob("llama-server.exe"))
        if not matches:
            raise FileNotFoundError(f"Download the llama.cpp vision runtime: {runtime}")
        runtime = matches[0]
    with socket.socket() as endpoint:
        endpoint.bind(("127.0.0.1", 0))
        port = endpoint.getsockname()[1]
    command = [str(runtime), "-m", str(models_dir / "qwen/Qwen3.5-2B-Q4_K_M.gguf"),
        "--mmproj", str(models_dir / "qwen/mmproj-F16.gguf"), "--host", "127.0.0.1", "--port", str(port),
        "-c", "4096", "-ngl", "24", "--parallel", "1", "--jinja", "--chat-template-kwargs", '{"enable_thinking":false}']
    (scratch / "server-command.json").write_text(json.dumps(command), encoding="utf-8")
    with (scratch / "server.log").open("w", encoding="utf-8") as log:
        process = subprocess.Popen(command, stdout=log, stderr=log, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        try:
            deadline = time.monotonic() + 180
            ready = False
            while time.monotonic() < deadline and process.poll() is None:
                try:
                    with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=2) as response:
                        ready = response.status == 200
                except OSError:
                    ready = False
                if ready:
                    break
                threading.Event().wait(0.5)
            if not ready:
                raise RuntimeError("Qwen server failed readiness: " + (scratch / "server.log").read_text(encoding="utf-8", errors="replace")[-2000:])
            yield f"http://127.0.0.1:{port}/v1/chat/completions"
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
