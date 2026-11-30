"""Recover depth from completed screen rays and time-consistent limb geometry."""

import numpy as np
from scipy.linalg import solve

from .motion_preserving_pose import stabilize_positions
from .pose_reacquisition import local_linear_motion
from .pose_residual_replay import FIXED_JOINTS, PARENTS, correction_features
from .single_phone_floor import pelvis_from_camera_rays


LIMBS = (2, 5, 12, 15, 3, 6, 13, 16)


def ray_depth_options(rays, parent, length):
    """Intersect a perspective ray with the metric sphere around its parent joint."""
    v = np.c_[rays, -np.ones(len(rays))]
    a = np.sum(v * v, axis=-1)
    b = np.sum(v * parent, axis=-1)
    c = np.sum(parent * parent, axis=-1) - length**2
    determinant = b**2 - a * c
    root = np.sqrt(np.maximum(determinant, 0.))
    result = np.stack(((b-root)/a, (b+root)/a), axis=-1)
    return np.where((determinant[:, None] >= 0.) & (result > .1), result, np.nan)


def choose_depth_trace(candidates, prior, alternate, times):
    """Choose depth signs jointly along each contiguous, observed time segment."""
    result = np.full(len(prior), np.nan)
    support = np.isfinite(prior) & np.isfinite(candidates).any(1)
    active = np.flatnonzero(support)
    if not len(active):
        return result
    gaps = np.diff(times)
    cadence = np.median(gaps) if len(gaps) else 1.
    boundary = (np.diff(active) != 1) | (np.diff(times[active]) > 1.6 * cadence)
    alt = np.where(np.isfinite(alternate), alternate, prior)
    for seq in np.split(active, np.flatnonzero(boundary) + 1):
        depths = candidates[seq]
        terms = (depths-prior[seq, None])**2 + .30*(depths-alt[seq, None])**2
        terms[~np.isfinite(terms)] = np.inf
        record = np.zeros_like(depths, dtype=int)
        running = terms[0].copy()
        for row in range(1, len(seq)):
            dt = times[seq[row]] - times[seq[row-1]]
            delta = depths[row][None] - depths[row-1][:, None] - (prior[seq[row]]-prior[seq[row-1]])
            change = np.where(np.isfinite(delta), delta**2, np.inf) * .85 * (cadence / max(dt, 1))**2
            transition = running[:, None] + change
            record[row] = transition.argmin(0)
            running = terms[row] + transition.min(0)
        take = int(np.argmin(running))
        result[seq[-1]] = depths[-1, take]
        for row in range(len(seq)-1, 0, -1):
            take = record[row, take]
            result[seq[row-1]] = depths[row-1, take]
    return result


def geometry_depth(pose, times, raw_rays, quality, rays, available, alternate, template):
    """Resolve successive joints against the same person's measured limb proportions."""
    active = np.isfinite(pose).all((1, 2))
    trans = pelvis_from_camera_rays(pose, raw_rays, quality, active)
    world = pose + trans[:, None]
    out = np.full(pose.shape[:2], np.nan)
    for j in LIMBS:
        parent = PARENTS[j]
        length = np.linalg.norm(pose[:, j] - pose[:, parent], axis=-1)
        steady = (quality[:, j] >= .45) & (quality[:, parent] >= .45) & np.isfinite(length)
        fitted = np.median(length[steady]) if steady.any() else template[j]
        physical = np.clip(.60*fitted + .40*template[j], .78*template[j], 1.24*template[j])
        options = -ray_depth_options(rays[:, j], world[:, parent], np.full(len(pose), physical)) - trans[:, 2:3]
        usable = (available[:, j] & active & np.isfinite(trans).all(1))
        options[~usable] = np.nan
        trace = choose_depth_trace(options, pose[:, j, 2], alternate[:, j], times)
        trace[np.abs(trace-pose[:, j, 2]) > .32] = np.nan
        out[:, j] = trace
        valid = np.isfinite(trace)
        world[valid, j, 2] = trace[valid] + trans[valid, 2]
        world[valid, j, :2] = -world[valid, j, 2:3] * rays[valid, j]
    return out


def depth_features(pose, times, quality, completed, geometric, alternate):
    """Combine geometric depth, an independent lift, and clock cues as residuals."""
    z = pose[..., 2]
    direct = np.nan_to_num(alternate - z, nan=0.)
    procedural = np.nan_to_num(geometric - z, nan=0.)
    temporal = np.nan_to_num(local_linear_motion(pose, times, 96_000)[..., 2] - z, nan=0.)
    steps = np.zeros_like(z)
    elapsed = np.diff(times)
    if len(elapsed):
        ok = (elapsed > 0) & (elapsed < 1.6*np.median(elapsed))
        velocity = np.linalg.norm(np.diff(pose, axis=0), axis=-1)
        steps[1:] = np.where(ok[:, None], np.nan_to_num(velocity), 0.)
    motion = np.clip(steps/.08, 0., 1.)
    confidence = np.clip(quality, 0., 1.)
    extras = np.stack((procedural, procedural * (1.-confidence), procedural * completed,
                       procedural * motion, direct, direct * (1.-confidence), direct[:, PARENTS],
                       temporal * (1.-confidence), temporal * motion), axis=-1)
    general = correction_features(pose)[..., 2, :] * .10
    return np.clip(np.concatenate((general, general * (1. - confidence[..., None]), extras), axis=-1), -.30, .30)


def fit_depth(rows, ridge):
    """Fit offsets using metric depth labels, with extra weight on occluded joints."""
    inputs, targets, weights = [], [], []
    for c, design, difficult in rows:
        valid = c.valid & c.evaluate[:, None] & np.isfinite(c.base).all(-1)
        valid &= np.isfinite(c.target).all(-1)
        offset = np.where(valid, c.target[..., 2] - c.base[..., 2], 0.)
        robust = np.minimum(1., .27/np.maximum(np.abs(offset), 1.e-8))
        inputs.append(design)
        targets.append(np.clip(offset, -.32, .32))
        weights.append(valid * robust * (1. + 3. * difficult))
    x, target, strength = map(np.concatenate, (inputs, targets, weights))
    fit = np.zeros((17, x.shape[-1]))
    penalty = np.eye(x.shape[-1]) * ridge * .10**2
    for j in sorted(set(range(17)) - set(FIXED_JOINTS)):
        w = strength[:, j]
        weighted = x[:, j].T * w
        fit[j] = solve(weighted @ x[:, j] + max(1., w.sum()) * penalty,
                       weighted @ target[:, j], assume_a="pos", check_finite=False)
    return fit


def apply_depth(pose, times, design, weights, gains):
    shift = np.einsum("fjd,jd->fj", design, weights) * gains
    wanted = pose.copy()
    wanted[..., 2] += np.clip(shift, -.22, .22)
    corrected = stabilize_positions(pose, wanted, times, direction_gain=.58)
    corrected[:, FIXED_JOINTS] = pose[:, FIXED_JOINTS]
    return corrected
