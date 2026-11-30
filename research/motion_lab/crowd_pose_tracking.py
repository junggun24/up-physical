"""Associate per-frame COCO pose proposals without access to annotated identities."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from scipy.optimize import linear_sum_assignment


TORSO = (5, 6, 11, 12)
MIN_CONFIDENCE = .3


def _geometry(pose):
    torso = pose[list(TORSO)]
    good = torso[:, 2] >= MIN_CONFIDENCE
    present = pose[:, 2] >= MIN_CONFIDENCE
    core = torso[good, :2] if good.sum() >= 2 else pose[present, :2]
    if len(core) == 0:
        raise ValueError('pose proposal has no confident landmarks')
    span = np.ptp(core, axis=0)
    return core.mean(axis=0), max(float(np.linalg.norm(span)), 12.0)


def _validate(proposals):
    p = np.asarray(proposals, dtype=np.float64)
    if (p.ndim != 3 or p.shape[1:] != (17, 3)
            or not np.isfinite(p).all() or ((p[..., 2] < 0) | (p[..., 2] > 1)).any()):
        raise ValueError('finite COCO 17-joint proposals and confidence in [0, 1] required')
    return p


def suppress_pose_duplicates(proposals, scores, threshold=.14):
    """Keep overlapping people if their reliable joint locations disagree."""
    poses = _validate(proposals)
    scores = np.asarray(scores, dtype=np.float64)
    if scores.shape != (len(poses),) or not np.isfinite(scores).all() or threshold <= 0:
        raise ValueError('each proposal requires a finite ranking score and positive threshold')
    scales = [_geometry(p)[1] for p in poses]
    selected = []
    for idx in np.argsort(-scores, kind='stable'):
        for other in selected:
            common = (poses[idx, :, 2] >= MIN_CONFIDENCE) & (poses[other, :, 2] >= MIN_CONFIDENCE)
            if int(common.sum()) < 5:
                continue
            delta = poses[idx, common, :2] - poses[other, common, :2]
            if np.median(np.linalg.norm(delta, axis=-1)) <= threshold * min(scales[idx], scales[other]):
                break
        else:
            selected.append(idx)
    return np.asarray(selected, dtype=np.int64)


@dataclass
class _Track:
    assignments: np.ndarray
    frame: int
    center: np.ndarray
    scale: float
    pose: np.ndarray
    velocity: np.ndarray

    def update(self, frame, proposal, geometry, times, index):
        xy, size = geometry
        elapsed = float(times[frame] - times[self.frame]) * 1e-6
        instantaneous = (xy - self.center) / elapsed
        self.velocity = .55 * self.velocity + .45 * instantaneous
        self.velocity *= min(1.0, 8 * size / max(np.linalg.norm(self.velocity), 1e-6))
        self.frame, self.center, self.scale, self.pose = frame, xy, size, proposal
        self.assignments[frame] = index

    def cost(self, proposal, geometry, elapsed):
        xy, size = geometry
        step = self.velocity * elapsed
        step *= min(1.0, .8 * self.scale / max(np.linalg.norm(step), 1e-6))
        distance = np.linalg.norm(xy - (self.center + step)) / max(size, self.scale)
        resize = abs(np.log(size / self.scale))
        if distance > .78 + 1.1 * elapsed or resize > .82:
            return 1_000.0
        common = (proposal[:, 2] >= MIN_CONFIDENCE) & (self.pose[:, 2] >= MIN_CONFIDENCE)
        previous = (self.pose[common, :2] - self.center) / self.scale
        current = (proposal[common, :2] - xy) / size
        shape = np.median(np.linalg.norm(current - previous, axis=-1)) if common.sum() >= 5 else .3
        return distance + .30 * resize + .32 * shape + .16 * elapsed


def link_pose_proposals(proposals, timestamps_us, *, max_gap_us=420_000):
    """Return one proposal index per frame and track, with -1 for a missing detection."""
    timestamps = np.asarray(timestamps_us, dtype=np.int64)
    if (timestamps.shape != (len(proposals),) or (np.diff(timestamps) <= 0).any()
            or max_gap_us <= 0):
        raise ValueError('aligned increasing video timestamps and positive maximum gap required')
    tracks = []
    for frame, items in enumerate(proposals):
        detections = _validate(items)
        geometry = [_geometry(pose) for pose in detections]
        active = [t for t in tracks if timestamps[frame] - timestamps[t.frame] <= max_gap_us]
        assigned = set()
        if active and len(detections):
            cost = np.array([[track.cost(pose, info, (timestamps[frame] - timestamps[track.frame]) * 1e-6)
                              for pose, info in zip(detections, geometry, strict=True)]
                             for track in active])
            rows, columns = linear_sum_assignment(cost)
            for row, column in zip(rows, columns, strict=True):
                if cost[row, column] > 1.25:
                    continue
                active[row].update(frame, detections[column], geometry[column], timestamps, column)
                assigned.add(column)
        for index, (pose, (xy, size)) in enumerate(zip(detections, geometry, strict=True)):
            if index in assigned:
                continue
            indices = np.full(len(timestamps), -1, dtype=np.int64)
            indices[frame] = index
            tracks.append(_Track(indices, frame, xy, size, pose, np.zeros(2)))
    return [t.assignments for t in tracks]
