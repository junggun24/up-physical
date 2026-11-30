"""Select a gap-safe temporal filter on validation data and compare it on S8."""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np
import torch

from .floor_motion_evaluation import paired_pose_comparison
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import _code_fingerprints, _groups, _locked, _predict, _segments, _write_json
from .multiview_lifter import CameraLifter

FILTERS = (('raw', 0), ('gaussian', 1), ('gaussian', 2), ('gaussian', 3),
           ('quadratic', 2), ('quadratic', 3), ('quadratic', 4))


def smooth_motion(prediction, time_us, state, method, radius):
    """Filter symmetric local runs while retaining every explicit sample gap."""
    if (method, radius) not in FILTERS:
        raise ValueError('unsupported temporal filter')
    result = prediction.copy()
    if radius == 0 or len(result) < 2:
        return result
    times = np.asarray(time_us, dtype=np.float64)
    period = np.median(np.diff(times))
    available = np.isfinite(prediction).all(axis=(1, 2)) & (np.asarray(state) > 0)
    cuts = np.r_[True, (np.diff(times) > 1.5 * period) | ~available[1:] | ~available[:-1]
                 | (np.asarray(state)[1:] == 2), True]
    edges = np.flatnonzero(cuts)
    for start, stop in zip(edges[:-1], edges[1:]):
        for frame in range(start + radius, stop - radius):
            window = slice(frame - radius, frame + radius + 1)
            dt = (times[window] - times[frame]) / period
            if method == 'gaussian':
                weights = np.exp(-0.5 * (dt / (0.6 * radius)) ** 2)
                weights /= weights.sum()
            else:
                basis = np.column_stack((np.ones_like(dt), dt, dt ** 2))
                weights = np.linalg.pinv(basis)[0]
            result[frame] = np.einsum('t,tjc->jc', weights, prediction[window])
    return result


def _comparison(segments, baseline, candidate, baseline_states=None):
    weights, velocity = [], []
    clips = {}
    if baseline_states is None:
        baseline_states = [s.states for s in segments]
    for s, before, after, states in zip(segments, baseline, candidate, baseline_states, strict=True):
        original = np.isfinite(before).all(axis=(1, 2))
        updated = np.isfinite(after).all(axis=(1, 2))
        row = paired_pose_comparison(before, original, after, updated, s.target, s.target_valid,
                                     times=s.times, old_tracking_state=states, new_tracking_state=s.states)
        clips[s.name] = row
        weights.append(row['common_GT_joint_samples'])
        velocity.append(row['common_velocity_joint_pairs'])
    if not all(v > 0 for v in weights + velocity):
        raise ValueError('each clip needs paired positions and contiguous velocity observations')
    summary = {'clips': clips}
    for kind in ('old', 'new'):
        def weighted(metric, counts):
            return float(np.average([metric(row) for row in clips.values()], weights=counts))

        summary[kind] = {
            'common_mpjpe_mm': weighted(lambda row: 1000 * row[kind + '_common_MPJPE_m'], weights),
            'common_velocity_error_m_per_s': weighted(lambda row: row['common_velocity_error_m_per_s'][kind], velocity),
            'all_pck150': weighted(lambda row: row[kind + '_all_native_PCK150']['PCK150_missing_predictions_fail'],
                                   [row[kind + '_all_native_PCK150']['all_native_GT_joint_samples'] for row in clips.values()]),
        }
    return summary


def _filtered(segments, poses, method, radius):
    return [smooth_motion(p, s.times, s.states, method, radius) for s, p in zip(segments, poses, strict=True)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ('manifest', 'run', 'paired', 'output'):
        parser.add_argument('--' + flag, type=Path, required=True)
    parser.add_argument('--research-only', action='store_true', required=True)
    args = parser.parse_args()
    torch.set_num_threads(2)
    selection = json.loads((args.run / 'selection.json').read_text())
    if selection['manifest_sha256'] != digest(args.manifest) or selection['source_code_sha256'] != _code_fingerprints():
        raise ValueError('review inputs differ from frozen training run')
    checkpoint = _locked(args.run / selection['checkpoint'], selection['checkpoint_sha256'])
    model = CameraLifter()
    model.load_state_dict(torch.load(checkpoint, map_location='cpu', weights_only=True))
    groups = _groups(args.manifest)
    validation, _ = _segments(groups['validation'])
    raw = _predict(model, validation, 'cpu')
    candidates = []
    for method, radius in FILTERS:
        compared = _comparison(validation, raw, _filtered(validation, raw, method, radius))
        before, after = compared['old'], compared['new']
        feasible = (after['common_mpjpe_mm'] <= 1.02 * before['common_mpjpe_mm']
                    and after['all_pck150'] >= before['all_pck150'] - 0.005)
        candidates.append({'method': method, 'radius': radius, 'allowed_by_position': feasible, **after})
    winner = min((r for r in candidates if r['allowed_by_position']), key=lambda r: r['common_velocity_error_m_per_s'])
    args.output.mkdir(parents=True, exist_ok=False)
    _write_json(args.output / 'selection.json', {
        'checkpoint_sha256': selection['checkpoint_sha256'], 'code_sha256': digest(__file__),
        'policy': 'S7 min velocity error with <=2% position error increase and <=0.5 pp PCK loss',
        'candidates': candidates, 'selected': winner,
    })

    registry = json.loads((args.paired / 'test-materialization-registry.json').read_text())
    caches = {row['segment_id']: row for row in registry['segments']}
    for spec in groups['test']:
        row = caches[spec['segment_id']]
        spec.update(tracking_manifest_path=row['new_tracking_manifest_path'],
                    tracking_manifest_sha256=row['new_tracking_manifest_sha256'])
    test, _ = _segments(groups['test'])
    test_raw, historical, historical_states = [], [], []
    raw_report = json.loads((args.run / 'S8' / 'report.json').read_text())
    if raw_report['checkpoint_sha256'] != selection['checkpoint_sha256']:
        raise ValueError('stored predictions differ from the selected checkpoint')
    for s in test:
        historical_path = args.paired / 'new' / s.name / 'predictions.npz'
        _locked(historical_path, raw_report['baseline_prediction_sha256'][s.name])
        with (np.load(args.run / 'S8' / f'{s.name}.npz', allow_pickle=False) as new,
              np.load(historical_path, allow_pickle=False) as old):
            for archive in (new, old):
                if (not np.array_equal(s.frames, archive['source_frame_indices'])
                        or not np.array_equal(s.times, archive['timestamps_us'])):
                    raise ValueError('test frame IDs or clock differ from validation experiment protocol')
            test_raw.append(new['prediction'])
            historical.append(np.where(old['prediction_valid_mask'][:, None, None], old['prediction'], np.nan))
            historical_states.append(old['tracking_state'])
    result = _filtered(test, test_raw, winner['method'], winner['radius'])
    report = {'scope': 'Previously scored S8. Filter selected using only S7.', 'selected': winner,
              'against_raw': _comparison(test, test_raw, result),
              'against_historical': _comparison(test, historical, result, historical_states)}
    for s, prediction in zip(test, result, strict=True):
        np.savez_compressed(args.output / f'{s.name}.npz', prediction=prediction,
                            source_frame_indices=s.frames, timestamps_us=s.times)
    _write_json(args.output / 'report.json', report)
    print(json.dumps({'selected': winner, 'baseline': report['against_historical']['old'],
                      'candidate': report['against_historical']['new']}, indent=2))


if __name__ == '__main__':
    main()
