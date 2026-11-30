"""Research-only knee and ankle correction for supported low-leg poses."""

from __future__ import annotations

import numpy as np

from .single_phone_floor import clock_filtered_correction

HIPS = (1, 4)
KNEES = (2, 5)
ANKLES = (3, 6)
LOWER_JOINTS = (2, 3, 5, 6)


def correct_floor_legs(pose, reference, times_us, state):
    """Borrow hip-relative vertical and depth placement from a low-leg RGB pose.

    Apply the same strength to a knee and its ankle, keep the hip anchor and
    horizontal coordinates, and filter the displacement on the actual clock.
    Input coordinates are metres, with the camera image vertical pointing up.
    """
    state = np.asarray(state)
    hips = reference[:, HIPS]
    thighs = reference[:, KNEES] - hips
    shins = reference[:, ANKLES] - reference[:, KNEES]
    length = np.linalg.norm(thighs, axis=-1) + np.linalg.norm(shins, axis=-1)
    downward_fraction = -(thighs[..., 1] + shins[..., 1]) / np.maximum(length, 1e-8)
    # The more upright of the two legs limits the correction for the whole pose.
    low = np.clip((.75 - downward_fraction.max(axis=1)) / .42, 0, 1)

    reference_relative = reference[:, LOWER_JOINTS, 1:] - hips[:, [0, 0, 1, 1], 1:]
    pose_relative = pose[:, LOWER_JOINTS, 1:] - pose[:, [1, 1, 4, 4], 1:]
    delta = reference_relative - pose_relative
    separation = np.linalg.norm(delta, axis=-1).reshape(len(pose), 2, 2).max(axis=-1)
    disagreement = np.clip((separation - .04) / .20, 0, 1)
    strength = (low[:, None] * disagreement).repeat(2, axis=1)
    valid = ((state > 0) & (length > 1e-8).all(axis=1) &
             np.isfinite(delta).all(axis=(1, 2)) & np.isfinite(strength).all(axis=1))
    candidate = pose.copy()
    candidate[np.ix_(valid, LOWER_JOINTS, (1, 2))] += delta[valid] * strength[valid, :, None]
    return clock_filtered_correction(pose, candidate, times_us, np.where(valid, state, 0))
