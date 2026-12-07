# Separate photo/video scheduling and oversized sources

Homogeneous photo-first then video scheduling (default 64 photos / 256 MiB and 8 videos / 1 GiB; fast small first batch of <= 8 photos or 1 video). Covers upload-ahead pipelining with concurrent delta import & acknowledgment, 429 buffer backpressure prefix sealing, `413 file_exceeds_buffer` detection, and lossless `original_segment` timeline mapping & source-level revocation.
