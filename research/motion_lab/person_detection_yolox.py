"""Pinned OpenCV Zoo YOLOX-S person detector, native RGB input only.

Arithmetic follows the audited Apache-2.0 OpenCV Zoo YOLOX implementation:
640 top-left RGB letterbox114; raw 0..255; strides8/16/32; class argmax
before batched NMS. No pose, identity, timestamps, or last-result state.
"""
from pathlib import Path
import hashlib
import cv2
import numpy as np

MODEL_SHA256 = 'c5c2d13e59ae883e6af3b45daea64af4833a4951c92d116ec270d9ddbe998063'
YOLOX_SHA = MODEL_SHA256
MODEL_BYTES = 35_858_002


def prepare_rgb(rgb):
    if (not isinstance(rgb, np.ndarray) or rgb.dtype != np.uint8 or
            rgb.ndim != 3 or rgb.shape[2] != 3 or
            min(rgb.shape[:2]) < 16 or max(rgb.shape[:2]) > 4096):
        raise ValueError('bounded native uint8 RGB required')
    h, w = rgb.shape[:2]
    ratio = min(640 / h, 640 / w)
    rw, rh = int(w * ratio), int(h * ratio)
    image = np.full((640, 640, 3), 114, np.float32)
    image[:rh, :rw] = cv2.resize(rgb, (rw, rh), interpolation=cv2.INTER_LINEAR)
    return np.ascontiguousarray(image.transpose(2, 0, 1)[None]), ratio


def decode_person_output(raw, native_shape, ratio):
    h, w = native_shape
    if not (16 <= min(h, w) and max(h, w) <= 4096 and
            np.isfinite(ratio) and ratio == min(640 / h, 640 / w)):
        raise ValueError('invalid native geometry')
    raw = np.asarray(raw)
    if raw.shape != (8400, 85) or not np.isfinite(raw).all():
        raise ValueError('invalid official YOLOX tensor')
    grids, strides = [], []
    for stride in (8, 16, 32):
        size = 640 // stride
        xx, yy = np.meshgrid(np.arange(size), np.arange(size))
        grids.append(np.stack([xx, yy], -1).reshape(-1, 2))
        strides.append(np.full((size * size, 1), stride))
    grid = np.concatenate(grids).astype(np.float32)
    stride = np.concatenate(strides).astype(np.float32)
    centers = (raw[:, :2] + grid) * stride
    with np.errstate(over='ignore', invalid='ignore'):
        sizes = np.exp(raw[:, 2:4]) * stride
    xywh = np.c_[centers - sizes / 2, sizes]
    all_scores = raw[:, 4:5] * raw[:, 5:]
    if not np.isfinite(xywh).all() or not np.isfinite(all_scores).all():
        raise ValueError('nonfinite decoded YOLOX geometry')
    labels, scores = all_scores.argmax(1), all_scores.max(1)
    keep = cv2.dnn.NMSBoxesBatched(xywh.tolist(), scores.tolist(), labels.tolist(), .3, .5)
    result = []
    for index in np.asarray(keep).reshape(-1):
        if labels[index] != 0:
            continue
        x, y, bw, bh = xywh[index] / ratio
        box = np.array([x, y, x + bw, y + bh])
        box[[0, 2]] = box[[0, 2]].clip(0, w)
        box[[1, 3]] = box[[1, 3]].clip(0, h)
        if (box[2:] <= box[:2]).any():
            continue
        result.append({'bbox_xyxy': box.tolist(), 'score': float(scores[index]), 'category': 'person'})
    return sorted(result, key=lambda item: item['score'], reverse=True)[:5]


class YoloXPersonDetector:
    def __init__(self, model_path, *, score_threshold=.3, nms_threshold=.5, max_results=5):
        if (score_threshold, nms_threshold, max_results) != (.3, .5, 5):
            raise ValueError('fixed audited detector thresholds required')
        path = Path(model_path)
        if path.stat().st_size != MODEL_BYTES or hashlib.sha256(path.read_bytes()).hexdigest() != MODEL_SHA256:
            raise ValueError('pinned official YOLOX asset SHA mismatch')
        self.net = cv2.dnn.readNet(str(path))
        self.net.setPreferableBackend(cv2.dnn.DNN_BACKEND_OPENCV)
        self.net.setPreferableTarget(cv2.dnn.DNN_TARGET_CPU)

    def __call__(self, rgb):
        blob, ratio = prepare_rgb(rgb)
        self.net.setInput(blob)
        raw = self.net.forward(self.net.getUnconnectedOutLayersNames())[0][0].copy()
        return decode_person_output(raw, rgb.shape[:2], ratio)
