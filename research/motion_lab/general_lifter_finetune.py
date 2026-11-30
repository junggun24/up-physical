"""Fine-tune a calibrated lifter on subject-separated general RGB motion."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import time

import numpy as np
import torch
from torch.nn import functional as F

from .lifter_motion_review import _comparison, _filtered
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import WindowPool, _code_fingerprints, _groups, _locked, _metrics, _predict, _segments, _write_json
from .multiview_lifter import CameraLifter


_MIRROR = [0, 4, 5, 6, 1, 2, 3, 7, 8, 9, 10, 14, 15, 16, 11, 12, 13]
_BONES_FROM = [1, 2, 4, 5, 7, 8, 8, 11, 12, 14, 15]
_BONES_TO = [2, 3, 5, 6, 8, 11, 14, 12, 13, 15, 16]
_FILTER = ('gaussian', 3)
_PROFILES = {'balanced': 1., 'motion': 2.75}


def mirror_samples(features, target, mask):
    mirrored = features.copy()
    joints = mirrored[..., :51].reshape(*features.shape[:-1], 17, 3)
    joints[...] = joints[..., _MIRROR, :]
    joints[..., 0] *= -1
    mirrored[..., 51] *= -1
    points = target[..., _MIRROR, :].copy()
    points[..., 0] *= -1
    return mirrored, points, mask[..., _MIRROR]


def movement_loss(prediction, target, valid, elapsed, velocity_weight):
    """Supervise position, bone length and displacement per reference 40ms."""
    weight = valid[..., None] * prediction.new_tensor([1., 1., 1.5])
    pointwise = F.smooth_l1_loss(prediction, target, beta=.07, reduction='none')
    position = (pointwise * weight).sum() / weight.sum().clamp_min(1)
    delta_error = torch.diff(prediction - target, dim=1) / elapsed[:, 1:, None, None]
    motion = F.smooth_l1_loss(delta_error, torch.zeros_like(delta_error), beta=.025, reduction='none').mean(-1)
    paired = valid[:, 1:] & valid[:, :-1]
    velocity = (motion * paired).sum() / paired.sum().clamp_min(1)

    def bone_lengths(joints):
        return torch.linalg.vector_norm(joints[..., _BONES_FROM, :] - joints[..., _BONES_TO, :], dim=-1)

    bone_error = F.smooth_l1_loss(bone_lengths(prediction), bone_lengths(target), beta=.04, reduction='none')
    bone_mask = valid[..., _BONES_FROM] & valid[..., _BONES_TO]
    bone = (bone_error * bone_mask).sum() / bone_mask.sum().clamp_min(1)
    return position + velocity_weight * velocity + .15 * bone


def _summarize(segments, baseline, candidate):
    # Native frame prediction and the same playback filter for both models.
    return {'raw': _comparison(segments, baseline, candidate),
            'playback': _comparison(segments, _filtered(segments, baseline, *_FILTER),
                                    _filtered(segments, candidate, *_FILTER)),
            'coverage_and_depth': _metrics(candidate, baseline, segments)}


def _load_test_specs(specs, paired):
    registry = json.loads((paired / 'test-materialization-registry.json').read_text())
    rows = {row['segment_id']: row for row in registry['segments']}
    result = []
    for spec in specs:
        row = rows[spec['segment_id']]
        for key in ('subject_id', 'source_video_sha256', 'annotation_sha256', 'frame_start', 'frame_stop',
                    'source_video_frame_count'):
            if spec[key] != row[key]:
                raise ValueError(f'test source mismatch: {spec["segment_id"]} {key}')
        result.append(dict(spec, tracking_manifest_path=row['new_tracking_manifest_path'],
                           tracking_manifest_sha256=row['new_tracking_manifest_sha256']))
    return result


def experiment(args):
    torch.set_num_threads(2)
    groups = _groups(args.manifest)
    manifest_sha = digest(args.manifest)
    parent = json.loads((args.baseline / 'selection.json').read_text())
    if parent['manifest_sha256'] != manifest_sha or parent['source_code_sha256'] != _code_fingerprints():
        raise ValueError('baseline weights do not belong to this frozen experiment manifest')
    original = _locked(args.baseline / parent['checkpoint'], parent['checkpoint_sha256'])
    state = torch.load(original, map_location='cpu', weights_only=True)
    model = CameraLifter()
    model.load_state_dict(state)
    train, _ = _segments(groups['train'])
    validation, _ = _segments(groups['validation'])
    baseline = _predict(model, validation, 'cpu')
    reference = _summarize(validation, baseline, baseline)['playback']['old']
    pool = WindowPool(train, model.radius)
    args.output.mkdir(parents=True, exist_ok=False)
    print(json.dumps({'validation_baseline': reference, 'device': args.device,
                      'training_windows': len(pool.windows)}), flush=True)
    best = None
    candidates = []
    started = time.monotonic()
    for name, velocity_weight in _PROFILES.items():
        rng = np.random.default_rng(args.seed)
        torch.manual_seed(args.seed)
        model.load_state_dict(state)
        model.to(args.device)
        optimizer = torch.optim.AdamW(model.parameters(), lr=.00022, foreach=False)
        schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=.000035)
        for step in range(1, args.steps + 1):
            model.train()
            x, y, mask = pool.sample(rng, 48, corrupt=False)
            flipped = rng.random(len(x)) < .5
            x[flipped], y[flipped], mask[flipped] = mirror_samples(x[flipped], y[flipped], mask[flipped])
            x, y, mask = (torch.from_numpy(a).to(args.device) for a in (x, y, mask))
            mid = slice(model.radius - 2, model.radius + 3)
            loss = movement_loss(model(x)[:, mid], y[:, mid], mask[:, mid], x[:, mid, -1].exp(), velocity_weight)
            if not np.isfinite(loss.item()):
                raise ValueError('fine-tuning produced nonfinite loss')
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2, error_if_nonfinite=True)
            optimizer.step()
            schedule.step()
            if step not in (1, args.steps) and step % 100:
                continue
            raw = _predict(model, validation, args.device)
            summary = _comparison(validation, _filtered(validation, baseline, *_FILTER),
                                  _filtered(validation, raw, *_FILTER))['new']
            position = summary['common_mpjpe_mm'] / reference['common_mpjpe_mm']
            velocity = summary['common_velocity_error_m_per_s'] / reference['common_velocity_error_m_per_s']
            eligible = position <= 1.005 and summary['all_pck150'] >= reference['all_pck150'] - .005
            row = dict(profile=name, step=step, loss=loss.item(), elapsed_seconds=time.monotonic() - started,
                       eligible=eligible, score=(position + velocity) / 2, **summary)
            candidates.append(row)
            print(json.dumps(row), flush=True)
            if eligible and (best is None or row['score'] < best['score']):
                checkpoint = args.output / f'{name}-{step:05}.pt'
                torch.save({k: v.cpu() for k, v in model.state_dict().items()}, checkpoint)
                best = dict(row, checkpoint=checkpoint.name, checkpoint_sha256=digest(checkpoint))
    if best is None:
        raise ValueError('no fine-tuned checkpoint met the predeclared validation guards')
    selection = dict(manifest_sha256=manifest_sha, baseline_sha256=digest(original), code_sha256=digest(__file__),
                     experiment_device=args.device, optimization_steps_per_profile=args.steps, seed=args.seed,
                     train_subjects=sorted({s['subject_id'] for s in groups['train']}), training_windows=len(pool.windows),
                     validation_subjects=sorted({s['subject_id'] for s in groups['validation']}),
                     validation_baseline=reference, profiles=_PROFILES, candidate_steps=candidates, selected=best,
                     selection_rule='Min mean validation position/velocity ratio with <=0.5% MPJPE and <=0.5pp PCK regressions',
                     rights='MPI-INF-3DHP non-commercial research only')
    _write_json(args.output / 'selection.json', selection)

    # Test tracking and labels are first loaded after the candidate is recorded.
    test, _ = _segments(_load_test_specs(groups['test'], args.paired))
    model.cpu().load_state_dict(state)
    before = _predict(model, test, 'cpu')
    chosen = _locked(args.output / best['checkpoint'], best['checkpoint_sha256'])
    model.load_state_dict(torch.load(chosen, map_location='cpu', weights_only=True))
    after = _predict(model, test, 'cpu')
    report = _summarize(test, before, after)
    report.update(checkpoint_sha256=digest(chosen), baseline_sha256=digest(original),
                  test_subjects=sorted({s['subject_id'] for s in groups['test']}),
                  test_frames=sum(len(s.frames) for s in test), playback_filter=list(_FILTER))
    _write_json(args.output / 'S8-report.json', report)
    for s, a, b in zip(test, after, before, strict=True):
        np.savez_compressed(args.output / f'{s.name}.npz', baseline=b, fine_tuned=a,
                            source_frame_indices=s.frames, timestamps_us=s.times)
    print(json.dumps({'selected': best, 'S8': {k: {x: report[k][x] for x in ('old', 'new')}
                                                for k in ('raw', 'playback')}}), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ('manifest', 'baseline', 'paired', 'output'):
        parser.add_argument('--' + flag, type=Path, required=True)
    parser.add_argument('--steps', type=int, default=700)
    parser.add_argument('--seed', type=int, default=23)
    parser.add_argument('--device', choices=('cpu', 'mps'), default='cpu')
    parser.add_argument('--research-only', action='store_true', required=True)
    args = parser.parse_args()
    if not 1 <= args.steps <= 5000:
        parser.error('--steps must be in 1..5000')
    if args.device == 'mps' and not torch.backends.mps.is_available():
        parser.error('MPS is unavailable in this process')
    experiment(args)


if __name__ == '__main__':
    main()
