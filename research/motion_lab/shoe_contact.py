"""Localize first shoe contact from visible heel/toe tracks in a stable image plane."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

CONFIRM_WINDOW_US = 145_000
MIN_CONFIRMED_US = 75_000
DESCENT_WINDOW_US = 240_000


@dataclass(frozen=True)
class ShoeContact:
    foot: str
    timestamp_us: int
    confirmed_through_us: int


def detect_shoe_contact(timestamps_us, heel_toe_xy, confidence, torso_span_px, window_us):
    """Return the first near-ground frame, with subsequent evidence reported separately.

    Inputs are native source timestamps and two feet (left, right), each with
    heel and toe positions. Stabilize camera movement upstream. The lower point
    is an image-space proxy for the sole. No decision is made for a foot that
    lacks a preceding visible descent or a subsequent stable support track.
    """
    t = np.asarray(timestamps_us)
    points = np.asarray(heel_toe_xy, dtype=float)
    scores = np.asarray(confidence, dtype=float)
    if (t.ndim != 1 or t.dtype.kind not in 'iu' or (np.diff(t.astype(np.int64)) <= 0).any()
            or points.shape != (len(t), 2, 2, 2) or scores.shape != points.shape[:-1]
            or not np.isfinite(torso_span_px) or torso_span_px <= 0
            or not np.isfinite(scores).all() or ((scores < 0) | (scores > 1)).any()
            or window_us[0] > window_us[1]):
        raise ValueError('aligned clock, labelled heel/toe observations and positive image body scale required')
    if len(t) < 2:
        return None
    cadence = float(np.median(np.diff(t)))
    visible = (scores >= .55).all(axis=-1) & np.isfinite(points).all(axis=(2,3))
    lower = np.argmax(points[..., 1], axis=2)
    bottoms = np.take_along_axis(points, lower[..., None, None], axis=2)[:, :, 0]
    heel_toe_span = np.linalg.norm(points[:, :, 1] - points[:, :, 0], axis=-1)
    visible &= (heel_toe_span >= .04 * torso_span_px) & (heel_toe_span <= .65 * torso_span_px)
    for i in np.flatnonzero((t >= window_us[0]) & (t <= window_us[1])):
        before = np.arange(np.searchsorted(t, t[i] - DESCENT_WINDOW_US), i)
        after = np.arange(i + 1, np.searchsorted(t, t[i] + CONFIRM_WINDOW_US, side='right'))
        for side, foot in enumerate(('left', 'right')):
            if not visible[i, side]:
                continue
            prior = before[visible[before, side]]
            future = after[visible[after, side]]
            if len(prior) < 2 or len(future) < 2:
                continue
            confirmation = bottoms[future, side]
            center = np.median(confirmation, axis=0)
            error = np.abs(confirmation - center)
            supported = future[(error[:, 0] <= .18 * torso_span_px) & (error[:,1] <= .105 * torso_span_px)]
            if (len(supported) < max(2, int(np.ceil(len(future)*.70)))
                    or t[supported[-1]] - t[i] < MIN_CONFIRMED_US
                    or np.max(np.diff(t[np.r_[i,supported]])) > min(3.25 * cadence, 90_000)):
                continue
            point = bottoms[i, side]
            if abs(point[0] - center[0]) > .18 * torso_span_px or abs(point[1] - center[1]) > .061 * torso_span_px:
                continue
            previously_above = center[1] - bottoms[prior, side, 1]
            if ((previously_above >= .12 * torso_span_px).sum() >= 2
                    and np.any((t[i] - t[prior] <= 125_000) & (previously_above >= .075 * torso_span_px))):
                return ShoeContact(foot, int(t[i]), int(t[supported[-1]]))
    return None
