"""Refine monocular 3D playback using the same timestamped 2D observations as inference."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from .lifter_motion_review import smooth_motion

TORSO_JOINTS = (1, 4, 11, 14)
END_JOINTS = ((3, 2), (6, 5), (13, 12), (16, 15))
SCREEN_AXES = np.array([1., -1.])
MIN_CONFIDENCE = .55
SPEED_FOR_HALF_SMOOTHING = 2.0  # Torso lengths per second.


@dataclass(frozen=True)
class RefinementInfo:
    temporal_weights: np.ndarray
    anchor_weights: np.ndarray
    rejected_observations: np.ndarray


def _projection(pose, image, observed):
    ids = np.asarray(TORSO_JOINTS)[observed[list(TORSO_JOINTS)]]
    if len(ids) < 3:
        return None
    local = pose[ids, :2] * SCREEN_AXES
    pixels = image[ids]
    origin = local.mean(axis=0)
    center = pixels.mean(axis=0)
    centered = local - origin
    squared = np.square(centered).sum()
    scale = np.sum(centered * (pixels - center)) / max(1e-9, squared)
    if scale <= 0:
        return None
    error = np.linalg.norm(centered * scale + center - pixels, axis=-1).mean()
    return scale, origin, center, error


def _stationary_ankle_anchors(points, visible, spans, part, rejected):
    for joint in (3, 6):
        original = points[:, joint].copy()
        for i in np.flatnonzero(visible[:, joint]):
            neighborhood = np.arange(max(0, i - 4), min(len(points), i + 5))
            neighbors = neighborhood[(part[neighborhood] == part[i]) & (neighborhood != i)
                                     & visible[neighborhood, joint]]
            if len(neighbors) < 4 or not np.isfinite(spans[i]):
                continue
            center = np.median(original[neighbors], axis=0)
            inliers = neighbors[np.linalg.norm(original[neighbors] - center, axis=-1) <= .14 * spans[i]]
            if (len(inliers) >= 4 and (inliers < i).any() and (inliers > i).any()
                    and np.linalg.norm(original[i] - center) > .28 * spans[i]):
                points[i, joint] = np.median(original[inliers], axis=0)
                rejected[i, joint] = True


def refine_observed_motion(prediction, image_xy, confidence, timestamps_us, tracking_state):
    """Suppress smoothing when observed joints move quickly and keep the current image track.

    Operates on pelvis-relative 17-joint positions. The screen constraint changes
    X/Y using a torso-only fit, with a 3D limb-length limit on large corrections.
    The filter respects loss/reacquisition boundaries and never restores a full
    pose or supplies an image anchor for an unobserved joint.
    """
    pose = np.asarray(prediction, dtype=np.float64)
    points = np.asarray(image_xy, dtype=np.float64).copy()
    conf = np.asarray(confidence, dtype=np.float64)
    time = np.asarray(timestamps_us, dtype=np.float64)
    state = np.asarray(tracking_state)
    if (pose.ndim != 3 or pose.shape[1:] != (17, 3) or points.shape != pose.shape[:-1] + (2,)
            or conf.shape != pose.shape[:-1] or time.shape != pose.shape[:1] or state.shape != time.shape
            or not np.isfinite(time).all() or (np.diff(time) <= 0).any()
            or not np.isfinite(conf).all() or ((conf < 0) | (conf > 1)).any()):
        raise ValueError('aligned pose, 2D observations, confidence and increasing source clock required')

    available = (state > 0) & np.isfinite(pose).all(axis=(1, 2))
    observed = (conf >= MIN_CONFIDENCE) & available[:, None] & np.isfinite(points).all(axis=-1)
    temporal = np.zeros_like(conf)
    anchors = np.zeros_like(conf)
    rejected = np.zeros_like(observed)
    info = RefinementInfo(temporal, anchors, rejected)
    if len(time) < 2:
        return pose.copy(), info

    dt = np.diff(time) / 1e6
    continuous = (available[1:] & available[:-1] & (state[1:] != 2) & (dt <= 1.5 * np.median(dt)))
    part = np.r_[0, (~continuous).cumsum()]
    hips = points[:, [1, 4]].mean(axis=1)
    shoulders = points[:, [11, 14]].mean(axis=1)
    spans = np.linalg.norm(hips - shoulders, axis=-1)
    torso_present = observed[:, TORSO_JOINTS].all(axis=1) & (spans >= 12)
    spans[~torso_present] = np.nan
    _stationary_ankle_anchors(points, observed, spans, part, rejected)

    # Pelvis-relative image speed discounts camera pan. Use both incident edges
    # so an extremum is protected even when centered differencing is near zero.
    relative = points - hips[:, None]
    delta = np.linalg.norm(np.diff(relative, axis=0), axis=-1)
    valid_edge = (continuous & torso_present[1:] & torso_present[:-1])[:, None] & observed[1:] & observed[:-1]
    body_per_second = np.divide(delta, dt[:, None] * ((spans[1:] + spans[:-1]) / 2)[:, None],
                               out=np.zeros_like(delta), where=valid_edge)
    speed = np.maximum(np.pad(body_per_second, ((1, 0), (0, 0))),
                       np.pad(body_per_second, ((0, 1), (0, 0))))
    temporal[available] = 1 / (1 + np.square(speed[available] / SPEED_FOR_HALF_SMOOTHING))
    smooth = smooth_motion(pose, time, state, 'gaussian', 3)
    output = pose + temporal[..., None] * (smooth - pose)

    limb_limits = {}
    for joint, parent in END_JOINTS:
        lengths = np.linalg.norm(pose[available, joint] - pose[available, parent], axis=-1)
        limb_limits[joint] = float(np.quantile(lengths, .75) * 1.35) if len(lengths) else 0

    for i in np.flatnonzero(available):
        fit = _projection(output[i], points[i], observed[i])
        raw_fit = _projection(pose[i], points[i], observed[i])
        if raw_fit is not None and (fit is None or fit[3] > raw_fit[3] * 1.5 + 2):
            output[i, TORSO_JOINTS, :] = pose[i, TORSO_JOINTS, :]
            fit = raw_fit
        if fit is not None:
            scale, origin, center, _ = fit
            for joint, parent in END_JOINTS:
                if not observed[i, joint] or limb_limits[joint] <= 0:
                    continue
                target_xy = ((points[i, joint] - center) / scale + origin) * SCREEN_AXES
                weight = .95 * conf[i, joint]
                candidate = output[i, joint].copy()
                candidate[:2] += weight * (target_xy - candidate[:2])
                base = output[i, parent]
                link = candidate - base
                # Keep severe screen/world disagreements from stretching a limb
                # farther than either the original sample or the clip's robust range.
                limit = max(limb_limits[joint], np.linalg.norm(pose[i, joint] - pose[i, parent]))
                if np.linalg.norm(link) > limit:
                    candidate = base + link * limit / np.linalg.norm(link)
                output[i, joint] = candidate
                anchors[i, joint] = weight
        output[i, 0] = (output[i, 1] + output[i, 4]) / 2
        output[i, 8] = (output[i, 11] + output[i, 14]) / 2
        output[i, 7] = (output[i, 0] + output[i, 8]) / 2
        output[i] -= output[i, :1].copy()
    return output, info
