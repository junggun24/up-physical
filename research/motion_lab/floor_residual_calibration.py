"""Fit a bounded camera-space residual with floor and near-threshold training weights."""

from __future__ import annotations

import argparse
from itertools import product
import json
from pathlib import Path

import numpy as np
import torch

from .clock_occlusion_training import STEP_US, _predict_dev
from .floor_recovery_finetune import floor_gates, low_support_pose, pose_blend, validation_rank
from .lifter_precision_finetune import _observations, _score
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import _groups, _locked, _segments, _write_json
from .multiview_lifter import CameraLifter, SCORED_JOINTS


def _features(segment, predicted):
    n = len(predicted)
    torso = predicted[:, 8]
    direction = torso / np.maximum(.01, np.linalg.norm(torso, axis=-1, keepdims=True))
    minimum_ankle_y = predicted[:, [3, 6], 1].min(axis=1, keepdims=True)
    projected = segment.features[:, :51].reshape(n, 17, 3)
    hip_vertical = predicted[:, [1, 4], 1].mean(axis=1, keepdims=True)
    global_features = np.column_stack((direction, minimum_ankle_y, hip_vertical, segment.features[:, 53]))
    return np.concatenate((predicted, projected, np.broadcast_to(global_features[:, None], (n, 17, 6))), axis=-1)


def fit_residual(clips, poses, floor_weight, ridge, near_threshold):
    x = np.concatenate([_features(clip, pred) for clip, pred in zip(clips, poses, strict=True)])
    label = np.concatenate([clip.target for clip in clips])
    valid = np.concatenate([clip.target_valid for clip in clips])
    floor = low_support_pose(label, valid)
    correction = label - np.concatenate(poses)
    valid &= np.isfinite(correction).all(axis=-1) & np.isfinite(x).all(axis=-1)
    mean = np.zeros(x.shape[1:])
    spread = np.ones_like(mean)
    coefficients = np.zeros((17, x.shape[-1] + 1, 3))
    for joint in SCORED_JOINTS:
        use = valid[:, joint]
        inputs, target = x[use, joint], correction[use, joint]
        mean[joint] = inputs.mean(axis=0)
        spread[joint] = inputs.std(axis=0).clip(.05)
        values = np.c_[np.ones(len(inputs)), (inputs - mean[joint]) / spread[joint]]
        weights = 1. + floor_weight * floor[use]
        if near_threshold:
            distance = np.linalg.norm(target, axis=1)
            weights *= 1. + 2. * np.exp(-.5 * ((distance - .15) / .08) ** 2)
        penalty = np.diag(np.r_[.03, np.ones(values.shape[1] - 1)]) * (weights.sum() * ridge)
        robust = weights
        for _ in range(3):
            lhs = values.T @ (robust[:, None] * values) + penalty
            rhs = values.T @ (robust[:, None] * target)
            coefficients[joint] = np.linalg.solve(lhs, rhs)
            residual = np.linalg.norm(target - values @ coefficients[joint], axis=1)
            robust = weights * np.minimum(1., .12 / np.maximum(.001, residual))
    return mean, spread, coefficients


def recover_floor(segment, predicted, parameters, planar, depth):
    mean, spread, coefficients = parameters
    basis = (_features(segment, predicted) - mean) / spread
    shift = np.einsum('njf,jfk->njk', basis, coefficients[:, 1:]) + coefficients[:, 0]
    shift = np.clip(shift, -.12, .12)
    return (predicted + shift * [planar, planar, depth]).astype(np.float32)


def load_model(folder, choice):
    model = CameraLifter()
    path = _locked(folder / choice['checkpoint'], choice['checkpoint_sha256'])
    model.load_state_dict(torch.load(path, weights_only=True, map_location='cpu'))
    return model


def experiment(args):
    torch.set_num_threads(2)
    previous = json.loads((args.parent / 'selection.json').read_text())
    tuned = json.loads((args.finetune / 'selection.json').read_text())
    if (not previous['manifest_sha256'] == tuned['manifest_sha256'] == digest(args.manifest)
            or tuned['parent_sha256'] != previous['selected']['checkpoint_sha256']
            or not tuned['step_us'] == previous['step_us'] == STEP_US):
        raise ValueError('training manifest, time step or model ancestry mismatch')
    base = load_model(args.parent, previous['selected'])
    update = load_model(args.finetune, tuned['selected'])
    groups = _groups(args.manifest)
    train = _segments(groups['train'])[0]
    dev = _observations(groups, args.manifest, args.paired)
    tracked = list(train)
    base_train = _predict_dev(base, {'train': tracked}, 'cpu')['train']
    update_train = _predict_dev(update, {'train': tracked}, 'cpu')['train']
    base_dev = _predict_dev(base, dev, 'cpu')
    update_dev = _predict_dev(update, dev, 'cpu')
    baseline = _score(dev, base_dev)
    candidates = []
    for backbone_weight in (0., tuned['selected']['blend']):
        adjust_train = [pose_blend(a, b, backbone_weight) for a, b in zip(base_train, update_train, strict=True)]
        adjust_dev = {key: [pose_blend(a, b, backbone_weight) for a, b in zip(arrays, update_dev[key], strict=True)]
                      for key, arrays in base_dev.items()}
        for emphasis, ridge, focus in ((2., .12, True), (5., .18, True), (5., .08, False), (9., .30, True)):
            parameters = fit_residual(tracked, adjust_train, emphasis, ridge, focus)
            for xy, z in product((0., .35, .70), (.25, .55, .85, 1.15)):
                predictions = {key: [recover_floor(clip, pose, parameters, xy, z)
                                     for clip, pose in zip(dev[key], arrays, strict=True)]
                               for key, arrays in adjust_dev.items()}
                metrics = _score(dev, predictions)
                gates = floor_gates(metrics, baseline)
                rank = validation_rank(metrics, baseline, gates)
                info = {'backbone_weight': backbone_weight, 'floor_weight': emphasis, 'ridge': ridge,
                        'near_threshold': focus, 'planar_gain': xy, 'depth_gain': z, 'metrics': metrics, 'gates': gates}
                candidates.append((rank, info, parameters))
    candidates.sort(key=lambda row: row[0])
    _, winner, (mean, spread, parameters) = candidates[0]
    args.output.mkdir(parents=True, exist_ok=False)
    coeff = args.output / 'parameters.npz'
    np.savez_compressed(coeff, mean=mean, spread=spread, coefficients=parameters)
    _write_json(args.output / 'selection.json', dict(
        selected=winner, baseline=baseline, parents=[previous['selected'], tuned['selected']],
        history=[row[1] for row in candidates], fit_subjects=previous['train_subjects'],
        development_subjects=previous['development_subjects'], code_sha256=digest(__file__),
        manifest_sha256=digest(args.manifest), parameters_sha256=digest(coeff), step_us=STEP_US,
    ))
    print(json.dumps(winner, indent=2), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('manifest', 'paired', 'parent', 'finetune', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    experiment(parser.parse_args())


if __name__ == '__main__':
    main()
