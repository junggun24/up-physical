"""Refine confirmed support using native source timestamps and visible shoes."""
from dataclasses import replace

import numpy as np

from .observed_motion_refinement import MIN_CONFIDENCE, SCREEN_AXES, _projection


_FEET = {'left': (0, 6), 'right': (1, 3)}


def first_equivalent_contact(contact, timestamps_us, shoes, confidence, torso_span, search_start_us):
    """Include the adjacent frame when both shoe landmarks already match support."""
    if contact is None:
        return None
    side, _ = _FEET[contact.foot]
    index = int(np.searchsorted(timestamps_us, contact.timestamp_us))
    if (index == 0 or index == len(timestamps_us) or timestamps_us[index] != contact.timestamp_us
            or timestamps_us[index - 1] < search_start_us):
        return contact
    elapsed = timestamps_us[index] - timestamps_us[index - 1]
    if elapsed > 1.5 * np.median(np.diff(timestamps_us)):
        return contact
    pair = shoes[index - 1:index + 1, side]
    if not np.isfinite(pair).all() or not (confidence[index - 1:index + 1, side] >= .55).all():
        return contact
    if (np.linalg.norm(pair[1] - pair[0], axis=-1) <= .04 * torso_span).all():
        return replace(contact, timestamp_us=int(timestamps_us[index - 1]))
    if _toe_brakes_at_support(index, side, timestamps_us, shoes, confidence, torso_span):
        return replace(contact, timestamp_us=int(timestamps_us[index - 1]))
    return contact


def _toe_brakes_at_support(index, side, times, shoes, confidence, torso_span):
    if index < 2 or not (confidence[index - 2:index + 1, side, 1] >= .55).all():
        return False
    toes = shoes[index - 2:index + 1, side, 1]
    dt = np.diff(times[index - 2:index + 1])
    if not np.isfinite(toes).all() or dt[0] > 1.5 * dt[1]:
        return False
    approach, support = np.diff(toes, axis=0)
    return bool(approach[1] >= .16 * torso_span
                and abs(support[0]) <= .035 * torso_span
                and 0 <= support[1] <= .13 * torso_span
                and support[1] / dt[1] <= .60 * approach[1] / dt[0])


def repair_supported_ankle(contact, timestamps_us, image_xy, confidence, shoes, shoe_confidence,
                           track_state, torso_span):
    """Replace short upward outliers bracketed by agreeing ankle and sole observations."""
    corrected = image_xy.copy()
    changed = np.zeros(len(timestamps_us), dtype=bool)
    if contact is None:
        return corrected, changed

    side, joint = _FEET[contact.foot]
    ankle = image_xy[:, joint]
    sole_y = shoes[:, side, :, 1].max(axis=1)
    visible = (confidence[:, joint] >= .55) & np.isfinite(ankle).all(axis=1)
    shoe_visible = (shoe_confidence[:, side] >= .55).all(axis=1) & np.isfinite(sole_y)
    support = ((timestamps_us >= contact.timestamp_us)
               & (timestamps_us <= contact.timestamp_us + 350_000))
    cadence = np.median(np.diff(timestamps_us)) if len(timestamps_us) > 1 else 0
    max_gap = min(90_000, 2.5 * cadence)
    for i in np.flatnonzero(support & visible & (track_state == 1)):
        start = np.searchsorted(timestamps_us, timestamps_us[i] - max_gap)
        stop = np.searchsorted(timestamps_us, timestamps_us[i] + max_gap, side='right')
        nearby = np.flatnonzero(support[start:stop] & visible[start:stop] & shoe_visible[start:stop]) + start
        pairs = [(a, b) for a in nearby[nearby < i] for b in nearby[nearby > i]]
        pairs.sort(key=lambda pair: timestamps_us[pair[1]] - timestamps_us[pair[0]])
        for a, b in pairs:
            if ((track_state[a:b + 1] != 1).any()
                    or (np.diff(timestamps_us[a:b + 1]) > 1.5 * cadence).any()):
                continue
            if (np.abs(ankle[b] - ankle[a]) > [.22 * torso_span, .33 * torso_span]).any():
                continue
            if abs(sole_y[b] - sole_y[a]) > .30 * torso_span:
                continue
            weight = (timestamps_us[i] - timestamps_us[a]) / (timestamps_us[b] - timestamps_us[a])
            expected = ankle[a] + weight * (ankle[b] - ankle[a])
            sole_expected = sole_y[a] + weight * (sole_y[b] - sole_y[a])
            upward = expected[1] - ankle[i, 1]
            # A visible sole that rises with the ankle can indicate a real step.
            # Only accept it for a stronger spike that promptly returns to support.
            threshold = .16 if shoe_visible[i] and sole_expected - sole_y[i] <= .13 * torso_span else .20
            if upward <= threshold * torso_span:
                continue
            corrected[i, joint] = expected
            changed[i] = True
            break
    return corrected, changed


def reconcile_ankle_reach(refined, raw, backup, image_xy, confidence):
    """Use the app's screen position when it agrees better with a visible ankle."""
    corrected = refined.copy()
    changed = np.zeros((len(refined), 2), dtype=bool)
    for i, pose in enumerate(refined):
        if not np.isfinite([pose, raw[i], backup[i]]).all():
            continue
        image = image_xy[i]
        visible = (confidence[i] >= MIN_CONFIDENCE) & np.isfinite(image).all(axis=1)
        fit = _projection(pose, image, visible)
        backup_fit = _projection(backup[i], image, visible)
        if fit is None or backup_fit is None:
            continue
        torso_span = np.linalg.norm(image[[1, 4]].mean(axis=0) - image[[11, 14]].mean(axis=0))
        if not np.isfinite(torso_span) or torso_span < 12:
            continue
        scale, origin, center, _ = fit
        backup_scale, backup_origin, backup_center, _ = backup_fit
        for side, (joint, parent) in enumerate(((3, 2), (6, 5))):
            if not visible[joint]:
                continue
            projected = (pose[joint, :2] * SCREEN_AXES - origin) * scale + center
            alternative = (backup[i, joint, :2] * SCREEN_AXES - backup_origin) * backup_scale + backup_center
            error = np.linalg.norm(projected - image[joint])
            if error <= .24 * torso_span or np.linalg.norm(alternative - image[joint]) >= .60 * error:
                continue
            target = ((alternative - center) / scale + origin) * SCREEN_AXES
            limit = max(np.linalg.norm(raw[i, joint] - raw[i, parent]), np.linalg.norm(pose[joint] - pose[parent]))
            free_depth_sq = limit**2 - np.square(target - pose[parent, :2]).sum()
            if free_depth_sq < 0:
                continue
            depth = np.sqrt(free_depth_sq)
            corrected[i, joint, :2] = target
            corrected[i, joint, 2] = np.clip(pose[joint, 2], pose[parent, 2] - depth, pose[parent, 2] + depth)
            changed[i, side] = True
    return corrected, changed
