"""Small randomly initialized temporal model; no pretrained weights are loaded."""
from __future__ import annotations

import torch
from torch import nn


class _TemporalBlock(nn.Module):
    def __init__(self, channels: int, dilation: int):
        super().__init__()
        self.layers = nn.Sequential(
            nn.Conv1d(channels, channels, 3, padding=dilation, dilation=dilation),
            nn.ReLU(),
            nn.Conv1d(channels, channels, 3, padding=dilation, dilation=dilation),
        )
        self.activation = nn.ReLU()

    def forward(self, x):
        return self.activation(x + self.layers(x))


class TemporalPoseModel(nn.Module):
    """[batch,time,17,(xy,confidence,observed,delta_seconds)] -> meters.

    The model is noncausal: offline reconstruction uses context on both sides.
    Root subtraction fixes the unobservable global translation, not body scale.
    """
    def __init__(self, joints: int = 17, channels: int = 64, blocks: int = 3):
        super().__init__()
        if joints != 17 or not 8 <= channels <= 256 or not 1 <= blocks <= 5:
            raise ValueError("expected 17 joints, channels 8..256, blocks 1..5")
        self.joints = joints
        self.config = {"joints": joints, "channels": channels, "blocks": blocks}
        self.input = nn.Conv1d(joints * 5, channels, 1)
        self.temporal = nn.Sequential(*[_TemporalBlock(channels, 2**i) for i in range(blocks)])
        self.output = nn.Conv1d(channels, joints * 3, 1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        if x.ndim != 4 or x.shape[2:] != (self.joints, 5):
            raise ValueError("input must have shape [batch,time,17,5]")
        b, t, _, _ = x.shape
        features = x.reshape(b, t, self.joints * 5).transpose(1, 2)
        positions = self.output(self.temporal(torch.relu(self.input(features))))
        positions = positions.transpose(1, 2).reshape(b, t, self.joints, 3)
        return positions - positions[:, :, :1]
