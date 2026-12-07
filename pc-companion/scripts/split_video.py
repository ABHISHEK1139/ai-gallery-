"""Create independently decodable, stream-copy parts; never re-encode an original."""
import argparse
import hashlib
import json
import subprocess
import tempfile
from itertools import zip_longest
from pathlib import Path

from ai_gallery_pc.stage_worker import ffmpeg_executable


def digest_file(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def packet_records(path):
    import av
    packets = {"video": [], "audio": []}
    with av.open(str(path), metadata_errors="replace") as source:
        primary = {"video": source.streams.video[0].index}
        if source.streams.audio:
            primary["audio"] = source.streams.audio[0].index
        for packet in source.demux():
            kind = packet.stream.type
            if kind in primary and packet.stream.index == primary[kind] and packet.pts is not None and packet.size:
                packets[kind].append((hashlib.sha256(bytes(packet)).digest(), float(packet.pts * packet.time_base)))
    return packets


def verify_frames(source_path, parts):
    """Reject open-GOP dependencies, missing frames and altered decoded pixels."""
    import av
    def frames(path):
        with av.open(str(path), metadata_errors="replace") as source:
            for frame in source.decode(video=0):
                if frame.pts is None or frame.is_corrupt:
                    raise ValueError("Segment has corrupt frames or missing presentation timestamps")
                yield hashlib.sha256(frame.to_ndarray(format="rgb24").tobytes()).digest(), float(frame.pts * frame.time_base)
    original = frames(source_path)
    starts, ends = [], []
    try:
        for part in parts:
            first, last = None, None
            for digest, _ in frames(part):
                before = next(original, None)
                if before is None or digest != before[0]:
                    raise ValueError("Lossless segments do not reproduce the original decoded frames; codec requires boundary context. Use a larger segment budget or an explicit analysis proxy.")
                first = before[1] if first is None else first
                last = before[1]
            if first is None:
                raise ValueError("Segment has no independently decodable video frames")
            starts.append(first)
            ends.append(last)
        if next(original, None) is not None:
            raise ValueError("Segmented video is missing original frames")
        return starts, ends
    finally:
        original.close()


def split_video(path, destination, max_bytes, target_bytes=None):
    """Bound each part by bytes, retain packet-derived source offsets, or fail explicitly.

    A single indivisible GOP can exceed the budget. That requires a larger explicit
    budget or a user-selected proxy, not an infinite upload retry or hidden transcode.
    """
    import av
    path, destination = Path(path).resolve(), Path(destination).resolve()
    if max_bytes <= 0:
        raise ValueError("max_bytes must be positive")
    destination.mkdir(parents=True, exist_ok=True)
    source_hash = digest_file(path)
    manifest_path = destination / "segments.json"
    if manifest_path.exists():
        previous = json.loads(manifest_path.read_text(encoding="utf-8"))
        if previous.get("manifest_version") == 2 and previous["source_file_hash"] == source_hash and all(
                Path(item["path"]).is_file() and Path(item["path"]).stat().st_size <= max_bytes
                and digest_file(Path(item["path"])) == item["file_hash"] for item in previous["items"]):
            return previous
        raise ValueError("Segment output already exists with different inputs or limits; use a new directory")
    with av.open(str(path), metadata_errors="replace") as source:
        frame = next(source.decode(video=0), None)
        if frame is None or frame.pts is None:
            raise ValueError("Cannot establish the original display timeline")
        origin = float(frame.pts * frame.time_base)
        duration = float(source.duration / av.time_base) if source.duration else None
    target = min(max_bytes, target_bytes or max_bytes // 2)
    seconds = min(120.0, max(0.1, (duration or 120) * target / max(1, path.stat().st_size)))
    with tempfile.TemporaryDirectory(prefix="stream-copy-", dir=destination) as temporary:
        scratch = Path(temporary)
        for attempt in range(12):
            for part in scratch.glob("part-*.mkv"):
                part.unlink()
            command = [ffmpeg_executable(), "-v", "error", "-nostdin", "-i", str(path),
                "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-f", "segment",
                "-segment_time", str(seconds), "-reset_timestamps", "1", str(scratch / "part-%06d.mkv")]
            done = subprocess.run(command, capture_output=True, text=True, timeout=3600)
            if done.returncode:
                raise ValueError("Lossless segmentation failed: " + done.stderr[-1000:])
            parts = sorted(scratch.glob("part-*.mkv"))
            if parts and all(part.stat().st_size <= max_bytes for part in parts):
                break
            seconds /= 2
        else:
            raise ValueError("A lossless keyframe segment cannot fit the buffer; do not retry unchanged. Use a larger explicit buffer or an approved analysis proxy.")
        records = [packet_records(part) for part in parts]
        original_records = packet_records(path)
        offsets = [{} for _ in parts]
        # Compare the complete ordered packet sequences. Repeated silent audio
        # packets are common, so matching just the first packet is ambiguous.
        for kind in ("video", "audio"):
            copied = (record for group in records for record in group[kind])
            if any(before is None or after is None or before[0] != after[0]
                    for before, after in zip_longest(original_records[kind], copied)):
                raise ValueError("Stream copy changed or omitted encoded packets; this codec/container cannot use the verified lossless path")
            cursor = 0
            for index, group in enumerate(records):
                if group[kind]:
                    offsets[index][kind] = original_records[kind][cursor][1] - origin
                    cursor += len(group[kind])
        starts, ends = verify_frames(path, parts)
        items = []
        for index, part in enumerate(parts):
            with av.open(str(part), metadata_errors="replace") as media:
                local_duration = float(media.duration / av.time_base) if media.duration else None
            if not local_duration:
                raise ValueError("Cannot establish segment duration")
            start = starts[index] - origin
            end = starts[index + 1] - origin if index + 1 < len(parts) else max(duration or 0, ends[index] - origin + 0.001)
            timeline = {"source_file_hash": source_hash, "index": index, "count": len(parts),
                "source_start_sec": round(start, 6), "source_end_sec": round(end, 6)}
            if "audio" in offsets[index]:
                with av.open(str(part), metadata_errors="replace") as media:
                    first_audio = next(media.decode(audio=0))
                    delay = float(first_audio.pts * first_audio.time_base) - records[index]["audio"][0][1]
                timeline["source_audio_start_sec"] = round(offsets[index]["audio"] + delay, 6)
            output = destination / part.name
            if output.exists():
                raise ValueError("Refusing to overwrite existing segment: " + str(output))
            part.replace(output)
            items.append({"path": str(output), "file_hash": digest_file(output), "media_type": "video",
                "input_kind": "original_segment", "total_bytes": output.stat().st_size, "video_segment": timeline})
    manifest = {"source_file_hash": source_hash, "source_path": str(path), "encoding": "stream_copy",
        "max_segment_bytes": max_bytes, "items": items, "merge_results_by": "source_file_hash",
        "boundary_context": "independent_segments", "decoded_frames_identical": True,
        "encoded_primary_av_packets_identical": True, "manifest_version": 2}
    temporary_manifest = manifest_path.with_suffix(".tmp")
    temporary_manifest.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    temporary_manifest.replace(manifest_path)
    return manifest


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--max-bytes", type=int, default=256 * 1024 ** 2)
    args = parser.parse_args()
    result = split_video(args.path, args.output, args.max_bytes)
    print(json.dumps({"manifest": str(args.output / "segments.json"), "parts": len(result["items"])}))
