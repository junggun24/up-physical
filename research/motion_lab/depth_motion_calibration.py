"""Calibrate joint position using motion and body context at native video cadence."""

import numpy as np
from scipy.linalg import solve

from .motion_preserving_pose import stabilize_positions
from .pose_reacquisition import local_linear_motion
from .pose_residual_replay import FIXED_JOINTS


REFLECT = (0, 4, 5, 6, 1, 2, 3, 7, 8, 9, 10, 14, 15, 16, 11, 12, 13)
BODY = (1, 2, 3, 4, 5, 6, 8, 11, 12, 13, 14, 15, 16)


def torso_depth_prior(pose, orientation, torso_length, shoulder_width, arm_share):
    """Use projected body spans for depth magnitude and the RGB model for sign."""
    lateral = pose[:, 14, :2] - pose[:, 11, :2]
    torso = pose[:, 8, :2] - pose[:, 0, :2]
    tilt = np.sqrt(np.maximum(torso_length**2 - np.sum(torso**2, axis=-1), 0.))
    yaw = np.sqrt(np.maximum(shoulder_width**2 - np.sum(lateral**2, axis=-1), 0.))
    tilt *= np.sign(orientation[:, 8])
    yaw *= np.sign(orientation[:, 14] - orientation[:, 11])
    available = np.isfinite(orientation[:, [8, 11, 14]]).all(1)
    depth = np.full(pose.shape[:2], np.nan)
    depth[available, 7] = .5 * tilt[available]
    depth[available, 8] = tilt[available]
    for shoulder, chain, z in ((11, (12, 13), tilt - .5 * yaw), (14, (15, 16), tilt + .5 * yaw)):
        depth[available, shoulder] = z[available]
        change = z - pose[:, shoulder, 2]
        depth[:, chain] = np.where(available[:, None], pose[:, chain, 2] + arm_share * change[:, None], np.nan)
    return depth


def _features(pose, timestamps):
    stable = local_linear_motion(pose, timestamps, 120_000)
    anchor = np.nan_to_num(stable[:, BODY], nan=0.)
    offsets = np.nan_to_num(pose[:, BODY] - stable[:, BODY], nan=0.)
    velocity = np.zeros_like(anchor)
    delta = np.diff(timestamps) * 1e-6
    if len(delta):
        contiguous = (delta > 0) & (delta <= 1.6 * np.median(delta))
        usable = np.isfinite(pose[:, 0, 0])
        contiguous &= usable[1:] & usable[:-1]
        steps = np.flatnonzero(contiguous)
        motion = (anchor[1:] - anchor[:-1])[steps] / delta[steps, None, None]
        velocity[steps + 1] = motion
        velocity[steps] += motion
        repeats = np.r_[False, contiguous] & np.r_[contiguous, False]
        velocity[repeats] *= .5
    torso = np.nan_to_num(stable[:, 8], nan=0.)
    shoulder = np.nan_to_num(stable[:, 14] - stable[:, 11], nan=0.)
    hips = np.nan_to_num(stable[:, 1] - stable[:, 4], nan=0.)
    angle = np.clip(shoulder[:, 2] / np.maximum(np.linalg.norm(shoulder, axis=-1), .08), -1, 1)
    uplift = np.clip(torso[:, 1] / .55, -1, 1)
    motion = np.clip(np.linalg.norm(velocity, axis=-1).mean(1), 0., 4.)
    size = np.linalg.norm(anchor[:, [2, 5, 9, 12]], axis=-1)
    features = (np.ones((len(pose), 1)), anchor.reshape(len(pose), -1) * 3.,
                offsets.reshape(len(pose), -1) * 12., velocity.reshape(len(pose), -1) * .30,
                anchor[..., 2] * angle[:, None] * 4., anchor[..., 0] * uplift[:, None] * 3.,
                np.c_[shoulder, hips] * 4., np.c_[motion, motion * angle, motion * uplift],
                np.c_[torso[:, 2] * motion, angle * uplift, size])
    return np.clip(np.concatenate(features, axis=1), -4., 4.)


def fit_depth_calibration(clips, ridge):
    """Estimate reliable position and depth offsets from annotated development clips."""
    blocks = []
    for clip in clips:
        known = clip.valid & clip.evaluate[:, None] & np.isfinite(clip.base).all(-1)
        known &= np.isfinite(clip.target).all(-1)
        for reflect in (False, True):
            if reflect:
                base = clip.base[:, REFLECT] * [-1., 1., 1.]
                target = clip.target[:, REFLECT] * [-1., 1., 1.]
                visible = known[:, REFLECT]
            else:
                base, target, visible = clip.base, clip.target, known
            residual = np.where(visible[..., None], target - base, 0.)
            distance = np.linalg.norm(residual, axis=-1)
            weight = visible * (1. + np.exp(-((distance - .15) / .08)**2))
            weight *= np.minimum(1., .32 / np.maximum(distance, 1e-9))
            blocks.append((_features(base, clip.times), np.clip(residual, -.35, .35), weight))
    inputs, targets, weights = [np.concatenate(section) for section in zip(*blocks, strict=True)]
    size = inputs.shape[-1]
    result = np.zeros((17, size, 3))
    penalty = np.eye(size)
    penalty[0, 0] = .35
    for joint in sorted(set(BODY + (7,)) - set(FIXED_JOINTS)):
        w = weights[:, joint]
        weighted = inputs.T * w
        matrix = weighted @ inputs + ridge * max(w.sum(), 1.) * penalty
        result[joint] = solve(matrix, weighted @ targets[:, joint], assume_a="pos", check_finite=False)
    return result


def apply_depth_calibration(pose, timestamps, parameters, gain, depth=None, depth_gain=0.):
    """Correct position while preserving the measured magnitude of each joint step."""
    shift = np.einsum("fd,jdc->fjc", _features(pose, timestamps), parameters) * gain
    length = np.linalg.norm(shift, axis=-1, keepdims=True)
    wanted = pose + shift * np.minimum(1., .28 / np.maximum(length, 1e-9))
    if depth is not None:
        supported = np.isfinite(depth)
        wanted[..., 2][supported] += depth_gain * (depth[supported] - wanted[..., 2][supported])
    result = stabilize_positions(pose, wanted, timestamps, direction_gain=.55)
    result[:, FIXED_JOINTS] = pose[:, FIXED_JOINTS]
    return result
