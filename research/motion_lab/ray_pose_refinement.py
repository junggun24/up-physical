"""Refine a single-view 3D pose using reprojected RGB joints and limb lengths."""

from __future__ import annotations

import numpy as np

from .single_phone_floor import clock_filtered_correction, pelvis_from_camera_rays

JOINTS = (1, 2, 3, 4, 5, 6, 11, 12, 13, 14, 15, 16)
# Parent is processed before child. Image landmarks share one coordinate scale.
IMAGE_TREE = ((1, 0), (4, 0), (8, 0), (2, 1), (3, 2), (5, 4), (6, 5),
              (11, 8), (14, 8), (12, 11), (13, 12), (15, 14), (16, 15))
LINKS = ((1, 4), (1, 2), (2, 3), (4, 5), (5, 6), (1, 11), (4, 14),
         (11, 14), (11, 12), (12, 13), (14, 15), (15, 16))
PARENT, CHILD = (np.array([JOINTS.index(j) for j in column]) for column in zip(*LINKS))
BODY_SIZE = len(JOINTS)
HIPS = (JOINTS.index(1), JOINTS.index(4))


def _median_lengths(pose, links, tracked):
    start, end = zip(*links)
    lengths = np.linalg.norm(pose[:, start] - pose[:, end], axis=-1)
    usable = tracked[:, None] & np.isfinite(lengths) & (lengths > .01)
    return np.array([np.median(bone[good]) if good.any() else np.nan
                     for bone, good in zip(lengths.T, usable.T, strict=True)])


def _image_depth_prior(pose, world, image, tracked):
    lengths = _median_lengths(world, IMAGE_TREE, tracked)
    depth = np.zeros(pose.shape[:-1], dtype=pose.dtype)
    for (joint, parent), length in zip(IMAGE_TREE, lengths, strict=True):
        limb = image[:, joint] - image[:, parent]
        span = np.linalg.norm(limb, axis=-1)
        hint = limb[:, 2] * length / np.maximum(span, 1e-8)
        fallback = pose[:, joint, 2] - pose[:, parent, 2]
        depth[:, joint] = depth[:, parent] + np.where((span > 1e-8) & np.isfinite(hint), hint, fallback)
    depth[:, 7] = depth[:, 8] * .5
    result = pose.copy()
    active = np.array((0, 7, 8, *JOINTS))
    result[np.ix_(tracked, active, (2,))] = (
        (.67 * pose[..., 2] + .33 * depth)[np.ix_(tracked, active)][..., None]
    )
    return result


def _fit_pose(prior, rays, confidence, lengths):
    count, joints, _ = prior.shape
    coordinates = joints * 3
    x = prior.copy()
    projection = np.zeros((count, joints, 2, joints, 3))
    gain = 1.1 * np.sqrt(confidence)
    for joint in range(joints):
        projection[:, joint, 0, joint, 0] = gain[:, joint]
        projection[:, joint, 1, joint, 1] = gain[:, joint]
        projection[:, joint, :, joint, 2] = rays[:, joint] * gain[:, joint, None]
    projection = projection.reshape(count, joints * 2, coordinates)
    screen_transpose = projection.transpose(0, 2, 1)
    anchor = np.array([.30, .30, .68])
    anchor_matrix = np.diag(np.tile(anchor ** 2, joints))
    fixed = screen_transpose @ projection + anchor_matrix
    links = np.arange(len(LINKS))

    for _ in range(4):
        vector = x[:, PARENT] - x[:, CHILD]
        distance = np.linalg.norm(vector, axis=-1)
        derivative = 1.2 * vector / np.maximum(distance[..., None], 1e-8)
        jacobian = np.zeros((count, len(LINKS), joints, 3))
        jacobian[:, links, PARENT] = derivative
        jacobian[:, links, CHILD] = -derivative
        jacobian = jacobian.reshape(count, len(LINKS), coordinates)
        bone_transpose = jacobian.transpose(0, 2, 1)
        screen = (x[..., :2] + x[..., 2:3] * rays) * gain[..., None]
        residual = (screen_transpose @ screen.reshape(count, -1, 1)
                    + ((x - prior) * anchor ** 2).reshape(count, -1, 1)
                    + bone_transpose @ (1.2 * (distance - lengths))[..., None])
        step = np.linalg.solve(fixed + bone_transpose @ jacobian, residual)[..., 0]
        x -= np.clip(step.reshape(count, joints, 3), -.25, .25)
    return x


def refine_from_image_rays(pose, world, image, rays, confidence, times_us, state):
    """Fit metric geometry to RGB camera rays, preserving misses and tracker resets."""
    state = np.asarray(state)
    tracked = (state > 0) & np.isfinite(pose).all(axis=(1, 2))
    hint = _image_depth_prior(pose, world, image, tracked)
    prior = clock_filtered_correction(pose, hint, times_us, np.where(tracked, state, 0))
    anchor = pelvis_from_camera_rays(prior, rays, confidence, np.where(tracked, state, 0))
    fit = tracked & np.isfinite(anchor).all(axis=1)
    if not fit.any():
        return pose.copy()

    rays = rays[fit][:, JOINTS]
    confidence = confidence[fit][:, JOINTS]
    observed = np.isfinite(rays).all(axis=-1) & np.isfinite(confidence) & (confidence >= .5)
    absolute = prior[fit][:, JOINTS] + anchor[fit, None]
    current_lengths = np.linalg.norm(absolute[:, PARENT] - absolute[:, CHILD], axis=-1)
    lengths = _median_lengths(world, LINKS, tracked)
    preferred = np.where(np.isfinite(lengths), .65 * lengths + .35 * current_lengths, current_lengths)
    adjusted = _fit_pose(absolute, np.where(observed[..., None], rays, 0.),
                         np.where(observed, confidence, 0.), preferred)

    plausible = np.isfinite(adjusted).all(axis=(1, 2)) & (adjusted[..., 2] < -.05).all(axis=1)
    used = np.flatnonzero(fit)[plausible]
    adjusted = adjusted[plausible]
    result = pose.copy()
    result[np.ix_(used, JOINTS)] = adjusted - adjusted[:, HIPS].mean(axis=1)[:, None]
    result[used, 8] = result[used][:, [11, 14]].mean(axis=1)
    result[used, 7] = result[used, 8] * .5
    active = np.zeros(len(pose), dtype=bool)
    active[used] = True
    return clock_filtered_correction(pose, result, times_us, np.where(active, state, 0))
