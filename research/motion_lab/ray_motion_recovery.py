"""Recover screen tracks with bidirectional image flow and fit fast depth separately."""
from __future__ import annotations

import cv2
import numpy as np

from .pose_residual_replay import PARENTS, correction_features
from .single_phone_floor import pelvis_from_camera_rays


def combine_tracks(prior, forward, backward, qf, qb, scale):
    """Reject conflicting image tracks instead of averaging across possible occluders."""
    conflict = np.linalg.norm(forward - backward, axis=-1) > .18 * scale[:, None]
    allowed = ~((qf > 0.) & (qb > 0.) & conflict)
    total = qf + qb
    average = (np.nan_to_num(forward) * qf[..., None] +
               np.nan_to_num(backward) * qb[..., None]) / np.maximum(total[..., None], 1.e-8)
    delta = np.linalg.norm(average - prior, axis=-1)
    use = allowed & (total > 0.) & np.isfinite(prior).all(-1) & (delta <= .7 * scale[:, None])
    score = np.where(use, np.clip(total * np.where((qf > 0.) & (qb > 0.), .75, .55), 0., 1.), 0.)
    return np.where(use[..., None], average, prior), score


def _flow_pass(images, observed, confidence, active, clock, order):
    values = np.zeros_like(observed)
    weights = np.zeros_like(confidence)
    carried = np.zeros(observed.shape[1:], dtype=np.float32)
    expires = np.full(observed.shape[1], -1, dtype=int)
    strength = np.zeros(observed.shape[1])
    previous = None
    for current in order:
        contiguous = (previous is not None and active[previous] and active[current] and
                      0 < abs(clock[current] - clock[previous]) <= 61_000)
        if not contiguous:
            strength[:] = 0.
        ids = np.flatnonzero((strength > 0.) & (np.abs(current-expires) <= 5))
        prior_strength = strength.copy()
        strength[:] = 0.
        if len(ids):
            settings = dict(winSize=(17, 17), maxLevel=3,
                            criteria=(cv2.TERM_CRITERIA_COUNT | cv2.TERM_CRITERIA_EPS, 24, .01))
            initial = carried[ids, None]
            moved, found, error = cv2.calcOpticalFlowPyrLK(
                images[previous], images[current], initial, None, **settings)
            if moved is not None:
                returned, reverse, _ = cv2.calcOpticalFlowPyrLK(
                    images[current], images[previous], moved, None, **settings)
                if returned is not None:
                    consistency = np.linalg.norm(returned[:, 0] - initial[:, 0], axis=-1)
                    good = (found[:, 0] > 0) & (reverse[:, 0] > 0) & (error[:, 0] < 28.) & (consistency < 1.45)
                    matched = ids[good]
                    carried[matched] = moved[good, 0]
                    strength[matched] = prior_strength[matched] * .84 * np.exp(-.25 * consistency[good])
                    values[current, matched] = carried[matched]
                    weights[current, matched] = strength[matched]
        measured = (confidence[current] >= .56) & active[current]
        carried[measured] = observed[current, measured]
        expires[measured] = current
        strength[measured] = confidence[current, measured]
        previous = current
    return values, weights


def flow_rays(images, screen, times, camera_k, active):
    """Propagate only image-confirmed anchors in each direction within a track."""
    if len(images) != len(times) or not len(images):
        return screen.prior.copy(), np.zeros_like(screen.quality)
    size = images[0].shape[1]
    shrink = min(1., 640. / size)
    if shrink < 1.:
        images = [cv2.resize(frame, None, fx=shrink, fy=shrink, interpolation=cv2.INTER_AREA)
                  for frame in images]
    focal = np.diag(camera_k)[:2] * [shrink, -shrink]
    principal = camera_k[:2, 2] * shrink
    observed = screen.raw * focal + principal
    prior = screen.prior * focal + principal
    scale = np.maximum(12., screen.scale * np.mean(np.abs(focal)))
    forward, qf = _flow_pass(images, observed, screen.quality, active, times, range(len(times)))
    backward, qb = _flow_pass(images, observed, screen.quality, active, times, range(len(times)-1, -1, -1))
    estimate, quality = combine_tracks(prior, forward, backward, qf, qb, scale)
    return (estimate - principal) / focal, quality


def shifted_pose(pose, times, shift):
    """Produce a phase hypothesis without crossing observation gaps."""
    result = np.full_like(pose, np.nan)
    elapsed = np.diff(times)
    if not len(elapsed):
        return result
    cadence = np.median(elapsed)
    positive = np.isfinite(pose).reshape(len(pose), -1).all(1)
    ids = np.flatnonzero(positive)
    breaks = (np.diff(ids) != 1) | (np.diff(times[ids]) > 1.6 * cadence)
    for segment in np.split(ids, np.flatnonzero(breaks) + 1):
        source = np.arange(len(segment)) + shift
        keep = (source >= 0) & (source < len(segment))
        result[segment[keep]] = pose[segment[source[keep]]]
    return result


def _reprojection_error(options, translation, rays, quality):
    worlds = options + translation[None, :, None]
    image = worlds[..., :2] / np.maximum(-worlds[..., 2:3], .12)
    error = np.linalg.norm(image - rays[None], axis=-1)
    return np.where(quality[None] > .28, error, np.nan)


def design_recovery(pose, times, screen, flow, support, alternatives, geometry):
    """Build independent screen and depth phase proposals from RGB measurements."""
    active = np.isfinite(pose).all((1, 2))
    q = screen.quality
    trans = pelvis_from_camera_rays(pose, screen.raw, q, active)
    world = pose + trans[:, None]
    weak = np.clip((.63 - q) / .52, 0., 1.)
    synthetic = (support >= .12) & (q < .54)
    selected = np.where(synthetic[..., None], flow, screen.raw)
    trust = np.where(synthetic, np.minimum(.72, support + .18), q)
    shift = -world[..., 2:3]*selected - world[..., :2]
    plane = np.zeros_like(pose)
    plane[..., :2] = shift * np.clip((trust-.21)/.45, 0., 1.)[..., None]
    projected = np.clip(np.nan_to_num(plane), -.34, .34)
    speed = np.linalg.norm(shifted_pose(pose,times,1)-shifted_pose(pose,times,-1), axis=-1)
    previous = np.linalg.norm(pose-shifted_pose(pose,times,-1), axis=-1)
    rapid = np.clip(np.nan_to_num(np.fmax(speed/.10, previous/.05)), 0., 1.)
    fallback = np.zeros_like(pose)
    fallback[..., 2] = geometry-pose[..., 2]
    branches = np.stack([pose,*alternatives,shifted_pose(pose,times,-1),shifted_pose(pose,times,1)])
    disagreement = _reprojection_error(branches, trans, selected, trust)
    branch_delta = branches - pose[None]
    features = [projected, projected*weak[..., None], projected*synthetic[..., None],
                projected[:,PARENTS], fallback, fallback*rapid[..., None]]
    for delta, error in zip(branch_delta[1:],disagreement[1:],strict=True):
        screen_advantage = np.clip(np.nan_to_num((disagreement[0]-error) / screen.scale[None,:,None])[0], -.9, .9)
        features.extend((delta*weak[..., None], delta*rapid[...,None], delta*screen_advantage[...,None]))
    basic = correction_features(pose)*.10
    features = np.stack(features, axis=-1)
    values = np.concatenate((basic, basic*rapid[...,None,None], basic*weak[...,None,None], features), axis=-1)
    values = np.clip(np.nan_to_num(values), -.32, .32)
    values[~active] = 0.
    return values, rapid, weak, support, projected
