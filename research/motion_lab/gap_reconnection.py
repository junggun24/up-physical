"""Match short-gap person observations using bidirectional RGB landmark motion."""
from __future__ import annotations

import cv2
import numpy as np


def flow_points(gray_sequence, observation):
    """Track visible anchor points and reject forward/backward drift at each step."""
    xy = np.asarray(observation[:,:2],dtype=np.float32)[:,None].copy()
    observed = np.isfinite(xy).all((1,2)) & (observation[:,2]>.45)
    xy[~observed] = 0.
    for start,end in zip(gray_sequence[:-1],gray_sequence[1:],strict=True):
        options = dict(winSize=(25,25),maxLevel=3)
        moved,valid,_ = cv2.calcOpticalFlowPyrLK(start,end,xy,None,**options)
        if moved is None:
            observed[:] = False
            break
        returned,back,_ = cv2.calcOpticalFlowPyrLK(end,start,moved,None,**options)
        if returned is None:
            observed[:] = False
            break
        quality = np.linalg.norm(returned-xy,axis=(1,2))
        observed &= valid[:,0].astype(bool) & back[:,0].astype(bool) & (quality<2.5)
        observed &= np.isfinite(moved).all((1,2))
        xy = np.where(np.isfinite(moved),moved,xy)
    return xy[:,0],observed


def _torso_scale(joints):
    return np.linalg.norm(joints[[5,6],:2].mean(0)-joints[[11,12],:2].mean(0))


def endpoint_cost(start,end,tracked,visible):
    """Return a normalized median motion error conditional on landmark support."""
    usable = visible & (end[:,2]>.35)
    support = int(usable.sum())
    if support < 4:
        return np.inf,support
    scale = max(20.,_torso_scale(start),_torso_scale(end))
    error = np.linalg.norm(tracked[usable]-end[usable,:2],axis=-1)
    return float(np.median(error)/scale),support


def is_unique(cost,competitors,limit,margin):
    """Require evidence for a visual match and separation from other people."""
    return cost<=limit and min(competitors,default=np.inf)-cost>=margin
