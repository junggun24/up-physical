"""Fit camera-relative joint corrections and compare them on frozen video tracks."""

from dataclasses import dataclass

import numpy as np

from .motion_preserving_pose import stabilize_positions
from .multiview_lifter import SCORED_JOINTS


PARENTS = np.array([0, 0, 1, 2, 0, 4, 5, 0, 7, 8, 8, 8, 11, 12, 8, 14, 15])
FIXED_JOINTS = (0, 1, 4, 9, 10)
METRICS = ("pck150", "detection", "pose_coverage", "depth_mm", "speed_mps", "ankle_mm", "wrist_mm")


@dataclass
class PoseClip:
    name: str
    family: str
    scene: str
    base: np.ndarray
    target: np.ndarray
    valid: np.ndarray
    evaluate: np.ndarray
    detected: np.ndarray
    times: np.ndarray


def correction_features(pose):
    """Derive local limb and body orientation features from model output."""
    bone = pose - pose[:, PARENTS]
    armature = np.linalg.norm(bone, axis=-1)
    torso_y = np.clip(pose[:, 8, 1] / .5, -1., 1.)
    torso_z = np.clip(pose[:, 8, 2] / .5, -1., 1.)
    direction = bone / np.maximum(armature[..., None], .05)
    learned = np.stack(
        (np.ones_like(pose), pose * 3, bone * 4, direction, pose * torso_y[:, None, None] * 3,
         direction * torso_z[:, None, None], direction * (armature[..., None] - .26) * 4,
         pose * np.abs(torso_y[:, None, None]) * 3),
        axis=-1,
    )
    return np.clip(np.nan_to_num(learned), -4., 4.)


def fit_residual(clips, threshold_weight, ridge, replay=()):
    """Fit a regularized model per joint and coordinate, emphasizing replay errors."""
    examples = []
    replay = set(replay)
    for clip in clips:
        use = (clip.valid & clip.evaluate[:, None] & clip.detected[:, None]
               & np.isfinite(clip.base).all(-1) & np.isfinite(clip.target).all(-1))
        error = np.where(use[..., None], clip.target - clip.base, 0.)
        length = np.linalg.norm(error, axis=-1)
        near_threshold = np.exp(-((length - .15) / .09)**2)
        weight = use * (1. + threshold_weight * near_threshold)
        if clip.name in replay:
            weight *= 1. + 2. * (length > .11)
        # Very large residuals may be track or label mismatches.
        weight *= np.minimum(1., .30 / np.maximum(length, 1e-8))
        examples.append((correction_features(clip.base), np.clip(error, -.30, .30), weight))
    design, wanted, weight = [np.concatenate(part, axis=0) for part in zip(*examples, strict=True)]
    design = design.transpose(1, 2, 0, 3)
    wanted = wanted.transpose(1, 2, 0)
    weight = weight.T[:, None, :]
    covariance = design.swapaxes(-1, -2) @ (design * weight[..., None])
    right = design.swapaxes(-1, -2) @ (wanted * weight)[..., None]
    diagonal = np.eye(covariance.shape[-1]) * ridge * np.maximum(weight.sum(axis=-1), 1.)[..., None, None]
    parameters = np.linalg.solve(covariance + diagonal, right)[..., 0]
    parameters[list(FIXED_JOINTS)] = 0.
    return parameters


def apply_residual(pose, times, parameters, gain):
    """Tune positions and step directions while preserving observed step lengths."""
    correction = np.einsum("fjcd,jcd->fjc", correction_features(pose), parameters) * gain
    length = np.linalg.norm(correction, axis=-1, keepdims=True)
    wanted = pose + correction * np.minimum(1., .11 / np.maximum(length, 1e-9))
    result = stabilize_positions(pose, wanted, times, direction_gain=.35)
    result[:, FIXED_JOINTS] = pose[:, FIXED_JOINTS]
    return result


def pose_counts(clip, pose):
    """Return pooled numerators and denominators, charging missing joints to PCK."""
    selected = list(SCORED_JOINTS)
    truth = clip.target[:, selected]
    prediction = pose[:, selected]
    applicable = clip.evaluate[:, None] & clip.valid[:, selected] & np.isfinite(truth).all(-1)
    observed = np.isfinite(prediction).all(-1)
    common = applicable & observed
    axis_error = prediction - truth
    error = np.linalg.norm(axis_error, axis=-1)
    elapsed = np.diff(clip.times)
    positive = elapsed > 0
    adjacent = positive & (elapsed <= 1.6 * np.median(elapsed[positive])) if positive.any() else positive
    paired = common[1:] & common[:-1] & adjacent[:, None]
    step = (clip.times[1:] - clip.times[:-1])[:, None] * 1e-6
    difference = np.abs(np.linalg.norm(np.diff(prediction, axis=0), axis=-1)
                        - np.linalg.norm(np.diff(truth, axis=0), axis=-1))
    speed_error = difference[paired] / np.broadcast_to(step, paired.shape)[paired]
    ankle = common & np.isin(selected, (3, 6))
    wrist = common & np.isin(selected, (13, 16))
    return np.array([
        (np.count_nonzero(common & (error <= .15)), applicable.sum()),
        (np.count_nonzero(clip.evaluate & clip.detected), clip.evaluate.sum()),
        (np.count_nonzero(clip.evaluate & observed.all(-1)), clip.evaluate.sum()),
        (1000 * np.abs(axis_error[..., 2])[common].sum(), common.sum()),
        (speed_error.sum(), len(speed_error)),
        (1000 * error[ankle].sum(), ankle.sum()),
        (1000 * error[wrist].sum(), wrist.sum()),
    ])
