"""Small deterministic collapse alarms, never a 3D accuracy certification.

The measurements compare detector XY with an explicitly assumed camera applied
to raw estimated 3D. A good match can still have completely wrong depth.
"""
from __future__ import annotations

import numpy as np

EDGES = ((0, 1), (1, 2), (2, 3), (0, 4), (4, 5), (5, 6), (0, 7),
         (7, 8), (8, 9), (9, 10), (8, 11), (11, 12), (12, 13),
         (8, 14), (14, 15), (15, 16))


def _project(points, normalization, height, frames, constraints):
    """Return root-relative pixel XY/y-up and the exact projection assumptions."""
    model = constraints.get('camera', {}).get('model', normalization.get('camera_model', 'perspective'))
    if model == 'weak_perspective_root_relative':
        scale = np.array([1. if f['joints_3d'] is None else f.get('constraint_pixels_per_meter', np.nan)
                          for f in frames], dtype=float)
        if not np.isfinite(scale).all() or np.any(scale <= 0):
            raise ValueError('invalid per-frame constraint_pixels_per_meter')
        xy = (points[..., :2] - points[:, :1, :2]) * scale[:, None, None]
        return xy, {
            'model': model, 'formula': 'pixel_xy = frame.constraint_pixels_per_meter * (joint_xy - pelvis_xy)',
            'scale_origin': 'explicit per-frame assumed segment scale; not calibrated metric scale',
            'per_frame_pixels_per_meter': [None if f['joints_3d'] is None else float(s)
                                           for f, s in zip(frames, scale)],
            'metric_scale_known': False,
        }
    if model == 'weak_perspective':
        scale = float(normalization['pixels_per_meter'])
        if not np.isfinite(scale) or scale <= 0:
            raise ValueError('invalid weak-perspective pixels_per_meter')
        xy = points[..., :2] * scale
        return xy - xy[:, :1], {
            'model': model, 'pixels_per_meter': scale,
            'formula': 'pixel_xy = pixels_per_meter * (joint_xy - pelvis_xy)',
            'metric_scale_known': normalization.get('metric_scale_known', False),
        }
    if model != 'perspective':
        raise ValueError('unsupported diagnostic camera_model')
    focal = float(normalization.get('focal_px', height))
    depth = float(normalization.get('reference_depth_m', 4.))
    if not np.isfinite([focal, depth]).all() or focal <= 0 or depth <= 0:
        raise ValueError('invalid diagnostic focal/depth assumption')
    z = points[..., 2:] + depth
    if np.any(z <= 1e-6):
        raise ValueError('estimated joints cross the assumed camera plane')
    xy = focal * points[..., :2] / z
    return xy - xy[:, :1], {
        'model': model, 'focal_px': focal, 'reference_depth_m': depth,
        'formula': 'pixel_xy = focal_px * XYZ[:2] / (reference_depth_m + Z), then subtract pelvis projection',
        'camera_model_origin': 'declared' if 'camera_model' in normalization else 'legacy perspective assumption',
        'focal_origin': 'declared' if 'focal_px' in normalization else 'fallback display height',
        'depth_origin': 'declared' if 'reference_depth_m' in normalization else 'fallback 4m',
        'metric_scale_known': normalization.get('metric_scale_known', False),
    }


def audit_reconstruction(observations, reconstruction, *, shoulder_min_m=.10,
                         hip_min_m=.06, max_collapsed_fraction=.05,
                         min_motion_retention=.20, min_temporal_correlation=.50,
                         minimum_source_motion_pixels=2.):
    """Measure anatomy and motion retention against image observations.

    Defaults are deliberately simple prototype failure alarms. They are not
    population-wide anatomical bounds or acceptance criteria for true 3D pose.
    Missing frames are excluded; timestamps must align, never nearest-matched.
    """
    thresholds = dict(shoulder_min_m=shoulder_min_m, hip_min_m=hip_min_m,
                      max_collapsed_fraction=max_collapsed_fraction,
                      min_motion_retention=min_motion_retention,
                      min_temporal_correlation=min_temporal_correlation,
                      minimum_source_motion_pixels=minimum_source_motion_pixels)
    if not np.isfinite(list(thresholds.values())).all() or any(x < 0 for x in thresholds.values()):
        raise ValueError('diagnostic thresholds must be finite and nonnegative')
    if max_collapsed_fraction > 1 or min_temporal_correlation > 1:
        raise ValueError('fraction/correlation threshold out of range')
    source = observations['source']
    width, height = source['display_width'], source['display_height']
    if width <= 0 or height <= 0:
        raise ValueError('invalid source dimensions')
    obs_frames, frames = observations['frames'], reconstruction['frames']
    if not 1 <= len(frames) <= 3600 or len(obs_frames) != len(frames):
        raise ValueError('expected matching bounded observation/reconstruction frames')
    times = [f['timestamp_us'] for f in frames]
    if times != [f['timestamp_us'] for f in obs_frames] or any(b <= a for a, b in zip(times, times[1:])):
        raise ValueError('observation and reconstruction timestamps differ or are not increasing')
    points = np.zeros((len(frames), 17, 3), dtype=float)
    valid3d = np.zeros(len(frames), dtype=bool)
    for i, frame in enumerate(frames):
        value = frame['joints_3d']
        if value is not None:
            array = np.asarray(value, dtype=float)
            if array.shape != (17, 3) or not np.isfinite(array).all():
                raise ValueError('invalid estimated 3D shape/values')
            points[i] = array
            valid3d[i] = True
    xy = np.asarray([f['xy'] for f in obs_frames], dtype=float)
    observed = np.asarray([f['observed'] for f in obs_frames])
    if xy.shape != (len(frames), 17, 2) or not np.isfinite(xy).all():
        raise ValueError('invalid observation XY')
    if observed.shape != (len(frames), 17) or observed.dtype != np.bool_:
        raise ValueError('observed must be a boolean 17-joint mask')
    observed_xy = (xy - xy[:, :1]) * np.array([width, -height])
    # Null frames have zero placeholders and never enter any metric.
    projected, camera = _project(points, reconstruction.get('normalization', {}), height,
                                frames, reconstruction.get('constraints', {}))
    mask = observed & observed[:, :1] & valid3d[:, None]
    mask[:, 0] = False
    # Each joint needs at least two observations for a temporal comparison.
    mask &= (mask.sum(0) >= 2)[None, :]
    counts = mask.sum(0)
    centered = []
    for values in (observed_xy, projected):
        mean = (values * mask[..., None]).sum(0) / np.maximum(counts, 1)[:, None]
        centered.append(np.where(mask[..., None], values - mean, 0))
    n = int(mask.sum())
    a, b = centered
    input_energy, output_energy = float(np.square(a).sum()), float(np.square(b).sum())
    input_rms = float(np.sqrt(input_energy/n)) if n else None
    output_rms = float(np.sqrt(output_energy/n)) if n else None
    # Numerical roundoff of a mathematically static sequence is treated as zero.
    retention = float(np.sqrt(output_energy/input_energy)) if input_energy > 1e-12 else None
    correlation = float(np.clip((a*b).sum()/np.sqrt(input_energy*output_energy), -1, 1)) if input_energy*output_energy > 1e-12 else None
    source_moves = n > 0 and input_rms >= minimum_source_motion_pixels
    motion_gate = None if not source_moves else retention is not None and retention >= min_motion_retention
    correlation_gate = None if not source_moves else correlation is not None and correlation >= min_temporal_correlation
    shoulder = np.linalg.norm(points[:, 11] - points[:, 14], axis=-1)
    hip = np.linalg.norm(points[:, 1] - points[:, 4], axis=-1)

    def width_stats(values, minimum):
        values = values[valid3d]
        return {'min_m': float(values.min()) if len(values) else None,
                'mean_m': float(values.mean()) if len(values) else None,
                'max_m': float(values.max()) if len(values) else None,
                'threshold_m': minimum,
                'below_threshold_fraction': float(np.mean(values < minimum)) if len(values) else None}

    shoulder_stats, hip_stats = width_stats(shoulder, shoulder_min_m), width_stats(hip, hip_min_m)
    anatomy_gate = (shoulder_stats['below_threshold_fraction'] <= max_collapsed_fraction
                    and hip_stats['below_threshold_fraction'] <= max_collapsed_fraction) if valid3d.any() else None
    errors = np.linalg.norm(projected - observed_xy, axis=-1)[mask]
    angles = []
    for start, end in EDGES:
        visible = mask[:, start] & mask[:, end] if start else observed[:, 0] & mask[:, end]
        u, v = observed_xy[:, end]-observed_xy[:, start], projected[:, end]-projected[:, start]
        lengths = np.linalg.norm(u, axis=-1)*np.linalg.norm(v, axis=-1)
        usable = visible & (lengths > 1e-8)
        angles.extend(np.rad2deg(np.arccos(np.clip((u*v).sum(-1)[usable]/lengths[usable], -1, 1))).tolist())
    gates = {
        'collapsed_anatomy': {'ok': anatomy_gate, 'meaning': 'Estimated widths above diagnostic minimum on enough frames'},
        'minimum_motion_retention': {'ok': motion_gate, 'meaning': 'Projected temporal RMS retains enough observed temporal RMS'},
        'minimum_temporal_correlation': {'ok': correlation_gate, 'meaning': 'Centered projected/observed motion has sufficient directional correlation'},
    }
    outcomes = [g['ok'] for g in gates.values()]
    status = ('diagnostic_failed' if False in outcomes else 'inconclusive' if None in outcomes
              else 'no_diagnostic_failure_detected')
    return {
        'schema_version': 'motion-lab-quality-diagnostic-v1', 'status': status,
        'passed': status == 'no_diagnostic_failure_detected', 'accuracy_certified': False,
        'thresholds': thresholds, 'gates': gates, 'camera_assumptions': camera,
        'anatomy': {'frames_with_3d': int(valid3d.sum()), 'shoulder': shoulder_stats, 'hip': hip_stats,
                    'per_frame': [{'timestamp_us': t, 'shoulder_width_m': float(s) if valid else None,
                                   'hip_width_m': float(h) if valid else None}
                                  for t, s, h, valid in zip(times, shoulder, hip, valid3d)]},
        'motion': {'method': 'Per-joint temporal mean removed; RMS is sqrt(mean squared Euclidean pixel displacement). Correlation is cosine of all centered valid XY components.',
                   'compared_joint_samples': n, 'observed_rms_pixels': input_rms,
                   'predicted_projected_rms_pixels': output_rms, 'retention_ratio': retention,
                   'temporal_correlation': correlation, 'source_motion_sufficient': source_moves},
        'reprojection': {'mean_error_pixels': float(errors.mean()) if len(errors) else None,
                         'mean_bone_direction_error_degrees': float(np.mean(angles)) if angles else None,
                         'compared_bone_samples': len(angles)},
        'limitations': ['Arbitrary prototype collapse alarms, not anatomical truth or a 3D accuracy certification',
                        'Camera, metric scale and detector XY can be wrong; matching projection cannot validate depth',
                        'Metrics are pelvis-relative and exclude global travel, null frames and unobserved joints',
                        'A changed render hash proves different pixels, not adequate motion reconstruction'],
    }
