"""Learn observation-dependent planar and depth corrections for each joint."""

from __future__ import annotations

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from .floor_depth_consensus import low_support_weight
from .floor_recovery_finetune import low_support_pose
from .multiview_lifter import JOINT_COUNT

EXPERT_COUNT = 5
FEATURE_COUNT = 28
SUPPORT_FEATURE = 21


def joint_attributes(clip, experts):
    reference = experts[..., 0, :]
    xy_confidence = clip.features[:, :51].reshape(-1, JOINT_COUNT, 3)
    velocity = np.zeros_like(reference)
    dt = np.diff(clip.times) * 1e-6
    maximum_gap = 1.5 * np.median(dt) if len(dt) else 0
    linked = (clip.states[1:] == 1) & (clip.states[:-1] > 0) & (dt <= maximum_gap)
    velocity[1:] = np.where(linked[:, None, None],
                            np.diff(reference, axis=0) / dt[:, None, None], 0)
    torso = reference[:, 8]
    ankle_y = reference[:, [3, 6], 1].min(axis=1)
    support = low_support_weight(clip, reference)
    globals_ = np.column_stack((
        support, torso[:, 1] / np.maximum(.01, np.linalg.norm(torso, axis=-1)),
        ankle_y, (xy_confidence[..., 2] > 0).mean(axis=1), clip.features[:, 53],
        xy_confidence[:, 8, 1], xy_confidence[:, [3, 6], 1].min(axis=1),
    ))
    alternatives = (experts[..., 1:, :] - reference[..., None, :]).reshape(len(reference), JOINT_COUNT, -1)
    raw = np.concatenate((reference, alternatives * 3., xy_confidence, velocity.clip(-3, 3) / 3.,
                          np.broadcast_to(globals_[:, None], (len(reference), JOINT_COUNT, 7))), axis=-1)
    return np.nan_to_num(raw, nan=0.).astype(np.float32)


class JointPoseGate(nn.Module):
    def __init__(self, residual_limit=0.):
        super().__init__()
        self.residual_limit = residual_limit
        self.joints = nn.Embedding(JOINT_COUNT, 8)
        self.features = nn.Sequential(nn.Linear(FEATURE_COUNT + 8, 48), nn.SiLU(),
                                      nn.Linear(48, 32), nn.SiLU())
        self.gate = nn.Linear(32, 2 * EXPERT_COUNT)
        self.residual = nn.Linear(32, 3) if residual_limit else None
        nn.init.zeros_(self.gate.weight)
        with torch.no_grad():
            self.gate.bias.copy_(torch.tensor([2., 0., 0., 0., 0.] * 2))
        if self.residual is not None:
            nn.init.zeros_(self.residual.weight)
            nn.init.zeros_(self.residual.bias)

    def forward(self, attributes, experts, strength=1., support_mix=0.):
        embedding = self.joints.weight.expand(*attributes.shape[:-2], -1, -1)
        latent = self.features(torch.cat((attributes, embedding), dim=-1))
        weights = self.gate(latent).unflatten(-1, (2, EXPERT_COUNT)).softmax(dim=-1)
        coefficients = weights[..., [0, 0, 1], :].transpose(-1, -2)
        reference = experts[..., 0, :]
        shift = ((experts - reference.unsqueeze(-2)) * coefficients).sum(dim=-2)
        if self.residual is not None:
            shift = shift + self.residual(latent).tanh() * self.residual_limit
        # Independent joint corrections must preserve the pelvis-relative coordinate convention.
        shift = torch.cat((shift[..., :1, :] * 0., shift[..., 1:, :]), dim=-2)
        scope = (1. - support_mix) + support_mix * attributes[..., SUPPORT_FEATURE:SUPPORT_FEATURE + 1]
        return reference + strength * scope * shift, weights


@torch.inference_mode()
def apply_joint_gate(model, attributes, experts, strength=1., support_mix=0.):
    # Inference omits invalid tracked frames entirely while retaining their gaps in the output.
    model.eval()
    result = experts[..., 0, :].copy()
    rows = np.flatnonzero(np.isfinite(experts).all(axis=(1, 2, 3)))
    device = next(model.parameters()).device
    for subset in np.array_split(rows, max(1, (len(rows) + 255) // 256)):
        if len(subset):
            pose, _ = model(torch.as_tensor(attributes[subset], device=device),
                            torch.as_tensor(experts[subset], device=device), strength, support_mix)
            result[subset] = pose.cpu().numpy()
    return result


def gate_loss(prediction, label, reference, valid, times, importance):
    """Optimize a playback-space 150 mm objective alongside raw depth and native speed."""
    window = torch.arange(-3, 4, dtype=prediction.dtype, device=prediction.device)
    gaussian = (-.5 * (window / 1.8).square()).softmax(dim=0)
    playback = (prediction * gaussian[None, :, None, None]).sum(dim=1)
    t = label[:, 3]
    valid_center = valid[:, 3]
    low = importance[:, 3, None]
    weighted = valid_center * (1. + 2. * low)
    distances = torch.linalg.vector_norm(playback - t, dim=-1)
    threshold = (((distances - .15) / .028).sigmoid() * weighted).sum() / weighted.sum().clamp_min(1.)
    spatial = ((distances * weighted).sum() / weighted.sum().clamp_min(1.))
    z = F.smooth_l1_loss(prediction[..., 2], label[..., 2], beta=.055, reduction='none')
    weight = valid * (1. + importance[..., None])
    depth = (z * weight).sum() / weight.sum().clamp_min(1.)
    elapsed = torch.diff(times, dim=1).clamp_min(.010)
    pair = valid[:, 1:] & valid[:, :-1] & (torch.diff(times, dim=1) > 0)[..., None]
    velocity_error = torch.diff(prediction - label, dim=1) / elapsed[..., None, None]
    motion = F.smooth_l1_loss(velocity_error, torch.zeros_like(velocity_error), beta=.12, reduction='none').mean(-1)
    speed = (motion * pair).sum() / pair.sum().clamp_min(1.)
    keep = valid & ~importance[..., None]
    difference = F.smooth_l1_loss(prediction, reference, beta=.060, reduction='none').mean(-1)
    replay = (difference * keep).sum() / keep.sum().clamp_min(1.)
    return .22 * threshold + .56 * spatial + 1.55 * depth + .055 * speed + .90 * replay


class JointGateWindows:
    """Native-raster seven-frame windows in a single uninterrupted tracking run."""

    def __init__(self, records):
        features, experts, labels, valid, times, indices = [], [], [], [], [], []
        offset = 0
        for clip, candidates, attributes in records:
            ok = (clip.states > 0) & np.isfinite(candidates).all(axis=(1, 2, 3))
            dt = np.diff(clip.times)
            interrupted = ((clip.states[1:] != 1) | ~ok[1:] | ~ok[:-1]
                           | (dt > 1.5 * np.median(dt))) if len(dt) else np.zeros(0, dtype=bool)
            cuts = np.flatnonzero(np.r_[True, interrupted, True])
            centers = [np.arange(lo + 3, hi - 3) for lo, hi in zip(cuts[:-1], cuts[1:]) if hi-lo >= 7 and ok[lo]]
            if centers:
                indices.append(np.concatenate(centers) + offset)
            offset += len(ok)
            features.append(attributes)
            experts.append(np.nan_to_num(candidates, nan=0.))
            labels.append(clip.target)
            valid.append(clip.target_valid)
            times.append((clip.times - clip.times[0]).astype(np.float32) * 1e-6)
        self.features, self.experts, self.labels, self.valid, self.times = map(
            np.concatenate, (features, experts, labels, valid, times))
        self.indices = np.concatenate(indices) if indices else np.zeros(0, np.int64)
        self.low = low_support_pose(self.labels, self.valid)
        self.floor = self.indices[self.low[self.indices]]
        if not len(self.floor):
            raise ValueError('no labelled low-support training windows')

    def sample(self, rng, size, floor_fraction):
        count = round(size * floor_fraction)
        rows = np.r_[rng.choice(self.floor, count), rng.choice(self.indices, size - count)]
        windows = rows[:, None] + np.arange(-3, 4)
        return tuple(x[windows] for x in (self.features, self.experts, self.labels, self.valid, self.times, self.low))
