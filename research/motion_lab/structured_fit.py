"""Fit a fixed rig TO KNOWN 3D labels: representation/gradient diagnostic only.

There is no RGB input, learned video predictor, camera fitting or held-out test.
Root trajectory AND one fixed body shape are obtained from the provided labels.
Rotations are optimized separately per frame; twist remains unidentifiable.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import tempfile
import time

import numpy as np
import torch

from .data import AXES, JOINT_NAMES, load_sequence
from .runtime import select_device, synchronize
from .skeleton_v2 import CANONICAL_SKELETON
from .structured_body import PARENTS, RIG_SCHEMA, default_offsets, forward_kinematics, identity_6d

CORE_JOINTS = (1, 2, 3, 4, 5, 6, 7, 8, 11, 12, 13, 14, 15, 16)


def publish_json(value, path):
    """Atomic, complete publication with no replacement of an earlier run."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    raw = (json.dumps(value, allow_nan=False, indent=2) + '\n').encode()
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as handle:
            temporary = Path(handle.name)
            handle.write(raw); handle.flush(); os.fsync(handle.fileno())
        os.link(temporary, path)
    finally:
        if temporary is not None: temporary.unlink(missing_ok=True)


def offsets_from_known_labels(points, mask):
    """Use per-edge median lengths once per clip; never per-frame lengths.

    Neck/head have no valid equivalent labels in v2 and retain illustrative
    authored lengths. Their positions are excluded from fitting and metrics.
    """
    offsets = default_offsets().numpy()
    for j, parent in enumerate(PARENTS[1:], 1):
        if j in (9, 10): continue
        valid = mask[:, j] & mask[:, parent]
        if not valid.any(): raise ValueError(f'no valid known length for joint {j}')
        length = np.median(np.linalg.norm(points[valid, j] - points[valid, parent], axis=-1))
        if not np.isfinite(length) or length <= 1e-6: raise ValueError('known bone length is degenerate')
        offsets[j] *= float(length / np.linalg.norm(offsets[j]))
    return offsets


def fit_positions(points, mask, offsets, *, device='cpu', steps=400, max_seconds=45):
    points = np.asarray(points)
    mask = np.asarray(mask)
    if (points.ndim != 3 or points.shape[1:] != (17, 3) or not len(points)
            or len(points) > 1000 or points.dtype.kind not in 'fiu' or not np.isfinite(points).all()
            or mask.shape != points.shape[:-1] or mask.dtype != np.bool_ or not mask[:, 0].all()
            or not mask[:, CORE_JOINTS].any()):
        raise ValueError('expected 1..1000 finite 3D frames, boolean mask and known roots/core labels')
    if type(steps) is not int or not 1 <= steps <= 10000 or not math.isfinite(max_seconds) or not 0 < max_seconds <= 300:
        raise ValueError('steps 1..10000 and finite max_seconds in (0,300] required')
    selected = select_device(device)
    target = torch.as_tensor(points, dtype=torch.float32, device=selected)
    roots = target[:, 0].clone()
    body = torch.as_tensor(offsets, dtype=torch.float32, device=selected)
    rotations = torch.nn.Parameter(identity_6d((len(points), 17), device=selected))
    valid = torch.as_tensor(mask[:, CORE_JOINTS], device=selected)
    optimizer = torch.optim.Adam([rotations], lr=.035)

    def decode_error():
        decoded = forward_kinematics(rotations, roots, body)
        difference = decoded[:, CORE_JOINTS] - target[:, CORE_JOINTS]
        selected_difference = difference[valid]
        return decoded, selected_difference.square().mean(), selected_difference.norm(dim=-1).mean()

    synchronize(selected); started = time.perf_counter()
    with torch.no_grad(): _, _, initial = decode_error(); initial = initial.item()
    completed = 0
    for _ in range(steps):
        if time.perf_counter() - started >= max_seconds: break
        optimizer.zero_grad()
        _, loss, _ = decode_error()
        loss.backward()
        if rotations.grad is None or not torch.isfinite(rotations.grad).all().item():
            raise RuntimeError('fitting gradient is missing/nonfinite')
        optimizer.step(); completed += 1
    with torch.no_grad():
        decoded, _, final = decode_error()
        lengths = torch.stack([(decoded[:, j] - decoded[:, p]).norm(dim=-1)
                               for j, p in enumerate(PARENTS[1:], 1)], dim=-1)
        length_error = (lengths - body[1:].norm(dim=-1)).abs().max().item()
        output = decoded.cpu().numpy()
        fitted_rotations = rotations.detach().cpu().numpy()
    synchronize(selected)
    report = {
        'experiment_kind': 'known_3d_representation_fit_not_video_inference',
        'rig_schema': RIG_SCHEMA, 'input_kind': 'known_3d_joint_positions',
        'selected_device': str(selected), 'tensor_device': str(rotations.device),
        'frames': len(points), 'requested_steps': steps, 'completed_steps': completed,
        'status': 'completed' if completed == steps else 'time_limit',
        'elapsed_seconds': time.perf_counter() - started,
        'initial_fitting_mpjpe_m': initial, 'final_fitting_mpjpe_m': final.item(),
        'metric_joint_indices': list(CORE_JOINTS),
        'max_bone_length_error_m': length_error,
        'root_translation_source': 'copied_from_known_3d_labels_not_predicted',
        'body_lengths_source': 'fixed_input_offsets_not_inferred_from_rgb',
        'real_video_3d_accuracy': 'unverified', 'held_out_evaluation': False,
        'limitations': [
            'Per-frame optimization against the same 3D targets; not a trained motion predictor.',
            'Twist is not identifiable from joint positions alone; no anatomical joint limits.',
            'No RGB encoder, contact/ground solver, metric camera inference or skin mesh.',
            'New rotation-chain spine is not the canonical-v2 midpoint spine.',
            'Neck/head are unsupervised display proxies with illustrative authored lengths.',
        ],
    }
    return {'report': report, 'joints_3d': output.tolist(), 'local_rotations_6d': fitted_rotations.tolist(),
            'root_translation': roots.cpu().tolist(), 'fixed_offsets_m': body.cpu().tolist()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sequence', required=True)
    parser.add_argument('--output', required=True, help='new result JSON; existing files are rejected')
    parser.add_argument('--device', choices=('cpu', 'mps', 'cuda', 'auto'), default='cpu')
    parser.add_argument('--steps', type=int, default=400)
    parser.add_argument('--max-seconds', type=float, default=45)
    parser.add_argument('--max-frames', type=int, default=90)
    args = parser.parse_args()
    if Path(args.output).exists(): raise FileExistsError(args.output)
    if not 1 <= args.max_frames <= 1000: raise ValueError('max-frames must be 1..1000')
    path = Path(args.sequence)
    sequence = load_sequence(path)
    if sequence.provenance.get('canonical_skeleton') != CANONICAL_SKELETON:
        raise ValueError('diagnostic adapter requires explicitly canonical-v2 labels')
    if sequence.provenance.get('source_type') == 'estimated':
        raise ValueError('estimated predictions are not known 3D ground truth')
    points = sequence.joints_3d[:args.max_frames]
    mask = sequence.valid_mask[:args.max_frames]
    offsets = offsets_from_known_labels(points, mask)
    result = fit_positions(points, mask, offsets, device=args.device, steps=args.steps, max_seconds=args.max_seconds)
    result.update({'schema_version': 'motion-lab-known-3d-rig-fit-v1',
                   'axes': AXES, 'units': 'meters', 'joint_names': list(JOINT_NAMES),
                   'source_id': sequence.source_id, 'subject_id': sequence.subject_id,
                   'timestamps_us': sequence.timestamps_us[:len(points)].tolist(),
                   'target_valid_mask': mask.tolist(), 'source_provenance': sequence.provenance})
    result['report'].update({'input_sha256': hashlib.sha256(path.read_bytes()).hexdigest(),
                            'input_path': str(path),
                            'body_lengths_source': 'per_edge_median_of_this_known_3d_clip_fixed_for_all_frames',
                            'code_sha256': {p.name: hashlib.sha256(p.read_bytes()).hexdigest()
                                            for p in (Path(__file__), Path(__file__).with_name('structured_body.py'))}})
    publish_json(result, args.output)
    print(json.dumps(result['report'], allow_nan=False, indent=2))


if __name__ == '__main__': main()
