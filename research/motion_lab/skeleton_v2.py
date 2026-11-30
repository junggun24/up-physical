"""Versioned body landmarks shared by mocap targets and projected image inputs.

The 12 limb endpoints retain their explicit CMU fitted-joint interpretation.
Pelvis/thorax/spine are midpoint proxies, matching video.py's image definition.
CMU has no matching MediaPipe ear/nose landmark: neck/head are finite DISPLAY
proxies only, excluded from v2 supervision and accuracy metrics.
"""
from __future__ import annotations

import copy
import numpy as np

from .cmu import CMU_JOINTS
from .data import JOINT_NAMES, PoseSequence

CANONICAL_SKELETON = 'motion-lab-canonical-body-v2'
DIRECT_JOINTS = (1,2,3,4,5,6,11,12,13,14,15,16)
SUPERVISED_JOINTS = (0,1,2,3,4,5,6,7,8,11,12,13,14,15,16)
BODY_EDGES = ((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,7),(7,8),
              (8,11),(11,12),(12,13),(8,14),(14,15),(15,16))

DEFINITIONS = {
    'pelvis':'midpoint(right_hip,left_hip)',
    'thorax':'midpoint(left_shoulder,right_shoulder)',
    'spine':'midpoint(pelvis,thorax)',
    'neck':'display proxy: 0.75*thorax + 0.25*head',
    'head':'display proxy: midpoint(CMU upperneck endpoint,CMU head endpoint)',
    'limbs':{JOINT_NAMES[i]:CMU_JOINTS[i]+' FK endpoint' for i in DIRECT_JOINTS},
}


def canonicalize_sequence(sequence: PoseSequence) -> PoseSequence:
    """Convert the declared legacy CMU endpoint layout; preserve world travel.

    Root subtraction belongs to a training camera adapter, not data import.
    Coordinates for masked points remain finite and must not be supervised.
    """
    sequence.validate()
    if 'canonical_skeleton' in sequence.provenance:
        raise ValueError('sequence already declares a canonical skeleton; do not convert twice')
    expected=dict(zip(JOINT_NAMES,CMU_JOINTS))
    if sequence.provenance.get('joint_mapping') != expected:
        raise ValueError('explicit legacy CMU endpoint joint_mapping is required')
    raw=np.asarray(sequence.joints_3d,dtype=np.float64)
    result=raw.copy();valid=sequence.valid_mask.copy()
    result[:,0]=(raw[:,1]+raw[:,4])/2
    result[:,8]=(raw[:,11]+raw[:,14])/2
    result[:,7]=(result[:,0]+result[:,8])/2
    result[:,10]=(raw[:,9]+raw[:,10])/2
    result[:,9]=.75*result[:,8]+.25*result[:,10]
    valid[:,0]=valid[:,1]&valid[:,4]
    valid[:,8]=valid[:,11]&valid[:,14]
    valid[:,7]=valid[:,0]&valid[:,8]
    valid[:,9:11]=False
    provenance=copy.deepcopy(sequence.provenance)
    provenance['canonical_skeleton']=CANONICAL_SKELETON
    provenance['canonicalization']={
        'definitions':copy.deepcopy(DEFINITIONS),
        'direct_joint_indices':list(DIRECT_JOINTS),
        'supervised_joint_indices':list(SUPERVISED_JOINTS),
        'excluded_display_proxy_indices':[9,10],
        'source_root_translation_removed':False,
        'head_neck_note':'CMU upperneck/head display proxies are not equivalent to MediaPipe ear/nose observations; no supervised target or accuracy claim',
        'label_note':'Fitted CMU limb joint endpoints and derived midpoint proxies; not exact anatomical marker truth',
        'image_projection_note':'Project direct landmarks first, then recompute image midpoints; perspective projection does not commute with 3D midpoint construction',
    }
    return PoseSequence(sequence.source_id,sequence.subject_id,sequence.timestamps_us.copy(),
                        result,valid,provenance).validate()


def canonicalize_xy(xy, valid):
    """Recompute image-space midpoint features AFTER camera projection.

    Accept (...,17,2) and (...,17) arrays. This also disables mismatched head
    observations at a v2 inference boundary; it never treats a 3D head proxy as
    the same measurement as a detector's ear/nose point.
    """
    source=np.asarray(xy)
    mask=np.asarray(valid)
    if (source.ndim<2 or source.shape[-2:]!=(17,2) or source.dtype.kind not in 'fiu'
            or not np.isfinite(source).all() or mask.shape!=source.shape[:-1]
            or mask.dtype!=np.bool_):
        raise ValueError('expected finite (...,17,2) XY and boolean (...,17) mask')
    result=source.astype(np.float64,copy=True);outmask=mask.copy()
    result[...,0,:]=(source[...,1,:]+source[...,4,:])/2
    result[...,8,:]=(source[...,11,:]+source[...,14,:])/2
    result[...,7,:]=(result[...,0,:]+result[...,8,:])/2
    result[...,9,:]=.75*result[...,8,:]+.25*result[...,10,:]
    outmask[...,0]=mask[...,1]&mask[...,4]
    outmask[...,8]=mask[...,11]&mask[...,14]
    outmask[...,7]=outmask[...,0]&outmask[...,8]
    outmask[...,9:11]=False
    return result,outmask
