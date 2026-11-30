"""Run the calibrated lifter on locally licensed MPI-INF-3DHP research assets."""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import time

import numpy as np
from scipy.io import loadmat
import torch
from torch.nn import functional as F

from .mpi_inf_3dhp import DIRECT, digest, read_calibration
from .multiview_lifter import (
    CameraLifter, SCORED_JOINTS, camera_features, context_indices, paired_metrics, uncrop_landmarks,
)
from .tracked_motion_data import _targets_from_camera_points
from .tracked_motion_model import IMAGE33_DIRECT

SCHEMA = 'mpi-calibrated-lifter-v1'


@dataclass
class Segment:
    name: str
    frames: np.ndarray
    times: np.ndarray
    features: np.ndarray
    states: np.ndarray
    target: np.ndarray
    target_valid: np.ndarray


def _locked(path, sha):
    path = Path(path)
    if digest(path) != sha:
        raise ValueError(f'asset fingerprint mismatch: {path}')
    return path


def _groups(manifest):
    groups = {'train': [], 'validation': [], 'test': []}
    subjects = {}
    ids = set()
    for row in json.loads(Path(manifest).read_text())['segments']:
        split, subject, name = row['split'], row['subject_id'], row['segment_id']
        if split not in groups or name in ids or subjects.setdefault(subject, split) != split:
            raise ValueError('duplicate segments or subject overlap across splits')
        if row['fps'] not in (25, 50) or row['camera_id'] != 0 or row['frame_stop'] <= row['frame_start']:
            raise ValueError('experiment expects positive 25 or 50 Hz camera-0 source intervals')
        ids.add(name)
        groups[split].append(row)
    if not all(groups.values()):
        raise ValueError('all three subject-separated splits are required')
    return groups


def _annotation_wire(spec, *, all_views):
    path = _locked(spec['annotation_path'], spec['annotation_sha256'])
    fields = ['cameras', 'frames', 'annot3'] + (['annot2'] if all_views else [])
    wire = loadmat(path, variable_names=fields)
    frame_ids = wire['frames'].reshape(-1).astype(np.int64)
    cameras = wire['cameras'].reshape(-1).astype(int)
    if ((np.diff(frame_ids) <= 0).any() or len(np.unique(cameras)) != len(cameras)
            or 0 not in cameras or wire['annot3'].size != len(cameras)):
        raise ValueError(f'invalid source annotations: {path}')
    return wire, frame_ids, cameras


def _mapped_xy(xy, confidence, mapping):
    result = np.zeros((len(xy), 17, 2))
    score = np.zeros((len(xy), 17))
    for destination, source in mapping.items():
        result[:, destination] = xy[:, source]
        score[:, destination] = confidence[:, source]
    for destination, a, b in ((0, 1, 4), (8, 11, 14), (7, 0, 8)):
        result[:, destination] = (result[:, a] + result[:, b]) / 2
        score[:, destination] = np.minimum(score[:, a], score[:, b])
    return result, score


def _cached_landmarks(path, sha, spec, frames, times, size):
    path = _locked(path, sha)
    metadata = json.loads(path.read_text())
    if (metadata['source_video_sha256'] != spec['source_video_sha256']
            or metadata.get('test_detector_injected') is not False):
        raise ValueError(f'cache does not describe the real source: {path}')
    archive = _locked(path.parent / metadata['arrays_path'], metadata['arrays_sha256'])
    side = metadata['config']['base_temporal']['image_tracking']['crop_side']
    with np.load(archive, allow_pickle=False) as data:
        if (not np.array_equal(data['source_frame_indices'], frames)
                or not np.array_equal(data['source_timestamps_us'], times)
                or not np.all(data['native_size'] == size)):
            raise ValueError(f'cache frame, clock or image geometry mismatch: {path}')
        xy = uncrop_landmarks(data['image_joints_xy'], data['crop_transform'], side)
        confidence = np.where(data['valid_mask'] & data['frame_valid'][:, None], data['confidence'], 0)
        states = np.where(data['frame_valid'], np.maximum(data['tracking_state'], 1), 0)
    return *_mapped_xy(xy, confidence, IMAGE33_DIRECT), states


def _segments(specs, *, all_views=False):
    detected, annotations = [], []
    subjects = {}
    for spec in specs:
        subjects.setdefault(spec['subject_id'], []).append(spec)
    for subject_specs in subjects.values():
        first = subject_specs[0]
        wire, frame_ids, cameras = _annotation_wire(first, all_views=all_views)
        calibration_path = _locked(first['calibration_path'], first['calibration_sha256'])
        for camera in cameras if all_views else [0]:
            camera = int(camera)
            calibration = read_calibration(calibration_path, camera)
            k, size = calibration['K'], calibration['image_size']
            cell = int(np.flatnonzero(cameras == camera)[0])
            points = wire['annot3'].flat[cell].reshape(len(frame_ids), 28, 3)
            for spec in subject_specs:
                if any(spec[key] != first[key] for key in ('capture_id', 'annotation_sha256', 'calibration_sha256')):
                    raise ValueError('expected one source capture and calibration per participant')
                frames = np.arange(spec['frame_start'], spec['frame_stop'])
                times = frames * (1_000_000 // spec['fps'])
                rows = np.searchsorted(frame_ids, frames)
                if (rows >= len(frame_ids)).any() or not np.array_equal(frame_ids[rows], frames):
                    raise ValueError('annotation rows do not match source frame IDs')
                target, mask = _targets_from_camera_points(points[rows] / 1000)
                mask[:, 0] = False
                target, mask = target.numpy(), mask.numpy()
                name = spec['segment_id']
                if all_views:
                    xy = wire['annot2'].flat[cell].reshape(len(frame_ids), 28, 2)[rows]
                    visible = (np.isfinite(xy).all(axis=-1) & (xy >= 0).all(axis=-1)
                               & (xy < size).all(axis=-1) & (points[rows, :, 2] > 0))
                    image, confidence = _mapped_xy(np.where(visible[..., None], xy, 0), visible, DIRECT)
                    annotations.append(Segment(f'{name}:view{camera}', frames, times,
                                               camera_features(image, confidence, k, times),
                                               np.ones(len(frames), dtype=np.int8), target, mask))
                if camera == 0:
                    image, confidence, states = _cached_landmarks(spec['tracking_manifest_path'],
                         spec['tracking_manifest_sha256'], spec, frames, times, size)
                    detected.append(Segment(name, frames, times, camera_features(image, confidence, k, times),
                                            states, target, mask))
    return detected, annotations


class WindowPool:
    def __init__(self, segments, radius):
        features, target, valid, windows = [], [], [], []
        offset = 0
        for s in segments:
            features.append(s.features)
            target.append(s.target)
            valid.append(s.target_valid & (s.states > 0)[:, None])
            rows = context_indices(s.times, s.states, radius)
            windows.append(rows[(s.states > 0) & s.target_valid.any(axis=1)] + offset)
            offset += len(s.frames)
        self.features = np.concatenate(features)
        self.target = np.concatenate(target)
        self.valid = np.concatenate(valid)
        self.windows = np.concatenate(windows)
        if not len(self.windows):
            raise ValueError('training pool has no supervised windows')

    def sample(self, rng, batch, *, corrupt):
        rows = self.windows[rng.integers(len(self.windows), size=batch)]
        features = self.features[rows]
        if corrupt:
            joints = features[..., :51].reshape(batch, rows.shape[1], 17, 3)
            # Shared offsets mimic annotator/detector disagreement without injecting frame jitter.
            bias = rng.normal(0, 0.025, (batch, 1, 17, 2))
            noise = rng.normal(0, 0.008, joints[..., :2].shape)
            missed = (rng.random((batch, 1, 17)) < 0.10) | (rng.random(joints.shape[:-1]) < 0.03)
            observed = (joints[..., 2] > 0) & ~missed
            joints[..., :2] = np.where(observed[..., None], joints[..., :2] + bias + noise, 0)
            confidence = rng.uniform(0.55, 1, (batch, 1, 17))
            joints[..., 2] = np.where(observed, confidence * joints[..., 2], 0)
        return features, self.target[rows], self.valid[rows]


@torch.inference_mode()
def _predict(model, segments, device):
    model.eval()
    result = []
    for s in segments:
        windows = context_indices(s.times, s.states, model.radius)
        prediction = np.full(s.target.shape, np.nan, dtype=np.float32)
        for rows in np.array_split(np.flatnonzero(s.states > 0), max(1, (len(s.frames) + 127) // 128)):
            if len(rows):
                x = torch.from_numpy(s.features[windows[rows]]).to(device)
                prediction[rows] = model(x)[:, model.radius].cpu().numpy()
        result.append(prediction)
    return result


def _metrics(predictions, baseline, segments):
    return paired_metrics(np.concatenate(predictions), np.concatenate(baseline),
                          np.concatenate([s.target for s in segments]),
                          np.concatenate([s.target_valid for s in segments]))


def _write_json(path, value):
    with path.open('x') as output:
        json.dump(value, output, indent=2, allow_nan=False)
        output.write('\n')


def _train(args):
    torch.manual_seed(args.seed)
    rng = np.random.default_rng(args.seed)
    groups = _groups(args.manifest)
    multi = args.training_data == 'multiview'
    detected, annotations = _segments(groups['train'], all_views=multi)
    validation, _ = _segments(groups['validation'])
    device = torch.device(args.device)
    model = CameraLifter().to(device)
    real = WindowPool(detected, model.radius)
    other = WindowPool(annotations, model.radius) if multi else None
    optimizer = torch.optim.AdamW(model.parameters(), lr=0.0015)
    schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=0.00015)
    args.output.mkdir(parents=True, exist_ok=False)
    best = None
    started = time.monotonic()
    for step in range(1, args.steps + 1):
        model.train()
        source = other if multi and step % 5 not in (0, 1) else real
        features, target, mask = (torch.from_numpy(x).to(device) for x in source.sample(rng, 48, corrupt=source is other))
        predicted = model(features)
        r = model.radius
        central = slice(r - 2, r + 3)
        error = F.smooth_l1_loss(predicted[:, central], target[:, central], beta=0.07, reduction='none')
        weight = mask[:, central, :, None] * predicted.new_tensor([1, 1, 1.75])
        velocity = F.smooth_l1_loss(torch.diff(predicted[:, central], dim=1),
                                    torch.diff(target[:, central], dim=1), beta=0.03, reduction='none')
        velocity_mask = mask[:, r - 2:r + 2] & mask[:, r - 1:r + 3]
        loss = ((error * weight).sum() / weight.sum().clamp_min(1)
                + 0.35 * (velocity.mean(dim=-1) * velocity_mask).sum() / velocity_mask.sum().clamp_min(1))
        if not torch.isfinite(loss).item():
            raise ValueError('nonfinite training loss')
        optimizer.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 2, error_if_nonfinite=True)
        optimizer.step()
        schedule.step()
        if step == 1 or step % 250 == 0 or step == args.steps:
            predictions = _predict(model, validation, device)
            metrics = _metrics(predictions, predictions, validation)
            score = metrics['candidate_all_pck150']
            if score is None or not metrics['candidate_valid_frame_count']:
                raise ValueError('validation contains no usable poses')
            receipt = {'step': step, 'loss': float(loss.item()), 'elapsed_seconds': time.monotonic() - started, **metrics}
            print(json.dumps(receipt), flush=True)
            if best is None or score > best['candidate_all_pck150']:
                best = receipt
                checkpoint = args.output / f'step-{step:05}.pt'
                torch.save(model.state_dict(), checkpoint)
    _write_json(args.output / 'selection.json', {
        'schema': SCHEMA, 'manifest_sha256': digest(args.manifest), 'checkpoint': checkpoint.name,
        'checkpoint_sha256': digest(checkpoint), 'source_code_sha256': _code_fingerprints(),
        'training_data': args.training_data, 'rights': 'MPI-INF-3DHP non-commercial research only',
        'seed': args.seed, 'device': args.device, 'steps': args.steps, 'parameter_count': sum(p.numel() for p in model.parameters()),
        'detector_training_windows': len(real.windows),
        'multiview_annotation_windows': len(other.windows) if multi else 0,
        'train_subjects': sorted({row['subject_id'] for row in groups['train']}),
        'validation_subjects': sorted({row['subject_id'] for row in groups['validation']}), 'selected': best,
    })


def _code_fingerprints():
    return {name: digest(Path(__file__).with_name(name))
            for name in ('mpi_lifter_experiment.py', 'multiview_lifter.py')}


def _evaluate(args):
    selection = json.loads((args.run / 'selection.json').read_text())
    if (selection['schema'] != SCHEMA or selection['manifest_sha256'] != digest(args.manifest)
            or selection['source_code_sha256'] != _code_fingerprints()):
        raise ValueError('evaluation code or source manifest differs from the validation-selected run')
    checkpoint = _locked(args.run / selection['checkpoint'], selection['checkpoint_sha256'])
    paired = json.loads((args.paired / 'test-materialization-registry.json').read_text())
    cache_rows = {row['segment_id']: row for row in paired['segments']}
    specs = _groups(args.manifest)['test']
    for spec in specs:
        row = cache_rows[spec['segment_id']]
        if any(spec[key] != row[key] for key in ('subject_id', 'source_video_sha256', 'annotation_sha256',
                                                'frame_start', 'frame_stop', 'source_video_frame_count')):
            raise ValueError('historical comparison is from a different source interval')
        spec['tracking_manifest_path'] = row['new_tracking_manifest_path']
        spec['tracking_manifest_sha256'] = row['new_tracking_manifest_sha256']
    test, _ = _segments(specs)
    model = CameraLifter()
    model.load_state_dict(torch.load(checkpoint, map_location='cpu', weights_only=True))
    predictions = _predict(model, test, 'cpu')
    previous, fingerprints = [], {}
    for segment in test:
        path = args.paired / 'new' / segment.name / 'predictions.npz'
        fingerprints[segment.name] = digest(path)
        with np.load(path, allow_pickle=False) as raw:
            if (not np.array_equal(segment.frames, raw['source_frame_indices'])
                    or not np.array_equal(segment.times, raw['timestamps_us'])):
                raise ValueError('historical predictions differ from the comparison frame IDs/clock')
            previous.append(np.where(raw['prediction_valid_mask'][:, None, None], raw['prediction'], np.nan))
    report = {'schema': SCHEMA, 'checkpoint_sha256': selection['checkpoint_sha256'],
              'subject_ids': sorted({row['subject_id'] for row in specs}),
              'frames': sum(len(s.frames) for s in test), 'scored_joints': SCORED_JOINTS,
              'baseline_prediction_sha256': fingerprints, 'overall': _metrics(predictions, previous, test),
              'segments': {s.name: _metrics([a], [b], [s]) for s, a, b in zip(test, predictions, previous)},
              'scope': 'Known MPI camera, previously used historical benchmark, new weights did not train on this participant.'}
    args.output.mkdir(parents=True, exist_ok=False)
    for segment, prediction in zip(test, predictions):
        np.savez_compressed(args.output / f'{segment.name}.npz', prediction=prediction,
                            source_frame_indices=segment.frames, timestamps_us=segment.times)
    _write_json(args.output / 'report.json', report)
    print(json.dumps(report, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', type=Path, required=True)
    parser.add_argument('--research-only', action='store_true', required=True)
    subparsers = parser.add_subparsers(dest='command', required=True)
    train = subparsers.add_parser('train')
    train.add_argument('--training-data', choices=('multiview', 'detector'), required=True)
    train.add_argument('--steps', type=int, required=True)
    train.add_argument('--seed', type=int, default=23)
    train.add_argument('--device', choices=('cpu', 'mps'), default='cpu')
    train.add_argument('--output', type=Path, required=True)
    test = subparsers.add_parser('evaluate')
    test.add_argument('--run', type=Path, required=True)
    test.add_argument('--paired', type=Path, required=True)
    test.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    torch.set_num_threads(2)
    if args.command == 'train':
        if not 1 <= args.steps <= 20_000:
            parser.error('--steps must be in 1..20000')
        _train(args)
    else:
        _evaluate(args)


if __name__ == '__main__':
    main()
