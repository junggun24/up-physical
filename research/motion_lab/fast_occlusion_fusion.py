"""Fuse directional pose hypotheses and reliable nearby screen observations."""
from __future__ import annotations

import numpy as np

from .motion_preserving_pose import stabilize_positions
from .pose_reacquisition import local_linear_motion
from .pose_residual_replay import FIXED_JOINTS, PARENTS, correction_features
from .single_phone_floor import pelvis_from_camera_rays


def anchored_plane_delta(residual, quality, active, times, cutoff=.54):
    """Interpolate relative screen offsets within the same continuous track."""
    result = np.zeros_like(residual)
    strength = np.zeros_like(quality)
    ids = np.flatnonzero(active)
    elapsed = np.diff(times)
    cadence = np.median(elapsed[elapsed > 0]) if np.any(elapsed > 0) else 1
    boundary = (np.diff(ids) != 1) | (np.diff(times[ids]) > 1.6 * cadence)
    for segment in np.split(ids, np.flatnonzero(boundary) + 1):
        if not len(segment):
            continue
        time = times[segment]
        for joint in range(quality.shape[1]):
            trusted = (quality[segment, joint] >= cutoff) & np.isfinite(residual[segment, joint]).all(1)
            rows = segment[trusted]
            if len(rows) < 2:
                continue
            clock = times[rows]
            following = np.searchsorted(clock, time, side='right')
            inside = (following > 0) & (following < len(clock))
            target = segment[inside]
            before = rows[following[inside] - 1]
            after = rows[following[inside]]
            span = times[after] - times[before]
            fraction = ((times[target] - times[before]) / span)[:, None]
            keep = span <= 240_000
            weight = np.where(span <= 100_000, 1., np.maximum(0., (240_000.-span) / 140_000.))
            strength[target, joint] = weight
            hint = (1.-fraction) * residual[before, joint] + fraction * residual[after, joint]
            result[target[keep], joint] = hint[keep] * weight[keep, None]
    return result, strength


def motion_features(pose, times, rays, confidence, options, geometric):
    active = np.isfinite(pose).all((1, 2))
    quality = np.clip(confidence, 0., 1.)
    trans = pelvis_from_camera_rays(pose, rays, quality, active)
    camera = pose + trans[:, None]
    arrow = -camera[..., 2:3] * rays - camera[..., :2]
    anchored, strength = anchored_plane_delta(arrow, quality, active, times)
    trust = np.clip((quality-.26)/.60, 0., 1.)
    screen = np.zeros_like(pose)
    screen[..., :2] = arrow * trust[..., None]
    hidden = np.zeros_like(pose)
    hidden[..., :2] = anchored * (1.-trust[..., None])
    geom = np.zeros_like(pose)
    geom[..., 2] = geometric - pose[..., 2]
    delta = np.diff(pose, axis=0)
    elapsed = np.diff(times)
    if len(elapsed):
        cadence = np.median(elapsed)
        near = (elapsed > 0) & (elapsed <= cadence*1.6)
        delta = np.where(near[:, None, None], delta*(33_333/np.maximum(elapsed, 1))[:, None, None], 0.)
    forward = np.pad(delta, ((0, 1), (0, 0), (0, 0)))
    backward = np.pad(delta, ((1, 0), (0, 0), (0, 0)))
    pace = np.nan_to_num(np.linalg.norm(forward+backward, axis=-1) / .066666)
    fast = np.clip(pace / 1.5, 0., 1.)
    steady = local_linear_motion(pose, times, 100_000) - pose
    direction = forward - backward
    extras = [screen, screen*fast[..., None], hidden, hidden*strength[..., None], geom, geom*fast[..., None],
              steady, direction, direction*fast[..., None]]
    for option in options:
        change = option - pose
        extras.extend((change, change*fast[..., None], change*(1.-trust[..., None])))
    shape = correction_features(pose) * .10
    conditioned_shape = shape * (1. - trust[..., None, None])
    design = np.concatenate((shape, conditioned_shape, np.stack(extras, axis=-1)), axis=-1)
    design = np.clip(np.nan_to_num(design, nan=0.), -.35, .35)
    design[~active] = 0.
    risk = np.maximum(fast, 1.-trust)
    return design, risk, screen, hidden


def fuse_positions(pose, wanted, times, direction, limit):
    correction = np.nan_to_num(wanted - pose, nan=0.)
    radius = np.linalg.norm(correction, axis=-1, keepdims=True)
    bounded = pose + correction * np.minimum(1., limit/np.maximum(radius, 1.e-9))
    result = stabilize_positions(pose, bounded, times, direction_gain=direction)
    result[:, FIXED_JOINTS] = pose[:, FIXED_JOINTS]
    return result
