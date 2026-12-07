"""PC-side phone simulator: upload ahead, drain results concurrently, verify TLS and receipts.

Uses Python's standard library. This is reference transport code, not Android UI or
an Android database importer. Store the pairing token in PHONE_SYNC_TOKEN.
"""
import argparse
import concurrent.futures
import hashlib
import http.client
import json
import os
import ssl
import threading
import time
import urllib.parse
import uuid
from collections import deque
from pathlib import Path

VIDEO_EXTENSIONS = {".mp4", ".avi", ".mov", ".mkv", ".webm", ".m4v", ".3gp"}


def media_type(path):
    return "video" if Path(path).suffix.lower() in VIDEO_EXTENSIONS else "image"


def take_batch(waiting, policy, max_bytes, first=False):
    """Seal a bounded homogeneous batch; an oversized first file is never admitted."""
    kind = waiting[0]["media_type"]
    limit = min(8 if kind == "image" else 1, policy[kind + "_group_items"]) if first else policy[kind + "_group_items"]
    selected, size = [], 0
    while waiting and waiting[0]["media_type"] == kind and len(selected) < limit:
        item = waiting[0]
        if item["total_bytes"] > max_bytes:
            if not selected:
                raise ValueError("A single file exceeds the batch budget")
            break
        if size + item["total_bytes"] > max_bytes:
            break
        selected.append(waiting.popleft())
        size += item["total_bytes"]
    return selected


def durable_write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("wb") as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())
    os.replace(temporary, path)


class SyncClient:
    def __init__(self, url, fingerprint, token=""):
        self.url = urllib.parse.urlsplit(url)
        if self.url.scheme != "https" or not self.url.hostname or self.url.path not in ("", "/"):
            raise ValueError("Use an HTTPS server origin, for example https://192.168.1.10:8765")
        self.fingerprint = fingerprint.lower().replace(":", "")
        if len(self.fingerprint) != 64:
            raise ValueError("Supply the 64-character SHA-256 certificate fingerprint from the PC dashboard")
        self.token = token

    def request(self, method, path, value=None, data=None, headers=None):
        # Accept a self-signed certificate only after comparing its exact DER SHA-256
        # with the fingerprint obtained out of band from the trusted PC dashboard.
        connection = http.client.HTTPSConnection(self.url.hostname, self.url.port or 443,
            context=ssl._create_unverified_context(), timeout=60)
        try:
            connection.connect()
            actual = hashlib.sha256(connection.sock.getpeercert(binary_form=True)).hexdigest()
            if actual != self.fingerprint:
                raise ssl.SSLError("PC certificate fingerprint changed; re-pair after checking the PC")
            outgoing = dict(headers or {})
            if self.token:
                outgoing["Authorization"] = "Bearer " + self.token
            if value is not None:
                data = json.dumps(value).encode()
                outgoing["Content-Type"] = "application/json"
            connection.request(method, path, body=data, headers=outgoing)
            response = connection.getresponse()
            raw = response.read()
            return response.status, dict(response.getheaders()), raw
        finally:
            connection.close()

    def json(self, method, path, value=None):
        status, headers, raw = self.request(method, path, value=value)
        if status >= 400:
            raise RuntimeError(f"{path}: HTTP {status}: {raw.decode(errors='replace')}")
        return json.loads(raw)


def sync(client, paths, state_dir, media_metadata=None):
    state_path = state_dir / "session.json"
    state = json.loads(state_path.read_text()) if state_path.exists() else {"pending": {}, "completed": {}}
    state.setdefault("sources", {})
    state.setdefault("waiting", [])
    lock, stop = threading.Lock(), threading.Event()

    def save():
        durable_write(state_path, json.dumps(state, indent=2).encode())

    def collector():
        while not stop.is_set():
            with lock:
                pending = dict(state["pending"])
            for bid, entry in pending.items():
                if stop.is_set():
                    break
                status = client.json("GET", "/sync/status?batch_id=" + bid)
                if status["state"] == "failed":
                    raise RuntimeError(f"Batch {bid} failed: {status['error']}")
                if status["state"] not in ("ready", "cleanup_pending", "acked"):
                    continue
                receipt = state_dir / "receipts" / (bid + ".json")
                if receipt.exists():
                    digest = json.loads(receipt.read_text())["delta_sha256"]
                elif status["state"] == "ready":
                    code, headers, raw = client.request("GET", "/sync/pull-delta?batch_id=" + bid)
                    if code != 200:
                        continue
                    digest = hashlib.sha256(raw).hexdigest()
                    if digest != {k.lower():v for k,v in headers.items()}.get("x-delta-sha256"):
                        raise RuntimeError("Delta checksum mismatch")
                    payload = json.loads(raw)
                    if payload["protocol_version"] != 3 or payload["schema_version"] != 2:
                        raise RuntimeError("Unsupported result contract")
                    # Android replaces this durable file with a transactional Room import.
                    durable_write(state_dir / "deltas" / (bid + ".json"), raw)
                    durable_write(receipt, json.dumps({"batch_id": bid, "delta_sha256": digest}).encode())
                else:
                    raise RuntimeError(f"Missing durable local receipt for batch {bid}")
                ack = client.json("POST", "/sync/ack", {"batch_id": bid, "delta_sha256": digest})
                if ack.get("cleaned"):
                    with lock:
                        for item in entry.get("files", [entry]):
                            state["completed"][item["file_hash"]] = bid
                        for source_hash, source in state["sources"].items():
                            if all(key in state["completed"] for key in source["segment_hashes"]):
                                state["completed"][source_hash] = "all_segments_imported"
                        state["pending"].pop(bid, None)
                        save()
                    print(f"Imported and acknowledged {bid}", flush=True)
            stop.wait(1)

    # Persist the entire unsent backlog. A crash after sealing a partial batch must
    # not forget the file that did not fit, even when restarted with no paths.
    metadata = media_metadata or {}
    with lock:
        known_paths = {item["path"] for item in state["waiting"]}
        known_paths.update(item["path"] for entry in state["pending"].values() for item in entry.get("files", [entry]))
        for path in paths:
            item = {"path": str(path), "media_type": media_type(path), "total_bytes": path.stat().st_size,
                **metadata.get(str(path), {})}
            if item["path"] not in known_paths:
                state["waiting"].append(item)
                known_paths.add(item["path"])
        state["waiting"].sort(key=lambda item: item["media_type"] == "video")
        save()

    with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
        collecting = pool.submit(collector)
        try:
            waiting = deque(state["waiting"])
            with lock:
                resumes = deque(state["pending"].items())
            first = not bool(resumes)
            while resumes or waiting:
                previous = resumes.popleft() if resumes else None
                if not previous:
                    with lock:
                        slots = len(state["pending"])
                    if slots >= 15:
                        if collecting.done():
                            collecting.result()
                        stop.wait(1)
                        continue
                # Skip known completed inputs before opening another server batch.
                if not previous:
                    head = waiting[0]
                    if "file_hash" not in head:
                        with Path(head["path"]).open("rb") as source:
                            head["file_hash"] = hashlib.file_digest(source, "sha256").hexdigest()
                    with lock:
                        known = head["file_hash"] in state["completed"]
                        if known:
                            waiting.popleft()
                        state["waiting"] = list(waiting)
                        save()
                    if known:
                        continue
                bid = previous[0] if previous else "phone_" + uuid.uuid4().hex
                while True:
                    code, response_headers, raw = client.request("POST", "/sync/handshake",
                        value={"batch_id": bid, "device_id": "reference-phone", "protocol_version": 3})
                    if code == 429:
                        if collecting.done():
                            collecting.result()
                        retry = {k.lower():v for k,v in response_headers.items()}.get("retry-after", "2")
                        stop.wait(min(10, float(retry)))
                        continue
                    if code != 200:
                        raise RuntimeError(f"Handshake failed: HTTP {code}: {raw.decode(errors='replace')}")
                    handshake = json.loads(raw)
                    break
                if not previous:
                    policy = handshake.get("media_scheduling", {"image_group_items": 8, "video_group_items": 1})
                    max_file = handshake["max_file_bytes"]
                    head = waiting[0]
                    if head["total_bytes"] > max_file:
                        if head["media_type"] != "video":
                            raise ValueError("Image exceeds the PC file budget; it cannot be silently resized")
                        from scripts.split_video import split_video
                        original = Path(head["path"])
                        source_hash = head["file_hash"]
                        parts = split_video(original, state_dir / "segments" / source_hash,
                            min(max_file, handshake.get("oversized_media", {}).get("segment_target_bytes", handshake["upload_buffer"]["recommended_batch_bytes"])))
                        waiting.popleft()
                        waiting.extendleft(reversed(parts["items"]))
                        with lock:
                            state["sources"][source_hash] = {"path": str(original),
                                "segment_hashes": [item["file_hash"] for item in parts["items"]]}
                            state["waiting"] = list(waiting)
                            save()
                    advised = policy.get(waiting[0]["media_type"] + "_batch_bytes", handshake["upload_buffer"]["recommended_batch_bytes"])
                    budget = min(handshake["max_batch_bytes"], max(waiting[0]["total_bytes"], advised))
                    files = take_batch(waiting, policy, budget, first=first)
                    first = False
                    for item in files:
                        if "file_hash" not in item:
                            with Path(item["path"]).open("rb") as source:
                                item["file_hash"] = hashlib.file_digest(source, "sha256").hexdigest()
                        item.setdefault("input_kind", "original")
                    with lock:
                        active_hashes = {item["file_hash"] for entry in state["pending"].values() for item in entry.get("files", [entry])}
                        files = [item for item in files if item["file_hash"] not in state["completed"] and item["file_hash"] not in active_hashes]
                        state["pending"][bid] = {"files": files}
                        state["waiting"] = list(waiting)
                        save()
                else:
                    files = previous[1].get("files", [previous[1]])
                    for item in files:
                        item.setdefault("media_type", media_type(item["path"]))
                        item.setdefault("input_kind", "original")
                        item.setdefault("total_bytes", Path(item["path"]).stat().st_size)
                if handshake["state"] != "uploading":
                    continue
                manifest = [{k: v for k, v in item.items() if k not in ("path", "total_bytes")} for item in files]
                plan = client.json("POST", "/sync/plan", {"media_items": manifest})
                completed = []
                for index, (item, media, planned) in enumerate(zip(files, manifest, plan["items"])):
                    path, file_hash = Path(item["path"]), item["file_hash"]
                    offset = handshake["file_offsets"].get(file_hash, {}).get("bytes_received", 0)
                    with path.open("rb") as source:
                        source.seek(offset)
                        while planned["needs_upload"] and offset < item["total_bytes"]:
                            chunk = source.read(handshake["max_chunk_bytes"])
                            code, response_headers, raw = client.request("POST", "/sync/upload-drafts", data=chunk, headers={
                                "Content-Type": "application/octet-stream", "X-Batch-Id": bid, "X-File-Hash": file_hash,
                                "X-Byte-Offset": str(offset), "X-Total-Bytes": str(item["total_bytes"]), "X-Payload-Sha256": file_hash,
                                "X-Input-Kind": item["input_kind"],
                                **({"X-Source-File-Hash": item["video_segment"]["source_file_hash"]} if item["input_kind"] == "original_segment" else {})})
                            if code in (429, 413) and offset == 0 and completed:
                                detail = json.loads(raw).get("detail", {})
                                if isinstance(detail, dict) and detail.get("code") in ("upload_buffer_full", "batch_exceeds_buffer"):
                                    # Seal completed files before retrying this file in a later batch.
                                    waiting.extendleft(reversed(files[index:]))
                                    with lock:
                                        state["pending"][bid]["files"] = files[:index]
                                        state["waiting"] = list(waiting)
                                        save()
                                    break
                            if code in (429, 507):
                                if collecting.done():
                                    collecting.result()
                                retry = {k.lower():v for k,v in response_headers.items()}.get("retry-after", "2")
                                stop.wait(min(10, float(retry)))
                                source.seek(offset)
                                continue
                            if code != 200:
                                raise RuntimeError(f"Upload failed: HTTP {code}: {raw.decode(errors='replace')}")
                            offset = json.loads(raw)["bytes_received"]
                    if planned["needs_upload"] and offset < item["total_bytes"]:
                        break
                    completed.append(media)
                client.json("POST", "/sync/trigger-upgrade", {"batch_id": bid, "media_items": completed})
                print(f"Queued {len(completed)} homogeneous media items; uploading ahead", flush=True)
            while True:
                if collecting.done():
                    collecting.result()
                with lock:
                    if not state["pending"]:
                        break
                stop.wait(1)
        finally:
            stop.set()
            collecting.result()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--tls-sha256", required=True)
    parser.add_argument("--pin", help="Exchange a pairing PIN, save the token privately, then exit")
    parser.add_argument("--state-dir", type=Path, default=Path("phone-sync-state"))
    parser.add_argument("paths", nargs="*", type=Path)
    args = parser.parse_args()
    client = SyncClient(args.url, args.tls_sha256, os.environ.get("PHONE_SYNC_TOKEN", ""))
    if args.pin:
        paired = client.json("POST", "/pair/exchange-pin", {"pin": args.pin})
        durable_write(args.state_dir / "pairing.json", json.dumps(paired, indent=2).encode())
        print("Pairing saved in pairing.json. Keep it private and put its token in PHONE_SYNC_TOKEN.")
        return
    if not client.token:
        raise ValueError("Set PHONE_SYNC_TOKEN from the pairing response")
    sync(client, [path.resolve(strict=True) for path in args.paths], args.state_dir)


if __name__ == "__main__":
    main()
