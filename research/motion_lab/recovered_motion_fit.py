"""Learn corrections for RGB-recovered joints using the native video clock."""

from dataclasses import dataclass

import numpy as np
from scipy.optimize import lsq_linear

from .motion_preserving_pose import bound_new_detections
from .pose_reacquisition import local_linear_motion


JOINT_PAIRS = ((2, 5), (3, 6), (11, 14), (12, 15), (13, 16))


@dataclass
class RecoveryExample:
    base: np.ndarray
    target: np.ndarray
    valid: np.ndarray
    times: np.ndarray
    deltas: np.ndarray


def recovery_experts(pose, times, recovered, shape):
    """Propose spatial and temporal changes at RGB-backed recovery rows."""
    active = np.isfinite(pose).all((1, 2))
    recovered = np.asarray(recovered, bool) & active
    anchors = np.where((active & ~recovered)[:, None, None], pose, np.nan)
    supported = bound_new_detections(anchors, pose, times, 1., 0.)
    short = local_linear_motion(pose, times, 84_000)
    wide = local_linear_motion(pose, times, 138_000)
    options = np.stack((shape, supported, short, wide), axis=-1)
    difference = np.nan_to_num(options - pose[..., None], nan=0., posinf=0., neginf=0.)
    difference = np.clip(difference, -.18, .18)
    difference[~recovered] = 0.
    return difference


def fit_recovery(rows, velocity_seconds, regularization=.06):
    """Fit bounded weights to joint offsets and adjacent displacement vectors."""
    count = rows[0].deltas.shape[-1]
    weights = np.zeros((17, 3, count))
    for pair in JOINT_PAIRS:
        inputs = [[], [], []]
        labels = [[], [], []]
        for row in rows:
            use = row.valid[:, pair] & np.isfinite(row.base[:, pair]).all(-1)
            use &= np.isfinite(row.target[:, pair]).all(-1)
            x = row.deltas[:, pair]
            y = row.target[:, pair] - row.base[:, pair]
            changed = np.any(x != 0., axis=(2, 3))
            elapsed = np.diff(row.times) * 1e-6
            positive = elapsed > 0
            if not positive.any():
                continue
            cadence = np.median(elapsed[positive])
            adjacent = positive & (elapsed <= 1.6 * cadence)
            pairs = use[:-1] & use[1:] & (changed[:-1] | changed[1:]) & adjacent[:, None]
            observed = use & changed
            locations = np.flatnonzero(pairs.any(1))
            multiplier = velocity_seconds / elapsed[locations]
            velocity = np.diff(x, axis=0)[locations] * multiplier[:, None, None, None]
            target_velocity = np.diff(y, axis=0)[locations] * multiplier[:, None, None]
            for axis in range(3):
                inputs[axis].extend((x[..., axis, :][observed], velocity[..., axis, :][pairs[locations]]))
                labels[axis].extend((y[..., axis][observed], target_velocity[..., axis][pairs[locations]]))
        for axis in range(3):
            if not inputs[axis]:
                continue
            design = np.concatenate(inputs[axis])
            target = np.concatenate(labels[axis])
            if not len(target):
                continue
            scale = np.sqrt(regularization * len(target)) * .03
            design = np.concatenate((design, np.eye(count) * scale))
            target = np.r_[np.clip(target, -.28, .28), np.zeros(count)]
            solution = lsq_linear(design, target, bounds=(0., 1.))
            if not solution.success:
                raise RuntimeError(solution.message)
            weights[list(pair), axis] = solution.x
    return weights


def apply_recovery(pose, deltas, weights):
    """Apply learned shifts without introducing a new frame or changing anchors."""
    correction = np.einsum("fjce,jce->fjc", deltas, weights)
    magnitude = np.linalg.norm(correction, axis=-1, keepdims=True)
    bounded = correction * np.minimum(1., .16 / np.maximum(magnitude, 1e-10))
    return pose + bounded


def align_recovery(pose, image_pose, recovered, times, edge_gain=.70):
    """Align recovered segments to available endpoints without changing their speed."""
    active = np.isfinite(pose).all((1, 2))
    frames = np.flatnonzero(active & recovered & np.isfinite(image_pose).all((1, 2)))
    result = pose.copy()
    if not len(frames):
        return result
    elapsed = np.diff(times)
    cadence = float(np.median(elapsed)) if len(elapsed) else 1.
    breaks = (np.diff(frames) != 1) | (np.diff(times[frames]) > cadence * 1.6)
    for segment in np.split(frames, np.flatnonzero(breaks) + 1):
        first, last = segment[0], segment[-1]
        endpoints = []
        if first > 0 and active[first - 1] and times[first] - times[first - 1] <= cadence * 1.6:
            endpoints.append(first)
        if last + 1 < len(times) and active[last + 1] and times[last + 1] - times[last] <= cadence * 1.6:
            endpoints.append(last)
        result[segment] = image_pose[segment]
        if endpoints:
            offset = (pose[endpoints] - image_pose[endpoints]).mean(0)
            result[segment] += edge_gain * np.clip(offset, -.24, .24)
    return result
