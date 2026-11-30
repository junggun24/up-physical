"""Fuse independent screen, depth, and clock cues for difficult joints."""

from dataclasses import dataclass

import numpy as np
from scipy.linalg import solve

from .motion_preserving_pose import stabilize_positions
from .pose_reacquisition import local_linear_motion
from .pose_residual_replay import FIXED_JOINTS, PARENTS, PoseClip, correction_features
from .single_phone_floor import pelvis_from_camera_rays


@dataclass
class JointContext:
    clip: PoseClip
    design: np.ndarray
    difficult: np.ndarray


def build_joint_context(pose, times, confidence, rays, depth):
    """Make proposals only from video-derived observations and predictions."""
    clock = np.asarray(times)
    quality = np.clip(confidence, 0., 1.)
    active = np.isfinite(pose).all((1, 2))
    shift = np.zeros_like(pose)
    left_step = np.zeros_like(pose)
    elapsed = np.diff(clock)
    if len(elapsed):
        ok = active[1:] & active[:-1] & (elapsed > 0) & (elapsed <= 1.6 * np.median(elapsed))
        forward = np.flatnonzero(ok)
        delta = (pose[forward + 1] - pose[forward]) * (33_333 / elapsed[forward, None, None])
        shift[forward] = delta
        left_step[forward + 1] = -delta
    uninterrupted = local_linear_motion(pose, times, 94_000) - pose
    pace = np.linalg.norm(shift - left_step, axis=-1) / (2 * .033333)
    pace_weight = np.clip(pace / 2., 0., 1.)
    trust = np.clip((quality - .30) / .58, 0., 1.)

    translation = pelvis_from_camera_rays(pose, rays, quality, active)
    projected = -(pose[..., 2:3] + translation[:, None, 2:3]) * rays - translation[:, None, :2]
    projected -= np.mean(projected[:, [1, 4]], axis=1)[:, None]
    plane = np.zeros_like(pose)
    plane[..., :2] = (projected - pose[..., :2]) * trust[..., None]
    plane[~np.isfinite(translation).all(1)] = 0.

    prior_z = np.zeros_like(pose)
    prior_z[..., 2] = depth - pose[..., 2]
    parent = prior_z[:, PARENTS]
    extras = np.stack((plane, plane * pace_weight[..., None], prior_z,
                       prior_z * (1. - trust[..., None]), parent,
                       shift * pace_weight[..., None], left_step * pace_weight[..., None],
                       uninterrupted * (1. - trust[..., None])), axis=-1)
    extras = np.clip(np.nan_to_num(extras, nan=0., posinf=0., neginf=0.), -.25, .25)
    shape = correction_features(pose) * .12
    context = np.concatenate((shape, shape * pace_weight[..., None, None], extras), axis=-1)
    context[~active] = 0.
    return context


def fit_joint_calibration(examples, ridge, difficulty_weight):
    """Fit per-joint offsets, giving valid fast and low-visibility labels more weight."""
    parts = []
    for example in examples:
        c = example.clip
        valid = (c.evaluate[:, None] & c.valid & np.isfinite(c.base).all(-1)
                 & np.isfinite(c.target).all(-1))
        offset = np.where(valid[..., None], c.target - c.base, 0.)
        error = np.linalg.norm(offset, axis=-1)
        emphasis = 1. + difficulty_weight * example.difficult
        robust = np.minimum(1., .30 / np.maximum(error, 1.e-8))
        boundary = 1. + np.exp(-((error - .15) / .08)**2)
        parts.append((example.design, np.clip(offset, -.33, .33), valid * emphasis * robust * boundary))
    design, expected, confidence = [np.concatenate(part) for part in zip(*parts, strict=True)]
    width = design.shape[-1]
    weights = np.zeros((17, 3, width))
    regularization = np.eye(width) * .12**2 * ridge
    for joint in sorted(set(range(17)) - set(FIXED_JOINTS)):
        w = confidence[:, joint]
        penalty = regularization * max(w.sum(), 1.)
        for axis in range(3):
            x = design[:, joint, axis]
            gram = x.T * w
            weights[joint, axis] = solve(gram @ x + penalty, gram @ expected[:, joint, axis],
                                         assume_a="pos", check_finite=False)
    return weights


def apply_joint_calibration(clip, design, weights, xy_gain, depth_gain):
    correction = np.einsum("fjce,jce->fjc", design, weights) * [xy_gain, xy_gain, depth_gain]
    radius = np.linalg.norm(correction, axis=-1, keepdims=True)
    desired = clip.base + correction * np.minimum(1., .20 / np.maximum(radius, 1.e-9))
    result = stabilize_positions(clip.base, desired, clip.times, direction_gain=.65)
    result[:, FIXED_JOINTS] = clip.base[:, FIXED_JOINTS]
    return result
