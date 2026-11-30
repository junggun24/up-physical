"""Infer missing screen landmarks on a known person track before 3D refinement."""

from dataclasses import dataclass

import numpy as np
from scipy.linalg import solve

from .motion_preserving_pose import stabilize_positions
from .pose_residual_replay import FIXED_JOINTS, PARENTS
from .single_phone_floor import pelvis_from_camera_rays


DIRECT = (2, 3, 5, 6, 11, 12, 13, 14, 15, 16)
TORSO = (1, 4, 11, 14)
ARMS = (12, 13, 15, 16)
WRISTS = (13, 16)
OTHER = np.array([0, 4, 5, 6, 1, 2, 3, 7, 8, 9, 10, 14, 15, 16, 11, 12, 13])


@dataclass
class ScreenRecovery:
    prior: np.ndarray
    raw: np.ndarray
    quality: np.ndarray
    scale: np.ndarray
    translation: np.ndarray
    design: np.ndarray


def _temporal_offsets(offsets, quality, usable, times):
    """Carry errors relative to the moving 3D prior using the same joint's time anchors."""
    predicted = np.zeros_like(offsets)
    supported = np.zeros_like(quality)
    ids = np.flatnonzero(usable)
    elapsed = np.diff(times)
    cadence = np.median(elapsed) if len(elapsed) else 0.
    breaks = (np.diff(ids) != 1) | (np.diff(times[ids]) > 1.6 * cadence)
    for part in np.split(ids, np.flatnonzero(breaks) + 1):
        clock = times[part]
        for j in DIRECT:
            source = np.flatnonzero(quality[part, j] >= .50)
            if not len(source):
                continue
            support_times = clock[source]
            data = offsets[part[source], j]
            distance = np.abs(clock[:, None] - support_times)
            support = np.min(distance, axis=1)
            inside = (clock >= support_times[0]) & (clock <= support_times[-1])
            strength = np.maximum(0., 1. - support / np.where(inside, 180_000., 80_000.))
            supported[part, j] = strength
            for c in range(2):
                predicted[part, j, c] = np.interp(clock, support_times, data[:, c]) * strength
    return predicted, supported


def build_recovery(pose, times, rays, quality):
    """Build the trajectory and body features without changing the measured 2D stream."""
    active = np.isfinite(pose).all((1, 2))
    trans = pelvis_from_camera_rays(pose, rays, quality, active)
    valid = active & np.isfinite(trans).all(1)
    world = pose + trans[:, None]
    camera_z = -world[..., 2:3]
    prior = world[..., :2] / np.maximum(camera_z, .05)
    center = prior[:, 0:1]
    length = np.linalg.norm(prior[:, [11, 14]].mean(1) - prior[:, [1, 4]].mean(1), axis=-1)
    length = np.maximum(np.nan_to_num(length, nan=.03), .012)
    observed = np.clip(np.nan_to_num((rays - prior) / length[:, None, None]), -1.3, 1.3)
    trust = np.clip((quality - .20) / .60, 0., 1.)
    residual = observed * trust[..., None]
    time_cue, supported = _temporal_offsets(observed, quality, valid, times)
    torso = np.mean(residual[:, TORSO], axis=1)
    context = np.clip(np.nan_to_num((prior - center) / length[:, None, None]), -2., 2.)
    y_axis = np.nan_to_num(pose[:, 8, 2] / .4)
    facing = np.nan_to_num((pose[:, 14, 2] - pose[:, 11, 2]) / .35)
    shared = np.c_[context.reshape(len(pose), -1), torso, y_axis, facing]
    current = np.concatenate((np.ones((*pose.shape[:2], 1)), context, residual,
                              residual[:, PARENTS], residual[:, OTHER], time_cue,
                              trust[..., None], supported[..., None],
                              np.broadcast_to(shared[:, None], (*pose.shape[:2], shared.shape[-1]))), axis=-1)
    current[~valid] = 0.
    return ScreenRecovery(prior, rays, quality, length, trans, current)


def fit_recovery(rows, ridge):
    """Fit 2D targets on real labels with extra weight on weak and missing detections."""
    weights = np.zeros((17, rows[0][0].design.shape[-1], 2))
    margin = np.eye(weights.shape[1])
    margin[0, 0] = .25
    for joint in DIRECT:
        features, errors, confidence = [], [], []
        for item, truth, valid, low_visibility in rows:
            keep = (valid[:, joint] & np.isfinite(item.prior[:, joint]).all(1)
                    & np.isfinite(truth[:, joint]).all(1))
            delta = (truth[:, joint] - item.prior[:, joint]) / item.scale[:, None]
            features.append(item.design[keep, joint])
            errors.append(np.clip(delta[keep], -.9, .9))
            importance = np.where(item.quality[:, joint] < .40, 3., .60) + 2. * low_visibility[:, joint]
            confidence.append(importance[keep])
        x = np.concatenate(features)
        y = np.concatenate(errors)
        w = np.concatenate(confidence)
        wx = x.T * w
        weights[joint] = solve(wx @ x + ridge * max(w.sum(), 1.) * margin,
                               wx @ y, assume_a="pos", check_finite=False)
    return weights


def estimate_missing(item, weights, threshold, strength):
    """Create explicit estimated 2D coordinates and a separate support mask."""
    delta = np.einsum("fjd,jdc->fjc", item.design, weights)
    magnitude = np.linalg.norm(delta, axis=-1, keepdims=True)
    bounded = delta * np.minimum(1., .70 / np.maximum(magnitude, 1.e-9))
    use = ((item.quality < threshold) & np.isfinite(item.prior).all(-1)
           & np.isin(np.arange(17), DIRECT))
    estimate = item.prior + strength * bounded * item.scale[:, None, None]
    improved = np.where(use[..., None], estimate, item.raw)
    return improved, use


def update_pose(pose, earlier, item, rays, filled, times, screen_gain, arm_depth, wrist_anchor=False):
    """Use inferred 2D coordinates while keeping the existing person detections and step speeds."""
    anchor = pose.copy()
    use_earlier = np.broadcast_to(wrist_anchor, (len(WRISTS),))
    if use_earlier.any():
        current, previous_wrist = pose[:, WRISTS], earlier[:, WRISTS]
        measured = np.isfinite(current).all(-1)
        previous_valid = np.isfinite(previous_wrist).all(-1)
        pairs = measured[1:] & measured[:-1]
        elapsed = np.diff(times)
        if len(elapsed):
            pairs &= (elapsed <= 1.6 * np.median(elapsed))[:, None]
        current_step = np.linalg.norm(np.diff(current, axis=0), axis=-1)
        previous_step = np.linalg.norm(np.diff(previous_wrist, axis=0), axis=-1)
        same_speed = (~pairs | np.isclose(current_step, previous_step, atol=1.e-8, rtol=0.)).all(0)
        same_support = (previous_valid == measured).all(0)
        anchor[:, WRISTS] = np.where((same_speed & same_support & use_earlier)[None, :, None], previous_wrist, current)
    wanted = anchor.copy()
    screen_xy = -(pose[..., 2:3] + item.translation[:, None, 2:3]) * rays - item.translation[:, None, :2]
    delta = np.where(filled[..., None], screen_xy - pose[..., :2], 0.)
    amount = np.linalg.norm(delta, axis=-1, keepdims=True)
    wanted[..., :2] += np.asarray(screen_gain)[..., None] * delta * np.minimum(1., .20 / np.maximum(amount, 1.e-9))
    previous = earlier[:, ARMS, 2]
    delta_depth = np.where(np.isfinite(previous), previous - anchor[:, ARMS, 2], 0.)
    wanted[:, ARMS, 2] += arm_depth * delta_depth
    result = stabilize_positions(anchor, wanted, times, direction_gain=.6)
    result[:, FIXED_JOINTS] = pose[:, FIXED_JOINTS]
    return result
