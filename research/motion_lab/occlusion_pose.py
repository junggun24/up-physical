"""Correct observed screen coordinates without modifying relative depths."""
from __future__ import annotations

import numpy as np

from .single_phone_floor import clock_filtered_correction, pelvis_from_camera_rays

CORE = (1,4,11,14)
DIRECT = (2,3,5,6,11,12,13,14,15,16)


def refine_image_plane(pose, rays, confidence, times, gain, *, min_quality=.48,
                       max_offset=.24, smoothing=.45):
    """Reproject supported joints using a camera translation estimated from the torso."""
    q = np.asarray(confidence)
    available = np.isfinite(pose).all((1,2))
    torso = q[:,CORE]
    support = available & (np.sum(torso>=.50,axis=1)>=3)
    weights = np.where(q>=.72,.55+q*.04,0.)
    weights[np.sum(torso>=.5,axis=1)==4] = 0.
    weights[:,CORE] = np.where(torso>=.5,torso,0.)
    state = support.astype(np.int8)
    state[support & np.r_[False,~support[:-1]]] = 2
    pelvis = pelvis_from_camera_rays(pose,rays,weights,state)
    image = -(pose[...,2:]+pelvis[:,None,2:])*rays-pelvis[:,None,:2]
    delta = image-pose[...,:2]
    dist = np.linalg.norm(delta,axis=-1)
    cap = np.minimum(1.,max_offset/np.maximum(dist,1e-8))
    confidence_gain = np.clip((q-min_quality)/(.80-min_quality),0.,1.)
    supported = np.zeros(q.shape,bool)
    supported[:,DIRECT] = True
    supported &= (q>=min_quality) & support[:,None] & np.isfinite(delta).all(-1)
    candidate = pose.copy()
    candidate[...,:2] += np.where(supported[...,None],
                                 gain*(cap*confidence_gain)[...,None]*delta,0.)
    smooth = clock_filtered_correction(pose,candidate,np.asarray(times,np.int64),state)
    result = pose.copy()
    correction = candidate[...,:2] + smoothing*(smooth[...,:2]-candidate[...,:2])
    result[...,:2] = np.where(supported[...,None],correction,result[...,:2])
    shoulders = supported[:,11] | supported[:,14]
    result[shoulders,8,:2] = result[shoulders][:,[11,14],:2].mean(1)
    result[shoulders,7,:2] = result[shoulders,8,:2]*.5
    return result
