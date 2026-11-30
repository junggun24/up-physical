"""Research-only floor pose fusion and calibrated pelvis translation."""
from __future__ import annotations

import numpy as np

from .lifter_motion_review import smooth_motion
from .multiview_lifter import SCORED_JOINTS

TORSO = (1, 4, 11, 14)
MIN_CONFIDENCE = .5
LIMB_PARENTS = ((2, 1), (3, 2), (5, 4), (6, 5), (12, 11), (13, 12), (15, 14), (16, 15))


def torso_axis(pose):
    return pose[:, [11, 14]].mean(axis=1) - pose[:, [1, 4]].mean(axis=1)


def unit(vector):
    return vector / np.maximum(np.linalg.norm(vector, axis=-1, keepdims=True), 1e-8)


def angle_to_floor(vector, up):
    return np.degrees(np.arcsin(np.clip(unit(vector) @ unit(np.asarray(up, dtype=float)), -1, 1)))


def floor_depth_blend(baseline, world, image, confidence, times, state, up):
    """Prefer the image-derived pose where both torso cues suggest a low pose."""
    state = np.asarray(state)
    metric_axis = torso_axis(world)
    image_axis = torso_axis(image)
    reliable = ((state > 0) & np.isfinite(world[:, SCORED_JOINTS]).all(axis=(1, 2)) &
                np.isfinite(image_axis).all(axis=1) &
                (np.linalg.norm(metric_axis, axis=-1) > 1e-8) &
                (np.linalg.norm(image_axis, axis=-1) > 1e-8) &
                (np.sum(confidence[:, TORSO] >= MIN_CONFIDENCE, axis=1) >= 3))
    if not reliable.any():
        return baseline.copy()

    source = unit(metric_axis[reliable])
    destination = unit(image_axis[reliable])
    image_weight = np.clip((40 - np.abs(angle_to_floor(destination, up))) / 30, 0, 1)
    metric_weight = np.clip((55 - np.abs(angle_to_floor(source, up))) / 20, 0, 1)
    weight = (image_weight * metric_weight)[:, None, None]
    cross = np.cross(source, destination)
    axis = unit(cross)[:, None, :]
    turn = (np.arctan2(np.linalg.norm(cross, axis=-1), np.sum(source * destination, axis=-1))[:, None, None]
            * weight)
    metric = np.where(np.isfinite(world[reliable]), world[reliable], baseline[reliable])
    turned = (metric * np.cos(turn) + np.cross(axis, metric) * np.sin(turn) +
              axis * np.sum(axis * metric, axis=-1, keepdims=True) * (1 - np.cos(turn)))
    alternate = baseline.copy()
    alternate[reliable] = turned
    alternate = smooth_motion(alternate, times, np.where(reliable, state, 0), 'gaussian', 3)
    blended = baseline.copy()
    blended[reliable] += weight * (alternate[reliable] - baseline[reliable])
    return blended


def clock_filtered_correction(baseline, candidate, time_us, state):
    """Suppress noisy frame-to-frame corrections with a fixed 120 ms half-window."""
    state = np.asarray(state)
    times = np.asarray(time_us, dtype=np.int64)
    result = baseline.copy()
    delta = candidate - baseline
    available = (state > 0) & np.isfinite(delta).all(axis=(1, 2))
    if len(times) < 2:
        result[available] = candidate[available]
        return result
    steps = np.diff(times)
    cuts = np.r_[True, (steps > 1.5 * np.median(steps)) | ~available[1:] |
                 ~available[:-1] | (state[1:] == 2), True]
    boundaries = np.flatnonzero(cuts)
    for start, stop in zip(boundaries[:-1], boundaries[1:], strict=True):
        if not available[start]:
            continue
        clock = times[start:stop]
        for frame in range(start, stop):
            center = times[frame]
            lo, hi = np.searchsorted(clock, [center - 120_000, center + 120_001])
            elapsed = clock[lo:hi] - center
            weights = np.exp(-0.5 * (elapsed / 72_000) ** 2)
            result[frame] += np.average(delta[start + lo:start + hi], axis=0, weights=weights)
    return result


def pelvis_from_camera_rays(pose, rays, confidence, state):
    """Fit translation without modifying relative joint depths or body scale.

    Rays use x-right/y-up and the 3D pose's z points back toward the camera.
    A successful fit is conditional on the supplied pose scale and intrinsics.
    """
    result = np.full((len(pose), 3), np.nan)
    for frame in np.flatnonzero(np.asarray(state) > 0):
        keep = ((confidence[frame] >= MIN_CONFIDENCE) & np.isfinite(pose[frame]).all(axis=-1)
                & np.isfinite(rays[frame]).all(axis=-1))
        # Do not double count the derived pelvis and torso centers.
        keep[[0, 7, 8]] = False
        if np.sum(keep) < 4:
            continue
        xy = rays[frame, keep]
        offsets = pose[frame, keep]
        weight = confidence[frame, keep] ** 2
        center = np.average(xy, axis=0, weights=weight)
        rhs = -offsets[:, :2] - xy * offsets[:, 2:3]
        rhs_center = np.average(rhs, axis=0, weights=weight)
        delta = xy - center
        variance = np.sum(weight[:, None] * delta ** 2)
        if variance <= 1e-8:
            continue
        depth = -np.sum(weight[:, None] * delta * (rhs - rhs_center)) / variance
        if depth <= np.max(pose[frame, keep, 2]):
            continue
        result[frame] = [*(rhs_center + center * depth), -depth]
    return result


def selective_floor_correction(baseline, previous, world, image, rays, confidence, time_us, state):
    """Blend single-view predictions, then constrain visible joints to their image rays."""
    state = np.asarray(state)
    valid = ((state > 0) & np.isfinite(baseline).all(axis=(1, 2)) &
             np.isfinite(previous).all(axis=(1, 2)))
    half = baseline.copy()
    half[valid] += .5 * (previous[valid] - baseline[valid])

    # Give the RGB estimate more influence when both estimates from the image
    # support a low torso and the baseline's torso is substantially more upright.
    axis = [torso_axis(pose) for pose in (baseline, previous, world, image)]
    up = [0., 1., 0.]
    base_angle, previous_angle, world_angle, image_angle = [abs(angle_to_floor(v, up)) for v in axis]
    same_depth_direction = axis[1][:, 2] * axis[3][:, 2] > 0
    torso_seen = np.sum(confidence[:, TORSO] >= MIN_CONFIDENCE, axis=1) >= 3
    support = (np.clip((base_angle - 43) / 17, 0, 1) *
               np.clip((base_angle - previous_angle - 24) / 19, 0, 1) *
               np.clip((34 - image_angle) / 16, 0, 1) *
               np.clip((47 - world_angle) / 16, 0, 1))
    supported = valid & same_depth_direction & torso_seen & np.isfinite(support)
    stronger = half.copy()
    stronger[supported] += .35 * support[supported, None, None] * (previous[supported] - baseline[supported])
    blended = clock_filtered_correction(half, stronger, time_us, np.where(valid, state, 0))

    pelvis = pelvis_from_camera_rays(blended, rays, confidence, np.where(valid, state, 0))
    image_xy = -(blended[..., 2:3] + pelvis[:, None, 2:3]) * rays - pelvis[:, None, :2]
    trust = np.clip((confidence - MIN_CONFIDENCE) / .35, 0, 1)
    projected = valid & np.isfinite(pelvis).all(axis=1)
    seen = projected[:, None] & (trust > 0) & np.isfinite(image_xy).all(axis=-1)
    trust = np.where(seen, trust, 0.)
    shift = np.zeros_like(blended)
    shift[..., :2][seen] = .2 * trust[seen, None] * (image_xy[seen] - blended[..., :2][seen])
    for joint, parent in LIMB_PARENTS:
        shift[:, joint, :2] += (1 - trust[:, joint, None]) * shift[:, parent, :2]
    shift[projected, :, :2] -= shift[projected][:, [1, 4], :2].mean(axis=1)[:, None, :]

    result = clock_filtered_correction(blended, blended + shift, time_us, np.where(projected, state, 0))
    result[projected, 8, :2] = result[projected][:, [11, 14], :2].mean(axis=1)
    result[projected, 7, :2] = result[projected, 8, :2] * .5
    return result
