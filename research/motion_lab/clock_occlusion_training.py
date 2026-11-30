"""Train camera-space poses from wall-clock windows with sustained limb dropout."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import time

import numpy as np
import torch
from torch.nn import functional as F

from .general_lifter_finetune import mirror_samples, movement_loss
from .lifter_precision_finetune import _observations, _score, localization_loss
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import _groups, _locked, _segments, _write_json
from .multiview_lifter import CameraLifter
from .wall_clock_lifting import predict_with_time_context, time_context_indices


STEP_US = 40_000
CHAINS = np.array([[2, 3], [5, 6], [12, 13], [15, 16]])
PROFILES = {'detector': (0, .60), 'mixed': (7, .69)}


def apply_chain_occlusion(features, joint_speed, rng, rate):
    """Remove a moving limb for 2–6 clock steps without changing its 3D label."""
    values = features.copy()
    count, length, _ = values.shape
    joints = values[..., :51].reshape(count, length, 17, 3)
    removed = np.zeros(joints.shape[:-1], dtype=bool)
    for batch in np.flatnonzero(rng.random(count) < rate):
        weight = 1 + np.clip(joint_speed[batch, CHAINS].mean(axis=1), 0, 4)
        chain = CHAINS[rng.choice(len(CHAINS), p=weight / weight.sum())]
        span = rng.integers(2, min(length, 6) + 1)
        begin = int(np.clip(length // 2 - rng.integers(span), 0, length - span))
        removed[batch, begin:begin + span, chain] = True
    joints[removed] = 0
    # The input ray scale must reflect the remaining visible body, not the hidden extent.
    seen = joints[..., 2] > 0
    lower = np.where(seen[..., None], joints[..., :2], np.inf).min(axis=2)
    upper = np.where(seen[..., None], joints[..., :2], -np.inf).max(axis=2)
    extent = np.maximum(.20, (upper - lower).max(axis=-1))
    extent = np.where(seen.any(axis=2) & removed.any(axis=2), extent, 1)
    joints[..., :2] /= extent[..., None, None]
    values[..., 53] += np.log(extent)
    return values, removed


class ClockWindowPool:
    def __init__(self, segments, radius):
        features, targets, valid, times, windows, fast = [], [], [], [], [], []
        offset = 0
        for s in segments:
            usable = s.target_valid & (s.states > 0)[:, None]
            features.append(s.features)
            targets.append(s.target)
            valid.append(usable)
            times.append(s.times)
            ids = np.flatnonzero(usable.any(axis=1))
            starts = time_context_indices(s.times, s.states, radius, STEP_US)
            windows.append(starts[ids] + offset)
            elapsed = np.diff(s.times)[:, None] * 1e-6
            motion = np.linalg.norm(np.diff(s.target, axis=0), axis=-1) / elapsed
            linked = usable[1:] & usable[:-1] & (s.states[1:] == 1)[:, None]
            speed = np.where(linked, motion, 0).max(axis=1)
            fast.append(np.r_[speed, 0][ids] >= 1.)
            offset += len(s.times)
        self.features, self.targets, self.valid, self.times, self.windows = map(
            np.concatenate, (features, targets, valid, times, windows))
        self.fast = np.flatnonzero(np.concatenate(fast))
        if not len(self.windows):
            raise ValueError('clock window pool has no labelled observations')

    def sample(self, rng, batch, *, annotated=False):
        selected = rng.integers(len(self.windows), size=batch)
        if len(self.fast):
            selected[:batch // 3] = rng.choice(self.fast, size=batch // 3)
        rows = self.windows[selected]
        x, y, valid = self.features[rows], self.targets[rows], self.valid[rows]
        dt = np.diff(self.times[rows], axis=1).astype(np.float32) / STEP_US
        x[..., -1] = 0
        if annotated:
            joints = x[..., :51].reshape(batch, rows.shape[1], 17, 3)
            bias = rng.normal(0, .018, (batch, 1, 17, 2))
            joints[..., :2] = np.where(joints[..., 2:] > 0, joints[..., :2] + bias, 0)
            joints[..., 2] *= rng.uniform(.65, 1, (batch, 1, 17))
        return x, y, valid, dt


def weighted_motion_loss(prediction, target, valid, elapsed, occluded):
    """Add motion supervision over distinct observed source instants."""
    actual = elapsed.clamp_min(.2)
    timed = torch.cat((torch.ones_like(actual[:, :1]), actual), dim=1)
    position = movement_loss(prediction, target, valid, timed, 0.)
    precision = localization_loss(prediction, target, valid, .38, .10)
    target_delta = torch.diff(target, dim=1) / actual[..., None, None]
    predicted_delta = torch.diff(prediction, dim=1) / actual[..., None, None]
    active = (torch.linalg.vector_norm(target_delta, dim=-1) / .04).clamp(0, 2)
    usable = valid[:, 1:] & valid[:, :-1] & (elapsed > 0)[..., None]
    weight = usable * (1 + .38 * active + .38 * (occluded[:, 1:] | occluded[:, :-1]))
    error = F.smooth_l1_loss(predicted_delta, target_delta, beta=.025, reduction='none').mean(-1)
    velocity = (error * weight).sum() / weight.sum().clamp_min(1)
    masked = valid & occluded
    restore = F.smooth_l1_loss(prediction, target, beta=.06, reduction='none').mean(-1)
    restore = (restore * masked).sum() / masked.sum().clamp_min(1)
    return position + precision + 2.45 * velocity + .28 * restore


def _predict_dev(model, data, device):
    return {name: [predict_with_time_context(model, clip, STEP_US, device) for clip in clips]
            for name, clips in data.items()}


def _rank(metrics, prior):
    a, b = metrics['S8'], prior['S8']
    f, g = metrics['S8-floor'], prior['S8-floor']
    gates = dict(speed=a['speed'] < b['speed'], depth=a['depth'] < b['depth'], pck=a['pck'] > b['pck'],
                 floor=f['position'] < g['position'], s7_pck=metrics['S7']['pck'] >= prior['S7']['pck']-.01)
    score = float(np.mean([a['speed']/b['speed'], a['depth']/b['depth'], b['pck']/max(a['pck'],.01),
                           f['position']/g['position']]))
    return (-sum(gates.values()), score), gates


def experiment(args):
    torch.set_num_threads(2)
    group = _groups(args.manifest)
    meta = json.loads((args.previous / 'selection.json').read_text())
    if digest(args.manifest) != meta['manifest_sha256']:
        raise ValueError('parent and candidate must share the same subject split')
    selection = meta['selected']
    initial = _locked(args.previous / selection['checkpoint'], selection['checkpoint_sha256'])
    weights = torch.load(initial, map_location='cpu', weights_only=True)
    model = CameraLifter()
    model.load_state_dict(weights)
    dev = _observations(group, args.manifest, args.paired)
    baseline = _score(dev, _predict_dev(model, dev, 'cpu'))
    real, labelled = _segments(group['train'], all_views=True)
    pool = ClockWindowPool(real, model.radius)
    annotated = ClockWindowPool(labelled, model.radius)
    args.output.mkdir(parents=True, exist_ok=False)
    print(json.dumps({'device': args.device, 'baseline': baseline, 'training_windows':len(pool.windows),
                      'fast_windows':len(pool.fast)}), flush=True)
    rank, best, history = None, None, []
    begin = time.monotonic()
    for key, (interval, occlusion_rate) in PROFILES.items():
        rng = np.random.default_rng(args.seed)
        torch.manual_seed(args.seed)
        model.load_state_dict(weights)
        model.to(args.device)
        norm = [layer for layer in model.modules() if isinstance(layer, torch.nn.BatchNorm1d)]
        optimizer = torch.optim.AdamW(model.parameters(), lr=.00011, foreach=False)
        learning = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=.000025)
        for step in range(1, args.steps+1):
            model.train()
            for layer in norm:
                layer.eval()
            use_labels = bool(interval and step % interval == 0)
            x, target, valid, elapsed = (annotated if use_labels else pool).sample(rng, 48, annotated=use_labels)
            flip = rng.random(len(x)) < .5
            x[flip], target[flip], valid[flip] = mirror_samples(x[flip], target[flip], valid[flip])
            mid = model.radius
            speed = np.linalg.norm(target[:, mid+1]-target[:, mid-1], axis=-1)
            speed /= np.maximum(.04, elapsed[:, mid-1:mid+1].sum(1)[:,None] * .04)
            x, missing = apply_chain_occlusion(x, speed, rng, occlusion_rate)
            x, target, valid, elapsed, missing = (torch.from_numpy(a).to(args.device) for a in
                                                 (x, target, valid, elapsed, missing))
            central = slice(mid-2, mid+3)
            loss = weighted_motion_loss(model(x)[:, central], target[:, central], valid[:, central],
                                        elapsed[:, mid-2:mid+2], missing[:, central])
            if not np.isfinite(loss.item()):
                raise ValueError('training produced nonfinite loss')
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 2., error_if_nonfinite=True)
            optimizer.step()
            learning.step()
            if step not in (1,args.steps) and step%100:
                continue
            metrics = _score(dev, _predict_dev(model, dev, args.device))
            order, gates = _rank(metrics, baseline)
            row = dict(profile=key, step=step, loss=loss.item(), development=metrics, gates=gates,
                       score=order[1], elapsed_seconds=time.monotonic()-begin)
            history.append(row)
            print(json.dumps(row), flush=True)
            if rank is None or order < rank:
                checkpoint = args.output / f'{key}-{step:05}.pt'
                torch.save({k:v.cpu() for k,v in model.state_dict().items()}, checkpoint)
                best = dict(row, checkpoint=checkpoint.name, checkpoint_sha256=digest(checkpoint))
                rank = order
    _write_json(args.output/'selection.json', dict(selected=best, baseline=baseline, history=history,
                manifest_sha256=digest(args.manifest), prior_sha256=digest(initial), step_us=STEP_US,
                train_subjects=meta['train_subjects'], development_subjects=['S7','S8'],
                profile_steps=args.steps, device=args.device, seed=args.seed, code_sha256=digest(__file__),
                training_windows=len(pool.windows), fast_training_windows=len(pool.fast),
                rights='MPI-INF-3DHP non-commercial research only'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('manifest','previous','paired','output'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--steps', type=int, default=650)
    parser.add_argument('--seed', type=int, default=87)
    parser.add_argument('--device', choices=('cpu','mps'), default='cpu')
    parser.add_argument('--research-only', action='store_true', required=True)
    args = parser.parse_args()
    if not 1 <= args.steps <= 5000:
        parser.error('--steps is outside 1..5000')
    if args.device == 'mps' and not torch.backends.mps.is_available():
        parser.error('MPS unavailable')
    experiment(args)


if __name__=='__main__':
    main()
