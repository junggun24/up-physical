"""Reconcile floor depth using mirrored and older camera-space estimates."""

from dataclasses import replace

import numpy as np

from .general_lifter_finetune import _MIRROR, mirror_samples
from .wall_clock_lifting import predict_with_time_context


def mirrored_prediction(model, segment, step_us):
    zeros = np.zeros_like(segment.target)
    hidden = np.zeros_like(segment.target_valid)
    features, _, _ = mirror_samples(segment.features, zeros, hidden)
    predicted = predict_with_time_context(model, replace(segment, features=features), step_us)
    flipped = predicted[:, _MIRROR].copy()
    flipped[..., 0] *= -1
    return flipped


def low_support_weight(segment, pose):
    """Estimate short vertical support from the observed image and predicted pose."""
    joints = segment.features[:, :51].reshape(-1, 17, 3)
    ankles = joints[:, [3, 6]]
    torso = joints[:, 8, :2]
    upright = torso[:, 1] / np.maximum(np.linalg.norm(torso, axis=-1), .01)
    ankle_height = -ankles[..., 1].min(axis=1)
    low_ankles = np.where((ankles[..., 2] > 0).all(axis=1), np.clip((.42 - ankle_height) / .28, 0, 1), 0)
    low_pitch = np.where(joints[:, 8, 2] > 0, np.clip((.84 - upright) / .52, 0, 1), 0)
    limb = pose[:, [3, 6], 1]
    short_body = np.clip((.65 + limb.min(axis=1)) / .4, 0, 1)
    return np.maximum(low_ankles, low_pitch * short_body).astype(np.float32)


def fuse_depth(base, reflected, anchor, floor_weight, flip_planar, flip_depth, depth_gain, upper_body,
               trained=None, trained_depth=0.):
    reconstructed = base + (reflected - base) * np.array([flip_planar, flip_planar, flip_depth], np.float32)
    if trained_depth:
        update = (trained[..., 2] - base[..., 2]).clip(-.20, .20)
        reconstructed[..., 2] += update * trained_depth
    z_shift = (anchor[..., 2] - reconstructed[..., 2]).clip(-.32, .32)
    if upper_body:
        z_shift[:, :7] = 0
    reconstructed[..., 2] += z_shift * floor_weight[:, None] * depth_gain
    return reconstructed
