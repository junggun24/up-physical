"""Explicit source-row hypotheses, never inferred synchronization certificates.

An exporter Maya frame range is source metadata. It is not a camera frame
offset. These helpers preserve missing coverage when testing a proposed map.
"""
from __future__ import annotations

import math
import numpy as np


def _number(value, name):
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ValueError(f'{name} must be a finite native number')
    return float(value)


def sample_pose_rows(points, valid_mask, image_indices, *, offset_rows=0., rate=1.):
    """Map source image indices to label rows by ``rate*index+offset``.

    This is a hypothesis with explicit sign, not a published physical clock
    transform. Exact rows preserve their mask; interpolation requires BOTH
    labels; outside-source frames remain missing and are counted, never wrap.
    """
    points, mask, rows = np.asarray(points), np.asarray(valid_mask), np.asarray(image_indices)
    if (points.ndim != 3 or points.shape[-1] != 3 or not 1 <= len(points) <= 100000
            or points.dtype.kind not in 'fiu' or not np.isfinite(points).all()
            or mask.shape != points.shape[:-1] or mask.dtype != np.bool_):
        raise ValueError('finite source points[T,J,3] and boolean masks required')
    if (rows.ndim != 1 or not 1 <= len(rows) <= 100000 or rows.dtype.kind not in 'fiu'
            or not np.isfinite(rows).all() or any(float(b) <= float(a) for a, b in zip(rows, rows[1:]))):
        raise ValueError('strictly increasing finite image indices required')
    offset = _number(offset_rows, 'offset_rows'); scale = _number(rate, 'rate')
    if not 0 < scale <= 100 or abs(offset) > 100000:
        raise ValueError('rate or offset outside bounded diagnostic range')
    source_rows = rows.astype(np.float64) * scale + offset
    if not np.isfinite(source_rows).all(): raise ValueError('mapped row overflow')
    result = np.zeros((len(rows), points.shape[1], 3), np.float64)
    valid = np.zeros(result.shape[:-1], bool)
    outside = 0
    for i, row in enumerate(source_rows):
        if row < 0 or row > len(points) - 1:
            outside += 1
            continue
        lower = int(math.floor(row)); upper = int(math.ceil(row))
        if lower == upper:
            result[i] = points[lower]; valid[i] = mask[lower]
        else:
            alpha = row - lower
            result[i] = (1-alpha)*points[lower] + alpha*points[upper]
            valid[i] = mask[lower] & mask[upper]
    result[~valid] = 0
    return result, valid, {'source_rows': source_rows.tolist(), 'offset_rows': offset,
                           'rate': scale, 'outside_source_frames': outside,
                           'physical_sync_verified': False,
                           'mapping': 'label_row = rate * original_rgb_index + offset_rows'}


def source_range_diagnostics(*, frame_start, frame_end, label_frames, image_timestamps_us, published_fps):
    """Describe declared range and actual image clocks without assigning offsets."""
    if (any(type(v) is not int for v in (frame_start, frame_end, label_frames, published_fps))
            or frame_end < frame_start or not 1 <= label_frames <= 100000
            or not 1 <= published_fps <= 240):
        raise ValueError('bounded native integer source range/count/fps required')
    times = np.asarray(image_timestamps_us)
    if (times.ndim != 1 or not 2 <= len(times) <= 100000 or times.dtype.kind not in 'iu'
            or any(not 0 <= int(t) < 2**63 for t in times)
            or any(int(b) <= int(a) for a, b in zip(times, times[1:]))):
        raise ValueError('strictly increasing integer original image times required')
    gaps = np.array([int(b)-int(a) for a, b in zip(times, times[1:])], np.float64)
    declared = frame_end - frame_start + 1
    return {'declared_range': [frame_start, frame_end], 'declared_range_frame_count': declared,
            'label_frames': label_frames, 'original_rgb_frames': len(times),
            'declared_range_matches_label_count': declared == label_frames,
            'unassigned_rgb_frames': max(0, len(times)-label_frames),
            'image_clock_duration_us': int(times[-1])-int(times[0]),
            'image_clock_median_gap_us': float(np.median(gaps)),
            'publisher_fps': published_fps, 'nominal_frame_gap_us': 1e6/published_fps,
            'verified_rgb_row_offset': None, 'physical_sync_verified': False,
            'scope': 'Source-frame range and camera clock inventory, not a synchronization fit.'}
