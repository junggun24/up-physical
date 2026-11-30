"""Fuse metric pose hypotheses across time using pose-detector observations."""
from __future__ import annotations

import numpy as np
import torch
from torch import nn

from .multiview_lifter import FEATURE_COUNT, JOINT_COUNT
from .wall_clock_lifting import time_context_indices


class TemporalPoseFusion(nn.Module):
    """Learn independent XY and depth weights around the reference hypothesis."""

    def __init__(self, expert_count, width=72, residual_limit=0.0):
        super().__init__()
        if expert_count < 2 or not 0 <= residual_limit <= .25:
            raise ValueError('at least two experts and a bounded metric residual are required')
        self.expert_count = expert_count
        self.residual_limit = residual_limit
        self.radius = 5
        self.input = nn.Conv1d(expert_count * JOINT_COUNT * 3 + FEATURE_COUNT, width, 1)
        self.blocks = nn.ModuleList(
            nn.Sequential(nn.Conv1d(width, width, 3, dilation=dilation, padding=dilation),
                          nn.SiLU(), nn.Dropout(.08), nn.Conv1d(width, width, 1))
            for dilation in (1, 2, 2)
        )
        self.gates = nn.Conv1d(width, 2 * expert_count * JOINT_COUNT, 1)
        nn.init.zeros_(self.gates.weight)
        nn.init.zeros_(self.gates.bias)
        bias = torch.zeros(1, 1, 2, expert_count, 1)
        bias[..., 0, :] = 3.0
        self.register_buffer('anchor_bias', bias)
        self.residual = nn.Conv1d(width, JOINT_COUNT * 3, 1) if residual_limit else None
        if self.residual is not None:
            nn.init.zeros_(self.residual.weight)
            nn.init.zeros_(self.residual.bias)

    def forward(self, hypotheses, features):
        reference = hypotheses[:, :, 0]
        differences = hypotheses[:, :, 1:] - reference.unsqueeze(2)
        inputs = torch.cat((reference.flatten(2) * 2, differences.flatten(2) * 4, features), dim=-1)
        hidden = self.input(inputs.transpose(1, 2))
        for block in self.blocks:
            hidden = hidden + block(hidden)
        shape = (*features.shape[:2], 2, self.expert_count, JOINT_COUNT)
        logits = self.gates(hidden).transpose(1, 2).reshape(shape) + self.anchor_bias
        # Flatten the expert axis for backends that cannot softmax a five-dimensional tensor.
        expert_scores = logits.transpose(-1, -2).contiguous()
        probabilities = expert_scores.reshape(-1, self.expert_count).softmax(dim=-1)
        blend = probabilities.reshape_as(expert_scores).transpose(-1, -2)
        weight = torch.stack((blend[:, :, 0], blend[:, :, 0], blend[:, :, 1]), dim=-1)
        relative = reference + (differences * weight[:, :, 1:]).sum(dim=2)
        if self.residual is not None:
            shift = self.residual(hidden).transpose(1, 2).reshape_as(reference).tanh()
            relative = relative + self.residual_limit * shift
        centered = relative - relative[:, :, [1, 4]].mean(dim=2, keepdim=True)
        shoulder = centered[:, :, [11, 14]].mean(dim=2)
        output = centered.clone()
        output[:, :, 8] = shoulder
        output[:, :, 7] = shoulder * .5
        output[:, :, (0, 9, 10)] = 0
        return output


@torch.inference_mode()
def fuse_pose_track(model, hypotheses, features, times_us, state, *, device='cpu', step_us=40_000):
    """Return one pose per observed frame, using clock windows within each track."""
    state = np.asarray(state)
    hypotheses = np.asarray(hypotheses, dtype=np.float32)
    features = np.asarray(features, dtype=np.float32)
    observed = np.flatnonzero(state > 0)
    if (hypotheses.shape != (len(state), model.expert_count, JOINT_COUNT, 3)
            or features.shape != (len(state), FEATURE_COUNT)
            or not np.isfinite(hypotheses[observed]).all() or not np.isfinite(features[observed]).all()):
        raise ValueError('aligned finite pose hypotheses and detector observations are required')
    indices = time_context_indices(times_us, state, model.radius, step_us)
    points = np.full((len(state), JOINT_COUNT, 3), np.nan, dtype=np.float32)
    model.eval()
    for start in range(0, len(observed), 128):
        frames = observed[start:start + 128]
        windows = indices[frames]
        landmark_window = features[windows].copy()
        landmark_window[..., -1] = np.log(step_us / 40_000)
        values = model(torch.from_numpy(hypotheses[windows]).to(device),
                       torch.from_numpy(landmark_window).to(device))
        points[frames] = values[:, model.radius].cpu().numpy()
    return points
