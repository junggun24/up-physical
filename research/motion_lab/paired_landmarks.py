"""Keep the two arm identities consistent through short RGB occlusions."""
from __future__ import annotations

import numpy as np


ARMS = np.array([5,6,7,8,9,10])
TORSO = np.array([5,6,11,12])
PERMUTATIONS = np.array([
    [0,1,2,3,4,5],
    [0,1,3,2,4,5],
    [0,1,2,3,5,4],
    [0,1,3,2,5,4],
])


def _arm_geometry(points):
    shoulders,elbows,wrists = points[..., :2, :],points[..., 2:4, :],points[..., 4:6, :]
    upper=np.linalg.norm(shoulders[...,:2]-elbows[...,:2],axis=-1)
    lower=np.linalg.norm(elbows[...,:2]-wrists[...,:2],axis=-1)
    upper_support=(shoulders[...,2]>=.30)&(elbows[...,2]>=.30)
    lower_support=(elbows[...,2]>=.30)&(wrists[...,2]>=.30)
    out=np.where(upper_support,np.maximum(0.,upper-1.02)**2,0.).sum(-1)
    out+=np.where(lower_support,np.maximum(0.,lower-.92)**2,0.).sum(-1)
    return out


def align_arm_sides(points, alternative, times, editable=None):
    """Decode elbow and wrist side assignments jointly over each observed video segment."""
    p=np.asarray(points,dtype=float)
    centers=p[:,TORSO,:2].mean(1)
    shoulder=p[:,[5,6],:2].mean(1)
    hip=p[:,[11,12],:2].mean(1)
    scope=np.maximum(16.,np.linalg.norm(shoulder-hip,axis=-1))
    ray=p[:,ARMS].copy()
    ray[...,:2]=(ray[...,:2]-centers[:,None])/scope[:,None,None]
    arms=ray[:,PERMUTATIONS]
    q=arms[...,2]
    good=(p[:,TORSO,2]>=.38).sum(1)>=3
    complete=q>=.32
    eligible=np.ones((len(p),4),bool)
    eligible[:,[1,3]]&=complete[:,0,2:4].all(1)[:,None]
    eligible[:,[2,3]]&=complete[:,0,4:6].all(1)[:,None]
    # Moving a well-observed pair needs affirmative geometry or track evidence.
    unary=_arm_geometry(arms)*.52+np.array([0.,.037,.037,.065])[None]
    if len(alternative):
        reference=np.asarray(alternative,dtype=float)[:,:,ARMS].copy()
        reference[...,:2]=(reference[...,:2]-centers[None,:,None,:])/scope[None,:,None,None]
        other_torso=np.asarray(alternative)[:,:,TORSO]
        consistent=((other_torso[...,2]>=.38).sum(-1)>=3)&(
            np.linalg.norm(other_torso[...,:2].mean(2)-centers[None],axis=-1)<=.35*scope[None])
        use=(reference[:,:,None,:,2]>=.45)&complete[None]&consistent[:,:,None,None]
        distance=np.linalg.norm(reference[:,:,None,:,:2]-arms[None,...,:2],axis=-1)
        weighted=np.where(use,np.minimum(distance**2,.70),0.).sum((0,3))
        unary+=.18*weighted/np.maximum(use.sum((0,3)),1)
    unary=np.where(eligible,unary,np.inf)
    ids=np.flatnonzero(good)
    estimated=np.zeros(len(p),dtype=int)
    delta=np.diff(times)
    pace=np.median(delta[delta>0]) if (delta>0).any() else 1.
    boundary=(np.diff(ids)!=1)|(np.diff(times[ids])>1.65*pace)
    for segment in np.split(ids,np.flatnonzero(boundary)+1):
        if len(segment)<2:
            continue
        edges=np.zeros((len(segment),4),dtype=int)
        active=unary[segment[0]].copy()
        for step,(left,right) in enumerate(zip(segment[:-1],segment[1:],strict=True),1):
            displacement=arms[left,:,None,:,:2]-arms[right,None,:,:,:2]
            shared=complete[left,:,None,:]&complete[right,None,:,:]
            shared[...,:2]=False
            motion=np.where(shared,np.minimum(1.4,np.sum(displacement**2,axis=-1)),0.).sum(-1)
            speed=motion/np.maximum(shared.sum(-1),1)*min(2.,pace/max(times[right]-times[left],1))
            alternatives=active[:,None]+1.50*speed
            edges[step]=alternatives.argmin(0)
            active=unary[right]+alternatives.min(0)
        estimated[segment[-1]]=active.argmin()
        for k in range(len(segment)-1,0,-1):
            estimated[segment[k-1]]=edges[k,estimated[segment[k]]]
    if editable is not None:
        estimated=np.where(np.asarray(editable,dtype=bool),estimated,0)
    corrected=p.copy()
    corrected[:,ARMS]=p[:,ARMS][np.arange(len(p))[:,None],PERMUTATIONS[estimated]]
    return corrected,estimated
