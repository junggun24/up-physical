"""Train depth and PCK candidates while guarding motion on seen development cohorts."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import time

import numpy as np
import torch
from torch.nn import functional as F

from .general_lifter_finetune import _load_test_specs, mirror_samples, movement_loss
from .lifter_motion_review import _comparison, _filtered
from .mpi_inf_3dhp import digest
from .mpi_lifter_experiment import WindowPool, _groups, _locked, _metrics, _predict, _segments, _write_json
from .multiview_lifter import CameraLifter


_FILTER = ('gaussian', 3)
_PROFILES = {
    'depth': dict(depth=1.10, pck=.09, velocity=3.2, initial='previous', multiview_every=0),
    'threshold': dict(depth=.55, pck=.18, velocity=3.5, initial='previous', multiview_every=0),
    'multiview': dict(depth=1.05, pck=.13, velocity=3.2, initial='original', multiview_every=7),
}


def localization_loss(prediction, target, valid, depth_weight, pck_weight):
    """Use camera-Z error and a differentiable 150 mm hit rate."""
    delta = torch.where(valid[..., None], prediction - target, 0)
    depth = F.smooth_l1_loss(delta[..., 2], torch.zeros_like(delta[..., 2]), beta=.045, reduction='none')
    distance = torch.linalg.vector_norm(delta, dim=-1)
    missed = ((distance - .150) / .027).sigmoid()
    return ((depth_weight * depth + pck_weight * missed) * valid).sum() / valid.sum().clamp_min(1)


def quality_gates(current, original, previous):
    return {
        'depth': current['depth'] < original['depth'],
        'pck': current['pck'] > original['pck'],
        'position': current['position'] <= 1.01 * previous['position'],
        'speed': current['speed'] <= 1.005 * previous['speed'],
        'floor_position': current['floor_position'] <= 1.005 * previous['floor_position'],
        'floor_speed': current['floor_speed'] <= 1.01 * previous['floor_speed'],
    }


def _floor_specs(groups, manifest, paired):
    metadata = json.loads(manifest.read_text())['supplemental_evaluation_source']
    freeze = json.loads(_locked(metadata['path'], metadata['sha256']).read_text())
    registry = json.loads((paired / 'supplemental-floor' / 'materialization-registry.json').read_text())
    source = registry['source']
    if (registry['supplemental_source_sha256'] != metadata['sha256']
            or [source['frame_start'], source['frame_stop']] != [freeze['frame_start'], freeze['frame_stop']]):
        raise ValueError('floor sequence does not match the frozen source')
    matched = [r for r in groups['test'] if all(r[k] == source[k] for k in
               ('subject_id', 'capture_id', 'source_video_sha256', 'fps'))]
    if not matched or any(r['frame_start'] < source['frame_stop'] and source['frame_start'] < r['frame_stop']
                          for r in matched):
        raise ValueError('floor sequence must be separate from the main clips')
    cache = registry['caches']['new']
    return [dict(matched[0], **source, tracking_manifest_path=cache['path'], tracking_manifest_sha256=cache['sha256'])]


def _observations(groups, manifest, paired):
    return {
        'S7': _segments(groups['validation'])[0],
        'S8': _segments(_load_test_specs(groups['test'], paired))[0],
        'S8-floor': _segments(_floor_specs(groups, manifest, paired))[0],
    }


def _score(samples, predictions):
    rows = {}
    for dataset, clips in samples.items():
        pose = predictions[dataset]
        filtered = _filtered(clips, pose, *_FILTER)
        values = _comparison(clips, filtered, filtered)['old']
        raw = _metrics(pose, pose, clips)
        rows[dataset] = dict(position=values['common_mpjpe_mm'], speed=values['common_velocity_error_m_per_s'],
                             pck=values['all_pck150'], depth=raw['candidate_common_depth_mae_mm'],
                             frames=raw['candidate_valid_frame_count'])
    return rows


def _development_values(scores):
    floor = scores['S8-floor']
    return dict(scores['S8'], floor_position=floor['position'], floor_speed=floor['speed'])


def _rank(scores, before, last):
    current, original, previous = map(_development_values, (scores, before, last))
    gates = quality_gates(current, original, previous)
    # Keep regression checks on both participants independent of the final test.
    gates['S7'] = (scores['S7']['pck'] >= before['S7']['pck'] - .005
                   and scores['S7']['depth'] <= before['S7']['depth'] * 1.01)
    loss = np.mean([current['depth'] / original['depth'], original['pck'] / max(.01,current['pck']),
                    current['speed'] / previous['speed'], current['floor_position'] / previous['floor_position'],
                    current['floor_speed'] / previous['floor_speed']])
    return gates, float(loss)


def experiment(args):
    torch.set_num_threads(2)
    groups = _groups(args.manifest)
    manifest_sha = digest(args.manifest)
    original = json.loads((args.baseline / 'selection.json').read_text())
    older = json.loads((args.previous / 'selection.json').read_text())
    initial = older['selected']
    if (original['manifest_sha256'] != manifest_sha or older['manifest_sha256'] != manifest_sha
            or older['baseline_sha256'] != original['checkpoint_sha256']):
        raise ValueError('checkpoint history or dataset manifest differs')
    paths = {
        'original': _locked(args.baseline / original['checkpoint'], original['checkpoint_sha256']),
        'previous': _locked(args.previous / initial['checkpoint'], initial['checkpoint_sha256']),
    }
    states = {k: torch.load(v, map_location='cpu', weights_only=True) for k,v in paths.items()}
    development = _observations(groups, args.manifest, args.paired)
    model = CameraLifter()
    reference = {}
    for name, state in states.items():
        model.load_state_dict(state)
        reference[name] = _score(development, {k:_predict(model,v,'cpu') for k,v in development.items()})
    detected, annotated = _segments(groups['train'], all_views=True)
    real = WindowPool(detected, model.radius)
    multi = WindowPool(annotated, model.radius)
    args.output.mkdir(parents=True, exist_ok=False)
    print(json.dumps({'device':args.device,'development_reference':reference,
                      'video_windows':len(real.windows),'multiview_windows':len(multi.windows)}), flush=True)
    best, rank = None, None
    history = []
    started = time.monotonic()
    for name, config in _PROFILES.items():
        rng = np.random.default_rng(args.seed)
        torch.manual_seed(args.seed)
        model.load_state_dict(states[config['initial']])
        model.to(args.device)
        optimizer = torch.optim.AdamW(model.parameters(), lr=args.learning_rate, foreach=False)
        schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, args.steps, eta_min=.175 * args.learning_rate)
        fixed_norms = [layer for layer in model.modules() if isinstance(layer, torch.nn.BatchNorm1d)]
        for step in range(1,args.steps+1):
            model.train()
            if args.freeze_normalization:
                for layer in fixed_norms:
                    layer.eval()
            n = config['multiview_every']
            use_multiview = bool(n and step % n == 0)
            x,y,mask=(multi if use_multiview else real).sample(rng,48,corrupt=use_multiview)
            flipped=rng.random(len(x))<.5
            x[flipped], y[flipped], mask[flipped]=mirror_samples(x[flipped],y[flipped],mask[flipped])
            x,y,mask=(torch.from_numpy(a).to(args.device) for a in (x,y,mask))
            mid=slice(model.radius-2,model.radius+3)
            predicted=model(x)[:,mid]
            loss=movement_loss(predicted,y[:,mid],mask[:,mid],x[:,mid,-1].exp(),config['velocity'])
            loss=loss+localization_loss(predicted,y[:,mid],mask[:,mid],config['depth'],config['pck'])
            if not np.isfinite(loss.item()):
                raise ValueError('nonfinite precision training loss')
            optimizer.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(),2,error_if_nonfinite=True)
            optimizer.step()
            schedule.step()
            if step not in (1,args.steps) and step%100:
                continue
            scores=_score(development,{k:_predict(model,v,args.device) for k,v in development.items()})
            gates,score=_rank(scores,reference['original'],reference['previous'])
            row=dict(profile=name,step=step,loss=float(loss.item()),gates=gates,score=score,development=scores,
                     elapsed_s=time.monotonic()-started)
            history.append(row)
            print(json.dumps(row),flush=True)
            priority=(-sum(gates.values()),score)
            checkpoint=args.output/f'{name}-{step:05}.pt'
            improved = rank is None or priority < rank
            if improved or args.save_checkpoints:
                torch.save({k:v.cpu() for k,v in model.state_dict().items()},checkpoint)
            if improved:
                best=dict(row,checkpoint=checkpoint.name,checkpoint_sha256=digest(checkpoint))
                rank=priority
    selection=dict(selected=best,all_gates_pass=all(best['gates'].values()),history=history,profiles=_PROFILES,
                   manifest_sha256=manifest_sha,code_sha256=digest(__file__),device=args.device,seed=args.seed,
                   baseline_sha256=digest(paths['original']),previous_sha256=digest(paths['previous']),
                   reference=reference,train_subjects=sorted({s['subject_id'] for s in groups['train']}),
                   development_subjects=['S7','S8'],rights='MPI-INF-3DHP non-commercial research only',
                   freeze_normalization=args.freeze_normalization,learning_rate=args.learning_rate)
    _write_json(args.output/'selection.json',selection)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ('manifest','baseline','previous','paired','output'):
        parser.add_argument('--'+name,type=Path,required=True)
    parser.add_argument('--steps',type=int,default=600)
    parser.add_argument('--seed',type=int,default=39)
    parser.add_argument('--learning-rate',type=float,default=.00020)
    parser.add_argument('--freeze-normalization',action='store_true')
    parser.add_argument('--save-checkpoints',action='store_true')
    parser.add_argument('--device',choices=('cpu','mps'),default='cpu')
    parser.add_argument('--research-only',action='store_true',required=True)
    args=parser.parse_args()
    if not 1<=args.steps<=5000:
        parser.error('--steps is outside 1..5000')
    if not np.isfinite(args.learning_rate) or not 0 < args.learning_rate <= .01:
        parser.error('--learning-rate is outside (0, 0.01]')
    if args.device=='mps' and not torch.backends.mps.is_available():
        parser.error('MPS is unavailable')
    experiment(args)


if __name__=='__main__':
    main()
