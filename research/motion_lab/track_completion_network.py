"""Temporal residual model for measured poses and short joint or person gaps."""
from __future__ import annotations

import numpy as np
import torch
from torch import nn

from .pose_residual_replay import PARENTS
from .track_completion import interpolate_bracketed


class TrackRefiner(nn.Module):
    def __init__(self, width=96):
        super().__init__()
        self.project = nn.Conv1d(17*11+2, width, 1)
        self.context = nn.ModuleList(
            nn.Sequential(
                nn.Conv1d(width,width,3,padding=spacing,dilation=spacing),
                nn.GroupNorm(8,width),
                nn.GELU(),
                nn.Conv1d(width,width,1),
            )
            for spacing in (1,2,4,2)
        )
        self.output=nn.Conv1d(width,17*3,1)
        nn.init.zeros_(self.output.weight)
        nn.init.zeros_(self.output.bias)

    def forward(self, cues):
        state=self.project(cues.transpose(1,2))
        for block in self.context:
            state=state+block(state)
        raw=self.output(state).transpose(1,2).reshape(len(state),state.shape[-1],17,3)
        return .28*torch.tanh(raw)


def inputs(pose, alternate, confidence, observed, times):
    """Encode coordinates, the alternative pose, support and elapsed wall-clock time."""
    coarse=interpolate_bracketed(pose,np.isfinite(pose).all((1,2)),times)
    recovered=np.isfinite(coarse).all((1,2))
    point=np.nan_to_num(coarse,nan=0.)
    alternative=np.where(np.isfinite(alternate),alternate,coarse)
    shift=np.clip(np.nan_to_num(alternative-coarse),-.35,.35)
    limbs=point-point[:,PARENTS]
    features=np.concatenate((point,shift,limbs,confidence[...,None],
                             np.broadcast_to(observed[:,None,None],(*pose.shape[:2],1))),axis=-1)
    elapsed=np.r_[33_333,np.diff(times)] / 33_333
    clocks=np.c_[np.clip(elapsed,.1,5.),recovered]
    return np.c_[features.reshape(len(pose),-1),clocks].astype(np.float32), point.astype(np.float32),recovered


def dropout_track(pose, alternate, quality, observed, rng):
    """Apply short occlusions to actual input trajectories for supervised replay."""
    modified=pose.copy()
    rival=alternate.copy()
    trust=quality.copy()
    seen=observed.copy()
    if len(modified)<7:
        return modified,rival,trust,seen
    start=int(rng.integers(2,len(pose)-3))
    size=int(rng.integers(1,4))
    end=min(len(pose)-1,start+size)
    if rng.random()<.55:
        modified[start:end]=np.nan
        rival[start:end]=np.nan
        trust[start:end]=0.
        seen[start:end]=False
    start=int(rng.integers(1,len(pose)-2))
    end=min(len(pose),start+int(rng.integers(2,8)))
    joints=rng.choice(np.array([2,3,5,6,12,13,15,16]),size=int(rng.integers(1,5)),replace=False)
    rows=np.arange(start,end)
    trust[np.ix_(rows,joints)]=0.
    # Extrapolate the limb from the last visible parent offset during synthetic occlusion.
    relative=modified[start-1,joints]-modified[start-1,PARENTS[joints]]
    relative=np.nan_to_num(relative)
    recover=modified[np.ix_(rows,PARENTS[joints])] + relative[None]
    both=np.isfinite(modified[np.ix_(rows,joints)])
    modified[np.ix_(rows,joints)]=np.where(both,recover,modified[np.ix_(rows,joints)])
    rival[np.ix_(rows,joints)]=np.nan
    return modified,rival,trust,seen
