"""Preserve clock-based lifting while adding supervision for low-support poses."""

from __future__ import annotations

import argparse
from copy import copy
import json
from pathlib import Path

import numpy as np
import torch
from torch.nn import functional as F

from .clock_occlusion_training import ClockWindowPool, STEP_US, _predict_dev, weighted_motion_loss
from .general_lifter_finetune import mirror_samples
from .lifter_precision_finetune import _observations, _score, localization_loss
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import _groups, _locked, _segments, _write_json
from .multiview_lifter import CameraLifter

PROFILES = {
    'depth': {'learning_rate': .000075, 'floor_fraction': .375, 'z_weight': 1.7, 'pck_weight': .20},
    'threshold': {'learning_rate': .00009, 'floor_fraction': .50, 'z_weight': 1.1, 'pck_weight': .40},
}


def low_support_pose(target, valid):
    """Find compact or near-horizontal poses using training targets only."""
    ankles = -target[..., [3, 6], 1].min(axis=-1)
    torso = target[..., 8, :]
    upright = torso[..., 1] / np.maximum(np.linalg.norm(torso, axis=-1), .01)
    reliable = valid[..., [3, 6, 8]].all(axis=-1)
    return reliable & ((ankles < .36) | ((ankles < .55) & (upright < .62)))


def floor_pool(source, radius):
    centers = source.windows[:, radius]
    keep = low_support_pose(source.targets[centers], source.valid[centers])
    floor = copy(source)
    floor.windows = source.windows[keep]
    floor.fast = np.flatnonzero(np.isin(np.flatnonzero(keep), source.fast))
    if not len(floor.windows):
        raise ValueError('training split does not provide low-support examples')
    return floor


def floor_gates(candidate, prior):
    floor, before = candidate['S8-floor'], prior['S8-floor']
    return {
        'floor_pck': floor['pck'] > before['pck'],
        'floor_depth': floor['depth'] <= before['depth'],
        'floor_speed': floor['speed'] <= before['speed'] * 1.005,
        'floor_position': floor['position'] <= before['position'],
        'general_speed': all(candidate[key]['speed'] <= prior[key]['speed'] * 1.005 for key in ('S7', 'S8')),
        'general_depth': all(candidate[key]['depth'] <= prior[key]['depth'] * 1.005 for key in ('S7', 'S8')),
        'general_pck': all(candidate[key]['pck'] >= prior[key]['pck'] - .0075 for key in ('S7', 'S8')),
    }


def pose_blend(base, tuned, weight):
    return base + (tuned - base) * weight


def train_batch(source, floor, profile, rng, model, parent_model, device):
    floor_n = round(48 * profile['floor_fraction'])
    x, target, valid, dt = (np.concatenate(pair) for pair in zip(source.sample(rng, 48 - floor_n),
                                                               floor.sample(rng, floor_n), strict=True))
    floor_labels = low_support_pose(target, valid)
    flip = rng.random(len(x)) < .5
    x[flip], target[flip], valid[flip] = mirror_samples(x[flip], target[flip], valid[flip])
    x, target, valid, dt, floor_labels = (torch.from_numpy(a).to(device) for a in (x, target, valid, dt, floor_labels))
    mid = model.radius
    central = slice(mid - 2, mid + 3)
    prediction = model(x)[:, central]
    y, mask, low = target[:, central], valid[:, central], floor_labels[:, central, None]
    # Keep the original native-time recovery objective alongside the floor threshold.
    primary = weighted_motion_loss(prediction, y, mask, dt[:, mid - 2:mid + 2], x[:, central, 2:51:3].eq(0))
    floor_precision = localization_loss(prediction, y, mask & low, profile['z_weight'], profile['pck_weight'])
    with torch.no_grad():
        prior = parent_model(x)[:, central]
    shift = F.smooth_l1_loss(prediction, prior, beta=.025, reduction='none').mean(dim=-1)
    general = mask & ~low
    preserve = (shift * general).sum() / general.sum().clamp_min(1)
    return primary + floor_precision + 1.2 * preserve


def validation_rank(scores, baseline, gates):
    floor, old = scores['S8-floor'], baseline['S8-floor']
    preserve = sum(gates[key] for key in gates if key != 'floor_pck')
    penalty = (floor['depth'] / old['depth'] + floor['speed'] / old['speed']) / 2
    return (not gates['floor_pck'], -preserve, -floor['pck'], penalty)


def experiment(args):
    torch.set_num_threads(2)
    manifest_sha = digest(args.manifest)
    parent_selection = json.loads((args.parent / 'selection.json').read_text())
    if parent_selection['manifest_sha256'] != manifest_sha or parent_selection['step_us'] != STEP_US:
        raise ValueError('parent split and time context must match the floor experiment')
    selected = parent_selection['selected']
    parent_path = _locked(args.parent / selected['checkpoint'], selected['checkpoint_sha256'])
    weights = torch.load(parent_path, weights_only=True, map_location='cpu')
    reference = CameraLifter().to(args.device)
    reference.load_state_dict(weights)
    group = _groups(args.manifest)
    development = _observations(group, args.manifest, args.paired)
    previous = _predict_dev(reference, development, args.device)
    baseline = _score(development, previous)
    clips, _ = _segments(group['train'])
    pool = ClockWindowPool(clips, reference.radius)
    floor = floor_pool(pool, reference.radius)
    args.output.mkdir(parents=True, exist_ok=False)
    print(json.dumps({'baseline': baseline, 'device': args.device, 'train_windows': len(pool.windows),
                      'low_support_windows': len(floor.windows)}), flush=True)
    history, best, rank = [], None, None
    for name, profile in PROFILES.items():
        torch.manual_seed(args.seed)
        rng = np.random.default_rng(args.seed)
        model = CameraLifter().to(args.device)
        model.load_state_dict(weights)
        optimizer = torch.optim.AdamW(model.parameters(), lr=profile['learning_rate'], foreach=False)
        schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=.00002)
        normalizers = [layer for layer in model.modules() if isinstance(layer, torch.nn.BatchNorm1d)]
        for step in range(1, args.steps + 1):
            model.train()
            for normalizer in normalizers:
                normalizer.eval()
            loss = train_batch(pool, floor, profile, rng, model, reference, args.device)
            if not torch.isfinite(loss).item():
                raise ValueError('nonfinite floor training loss')
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2, error_if_nonfinite=True)
            optimizer.step()
            schedule.step()
            if step not in (1, args.steps) and step % 75:
                continue
            tuned = _predict_dev(model, development, args.device)
            for blend_weight in (.35, .65, 1.):
                predictions = {key: [pose_blend(a, b, blend_weight)
                                     for a, b in zip(previous[key], arrays, strict=True)] for key, arrays in tuned.items()}
                scores = _score(development, predictions)
                gates = floor_gates(scores, baseline)
                order = validation_rank(scores, baseline, gates)
                row = {'profile': name, 'step': step, 'blend': blend_weight, 'loss': loss.item(),
                       'metrics': scores, 'gates': gates}
                history.append(row)
                print(json.dumps({'profile': name, 'step': step, 'blend': blend_weight,
                                  'floor': scores['S8-floor'], 'gates_passed': sum(gates.values())}), flush=True)
                if rank is not None and order >= rank:
                    continue
                output = args.output / f'{name}-{step:05}.pt'
                torch.save({key: value.cpu() for key, value in model.state_dict().items()}, output)
                rank = order
                best = dict(row, checkpoint=output.name, checkpoint_sha256=digest(output))
    selection = {
        'selected': best, 'history': history, 'baseline': baseline, 'parent_sha256': digest(parent_path),
        'manifest_sha256': manifest_sha, 'code_sha256': digest(__file__), 'step_us': STEP_US,
        'train_subjects': parent_selection['train_subjects'],
        'development_subjects': parent_selection['development_subjects'],
        'low_support_windows': len(floor.windows), 'all_training_windows': len(pool.windows),
        'device': args.device, 'steps_per_profile': args.steps, 'seed': args.seed,
        'rights': 'MPI-INF-3DHP non-commercial research only',
    }
    _write_json(args.output / 'selection.json', selection)
    print(json.dumps(best), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('manifest', 'paired', 'parent', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--steps', type=int, default=450)
    parser.add_argument('--seed', type=int, default=129)
    parser.add_argument('--device', choices=('cpu', 'mps'), default='cpu')
    parser.add_argument('--research-only', action='store_true', required=True)
    args = parser.parse_args()
    if not 1 <= args.steps <= 450 or args.device == 'mps' and not torch.backends.mps.is_available():
        parser.error('steps must be between 1 and 450 and the requested device must be available')
    experiment(args)


if __name__ == '__main__':
    main()
