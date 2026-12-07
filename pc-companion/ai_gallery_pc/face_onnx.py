"""Antelopev2 SCRFD + ArcFace inference without InsightFace's Windows C++ build dependency.

Weights are supplied separately. No model is downloaded implicitly.
"""
import os
from pathlib import Path
from types import SimpleNamespace

import cv2
import numpy as np


def nms(boxes, scores, threshold=0.4):
    order = np.argsort(scores)[::-1]
    keep = []
    while order.size:
        i = int(order[0])
        keep.append(i)
        if order.size == 1:
            break
        rest = order[1:]
        tl = np.maximum(boxes[i, :2], boxes[rest, :2])
        br = np.minimum(boxes[i, 2:], boxes[rest, 2:])
        intersection = np.prod(np.maximum(0, br - tl), axis=1)
        areas = np.prod(np.maximum(0, boxes[:, 2:] - boxes[:, :2]), axis=1)
        overlaps = intersection / np.maximum(1e-9, areas[i] + areas[rest] - intersection)
        order = rest[overlaps <= threshold]
    return keep


class AntelopeFaces:
    def __init__(self, directory, intra_op_threads=None, providers=None):
        import onnxruntime as ort
        directory = Path(directory)
        detector = directory / "scrfd_10g_bnkps.onnx"
        recognizer = directory / "glintr100.onnx"
        if not detector.is_file() or not recognizer.is_file():
            raise FileNotFoundError("Supply licensed scrfd_10g_bnkps.onnx and glintr100.onnx in models/models/antelopev2")
        options = ort.SessionOptions()
        default_threads = max(4, min(12, os.cpu_count() or 8))
        options.intra_op_num_threads = int(intra_op_threads or default_threads)
        options.inter_op_num_threads = 1
        # Suppress repeated VerifyOutputSizes warnings when glintr100 runs with dynamic batch > 1.
        options.log_severity_level = 3
        chosen_providers = list(providers or ["CPUExecutionProvider"])
        self.detector = ort.InferenceSession(str(detector), sess_options=options, providers=chosen_providers)
        self.recognizer = ort.InferenceSession(str(recognizer), sess_options=options, providers=chosen_providers)
        self._rec_input_name = self.recognizer.get_inputs()[0].name

    def _recognize_batch(self, aligned_blobs):
        if not aligned_blobs:
            return []
        if len(aligned_blobs) > 1:
            try:
                batch = np.stack(aligned_blobs, axis=0)
                raw = np.asarray(self.recognizer.run(None, {self._rec_input_name: batch})[0])
                if raw.shape[0] == len(aligned_blobs) and raw.shape[1] == 512:
                    return [row.reshape(-1) for row in raw]
            except Exception:
                pass
        return [
            np.asarray(self.recognizer.run(None, {self._rec_input_name: blob[None, ...]})[0]).reshape(-1)
            for blob in aligned_blobs
        ]

    def get(self, image, should_embed=None):
        height, width = image.shape[:2]
        scale = min(640 / width, 640 / height)
        resized = cv2.resize(image, (max(1, int(width * scale)), max(1, int(height * scale))))
        canvas = np.zeros((640, 640, 3), dtype=np.uint8)
        canvas[:resized.shape[0], :resized.shape[1]] = resized
        blob = cv2.dnn.blobFromImage(canvas, 1 / 128, (640, 640), (127.5, 127.5, 127.5), swapRB=True)
        outputs = self.detector.run(None, {self.detector.get_inputs()[0].name: blob})
        if len(outputs) != 9:
            raise RuntimeError("Expected antelopev2 SCRFD detector with nine outputs")
        boxes, scores, landmarks = [], [], []
        for index, stride in enumerate((8, 16, 32)):
            score = np.asarray(outputs[index]).reshape(-1)
            distances = np.asarray(outputs[index + 3]).reshape(-1, 4) * stride
            points = np.asarray(outputs[index + 6]).reshape(-1, 10) * stride
            grid = np.stack(np.mgrid[:640 // stride, :640 // stride][::-1], axis=-1).astype(np.float32) * stride
            centers = np.repeat(grid.reshape(-1, 2), 2, axis=0)
            selected = np.where(score >= 0.65)[0]
            for candidate in selected:
                cx, cy = centers[candidate]
                left, top, right, bottom = distances[candidate]
                boxes.append([cx - left, cy - top, cx + right, cy + bottom])
                landmarks.append((points[candidate].reshape(5, 2) + centers[candidate]) / scale)
                scores.append(float(score[candidate]))
        if not boxes:
            return []
        boxes = np.asarray(boxes, dtype=np.float32) / scale
        keep = nms(boxes, np.asarray(scores))
        destination = np.array([[38.2946, 51.6963], [73.5318, 51.5014], [56.0252, 71.7366], [41.5493, 92.3655], [70.7299, 92.2041]], dtype=np.float32)
        pending_embed = []
        embed_blobs = []
        reused_faces = []
        for candidate in keep:
            bbox = boxes[candidate]
            det_score = scores[candidate]
            if should_embed is not None:
                reused_vec = should_embed(bbox, det_score)
                if reused_vec is not None:
                    reused_faces.append(SimpleNamespace(bbox=bbox, det_score=det_score, normed_embedding=np.asarray(reused_vec, dtype=np.float32)))
                    continue
            matrix, _ = cv2.estimateAffinePartial2D(np.asarray(landmarks[candidate], dtype=np.float32), destination, method=cv2.LMEDS)
            if matrix is None:
                continue
            aligned = cv2.warpAffine(image, matrix, (112, 112), borderValue=0)
            tensor = cv2.dnn.blobFromImage(aligned, 1 / 127.5, (112, 112), (127.5, 127.5, 127.5), swapRB=True)[0]
            pending_embed.append((bbox, det_score))
            embed_blobs.append(tensor)
        faces = list(reused_faces)
        for (bbox, det_score), vector in zip(pending_embed, self._recognize_batch(embed_blobs)):
            norm = np.linalg.norm(vector)
            if vector.size != 512 or not np.isfinite(norm) or norm < 1e-8:
                raise RuntimeError("ArcFace returned an invalid signature")
            faces.append(SimpleNamespace(bbox=bbox, det_score=det_score, normed_embedding=vector / norm))
        return faces
