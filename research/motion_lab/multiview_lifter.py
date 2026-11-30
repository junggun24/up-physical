"""Calibrated single-view temporal lifting from 2D joint observations."""
from __future__ import annotations

import numpy as np
import torch
from torch import nn

JOINT_COUNT = 17
FEATURE_COUNT = JOINT_COUNT * 3 + 4
SCORED_JOINTS = (1, 2, 3, 4, 5, 6, 7, 8, 11, 12, 13, 14, 15, 16)
PCK_RADIUS_M = 0.15


def uncrop_landmarks(xy, native_to_crop, crop_side):
    """Invert the tracker’s normalized pixel-center convention."""
    crop_px = (np.asarray(xy) + 1) * crop_side * 0.5 - 0.5
    inverse = np.linalg.inv(native_to_crop)
    return crop_px @ inverse[:, :2, :2].transpose(0, 2, 1) + inverse[:, None, :2, 2]


def camera_features(xy, confidence, intrinsics, timestamps_us):
    """Use normalized camera rays in the model's x-right/y-up convention."""
    xy = np.asarray(xy, dtype=np.float64)
    confidence = np.asarray(confidence, dtype=np.float64)
    times = np.asarray(timestamps_us, dtype=np.float64)
    k = np.asarray(intrinsics, dtype=np.float64)
    if (xy.shape != (len(times), JOINT_COUNT, 2) or confidence.shape != xy.shape[:-1]
            or times.ndim != 1 or not len(times) or not np.isfinite(times).all()
            or (np.diff(times) <= 0).any() or k.shape != (3, 3) or not np.isfinite(k).all()
            or not np.allclose(k[2], [0, 0, 1]) or min(k[0, 0], k[1, 1]) <= 0
            or not np.isfinite(confidence).all() or ((confidence < 0) | (confidence > 1)).any()):
        raise ValueError('aligned 17-joint 2D observations, confidence, camera and increasing clock required')
    mask = confidence > 0
    if not np.isfinite(xy[mask]).all():
        raise ValueError('observed landmarks must be finite')
    clean = np.where(mask[..., None], xy, 0)
    rays = (clean - k[:2, 2]) @ np.linalg.inv(k[:2, :2]).T * [1, -1]
    has_pose = mask.any(axis=1)
    low = np.where(mask[..., None], rays, np.inf).min(axis=1)
    high = np.where(mask[..., None], rays, -np.inf).max(axis=1)
    low[~has_pose] = high[~has_pose] = 0
    span = np.maximum((high - low).max(axis=1), 1e-3)
    center = np.where(mask[:, :1], rays[:, 0], (low + high) / 2)
    local = np.where(mask[..., None], (rays - center[:, None]) / span[:, None, None], 0)
    joints = np.concatenate((local, confidence[..., None]), axis=-1).reshape(len(times), -1)
    elapsed = np.diff(times, prepend=times[0] - 40_000)
    globals_ = np.column_stack((center, np.where(has_pose, np.log(span), 0),
                                np.log(np.clip(elapsed / 40_000, 0.25, 4))))
    return np.concatenate((joints, globals_), axis=1).astype(np.float32)


def context_indices(times, tracking_state, radius):
    """Replicate edges within a track, including after a hard reacquisition."""
    times = np.asarray(times, dtype=np.int64)
    state = np.asarray(tracking_state)
    if times.ndim != 1 or not len(times) or state.shape != times.shape or (np.diff(times) <= 0).any():
        raise ValueError('increasing clock and aligned tracking states required')
    observed = np.flatnonzero(state > 0)
    long_loss = observed[1:][np.diff(observed) > 4]
    boundary = np.zeros(len(times), dtype=bool)
    boundary[0] = True
    boundary[1:] = np.diff(times) > 2.5 * np.median(np.diff(times)) if len(times) > 1 else False
    boundary |= state == 2
    boundary[long_loss] = True
    boundary[observed[:-1][np.diff(observed) > 4] + 1] = True
    starts = np.flatnonzero(boundary)
    stops = np.r_[starts[1:], len(times)] - 1
    rows = np.arange(len(times))
    groups = np.searchsorted(starts, rows, side='right') - 1
    return np.clip(rows[:, None] + np.arange(-radius, radius + 1), starts[groups, None], stops[groups, None])


class CameraLifter(nn.Module):
    """Predict depth and lateral corrections around the observed image pose."""

    def __init__(self, width=96):
        super().__init__()
        self.radius = 7
        self.input = nn.Conv1d(FEATURE_COUNT, width, 1)
        self.blocks = nn.ModuleList(
            nn.Sequential(nn.Conv1d(width, width, 3, dilation=dilation, padding=dilation),
                          nn.BatchNorm1d(width), nn.SiLU(), nn.Conv1d(width, width, 1))
            for dilation in (1, 2, 4)
        )
        self.output = nn.Conv1d(width, JOINT_COUNT * 3, 1)
        nn.init.normal_(self.output.weight, std=0.001)
        nn.init.zeros_(self.output.bias)

    def forward(self, features):
        hidden = self.input(features.transpose(1, 2))
        for block in self.blocks:
            hidden = hidden + block(hidden)
        image_joints = features[..., :JOINT_COUNT * 3].unflatten(-1, (JOINT_COUNT, 3))
        lateral = image_joints[..., :2] * 1.2
        planar = torch.cat((lateral, torch.zeros_like(lateral[..., :1])), dim=-1)
        prediction = planar + self.output(hidden).transpose(1, 2).unflatten(-1, (JOINT_COUNT, 3))
        return prediction - prediction[..., :1, :]


def paired_metrics(candidate, baseline, reference, target_valid):
    """Paired errors use the same joints, and PCK charges missing output."""
    reference_mask = np.asarray(target_valid, dtype=bool)
    candidate_valid = np.isfinite(candidate).all(axis=-1) & reference_mask
    baseline_valid = np.isfinite(baseline).all(axis=-1) & reference_mask
    common = candidate_valid & baseline_valid
    candidate_error = np.linalg.norm(candidate - reference, axis=-1)
    baseline_error = np.linalg.norm(baseline - reference, axis=-1)
    report = {'reference_joint_count': int(reference_mask.sum()), 'common_joint_count': int(common.sum())}
    for name, points, valid, error in [('candidate', candidate, candidate_valid, candidate_error),
                                        ('baseline', baseline, baseline_valid, baseline_error)]:
        report.update({
            f'{name}_valid_frame_count': int(valid.any(axis=-1).sum()),
            f'{name}_common_mpjpe_mm': float(error[common].mean() * 1000) if common.any() else None,
            f'{name}_common_depth_mae_mm': float(np.abs(points[..., 2] - reference[..., 2])[common].mean() * 1000)
            if common.any() else None,
            f'{name}_all_pck150': float((valid & (error <= PCK_RADIUS_M)).sum() / reference_mask.sum())
            if reference_mask.any() else None,
        })
    return report
