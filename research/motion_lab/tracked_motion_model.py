"""Own RGB+IMAGE-2D temporal 3D model trained from scratch.

MediaPipe image landmarks are an external 2D frontend, not a 3D teacher. World
landmarks, target poses, camera parameters and absolute IDs are not inputs. The
main output is a fixed-body 6D-rotation FK rig; a learned direct XYZ auxiliary
head provides training gradients and a separate diagnostic, never a GT input.
"""
from __future__ import annotations

import torch
from torch import nn
from torch.nn import functional as F

from .structured_body import forward_kinematics,identity_6d

MODEL_SCHEMA='motion-lab-tracked-image-rgb-fk-v2'
LEGACY_MODEL_SCHEMA='motion-lab-tracked-image-rgb-fk-v1'
IMAGE33_DIRECT={1:24,2:26,3:28,4:23,5:25,6:27,11:11,12:13,13:15,14:12,15:14,16:16}


def map_image33_to_body17(xy,confidence,valid):
    if (not isinstance(xy,torch.Tensor) or xy.shape[-2:]!=(33,2)
            or confidence.shape!=xy.shape[:-1] or valid.shape!=confidence.shape or valid.dtype!=torch.bool):
        raise ValueError('MP IMAGE33 XY/confidence/boolean mask required')
    q=torch.zeros(*xy.shape[:-2],17,2,device=xy.device,dtype=xy.dtype)
    c=torch.zeros(*confidence.shape[:-1],17,device=xy.device,dtype=confidence.dtype)
    m=torch.zeros(*valid.shape[:-1],17,device=xy.device,dtype=torch.bool)
    for dst,src in IMAGE33_DIRECT.items():q[...,dst,:]=xy[...,src,:];c[...,dst]=confidence[...,src];m[...,dst]=valid[...,src]
    for dst,a,b in [(0,1,4),(8,11,14),(7,0,8)]:
        q[...,dst,:]=(q[...,a,:]+q[...,b,:])/2
        c[...,dst]=torch.minimum(c[...,a],c[...,b]);m[...,dst]=m[...,a]&m[...,b]
    return q,c,m


class _TemporalBlock(nn.Module):
    def __init__(self,hidden,dilation,dropout,temporal_dropout):
        super().__init__();self.dilation=dilation
        self.conv1=nn.Conv1d(hidden,hidden,3,dilation=dilation)
        self.conv2=nn.Conv1d(hidden,hidden,3,dilation=dilation)
        self.norm1=nn.GroupNorm(8,hidden);self.norm2=nn.GroupNorm(8,hidden)
        self.dropout=nn.Dropout1d(dropout) if temporal_dropout=='channel_locked' else nn.Dropout(dropout)

    def forward(self,x):
        residual=x
        x=self.dropout(F.silu(self.norm1(self.conv1(F.pad(x,(self.dilation,self.dilation),mode='replicate')))))
        x=self.dropout(self.norm2(self.conv2(F.pad(x,(self.dilation,self.dilation),mode='replicate'))))
        return F.silu(x+residual)


class TrackedMotionModel(nn.Module):
    def __init__(self,fixed_offsets_m,*,hidden=128,dropout=.1,temporal_dropout='channel_locked'):
        super().__init__()
        if (type(hidden) is not int or hidden not in (64,128,192) or not 0<=dropout<=.5
                or temporal_dropout not in ('channel_locked','pointwise')):
            raise ValueError('bounded tracked model configuration required')
        offsets=torch.as_tensor(fixed_offsets_m,dtype=torch.float32).detach().cpu().clone()
        forward_kinematics(identity_6d((17,)),torch.zeros(3),offsets)
        self.register_buffer('fixed_offsets_m',offsets)
        self.config={'hidden':hidden,'dropout':float(dropout),'temporal_dropout':temporal_dropout}
        self.rgb_encoder=nn.Sequential(
            nn.Conv2d(3,16,5,stride=4,padding=2),nn.GroupNorm(4,16),nn.SiLU(),
            nn.Conv2d(16,24,3,stride=2,padding=1),nn.GroupNorm(4,24),nn.SiLU(),
            nn.Conv2d(24,32,3,stride=2,padding=1),nn.GroupNorm(4,32),nn.SiLU(),
            nn.AdaptiveAvgPool2d((3,3)),nn.Flatten(),nn.Linear(32*9,64),nn.LayerNorm(64),nn.SiLU())
        self.image_encoder=nn.Sequential(nn.Linear(17*4+2,hidden),nn.LayerNorm(hidden),nn.SiLU(),
                                         nn.Linear(hidden,hidden),nn.LayerNorm(hidden),nn.SiLU())
        self.fuse=nn.Sequential(nn.Linear(hidden+64,hidden),nn.LayerNorm(hidden),nn.SiLU())
        self.temporal=nn.Sequential(_TemporalBlock(hidden,1,dropout,temporal_dropout),
                                    _TemporalBlock(hidden,2,dropout,temporal_dropout))
        self.rotation_head=nn.Linear(hidden,17*6)
        self.direct_head=nn.Linear(hidden,17*3)
        nn.init.normal_(self.rotation_head.weight,std=.001);nn.init.zeros_(self.rotation_head.bias)

    def forward(self,*,rgb,image_xy,confidence,valid_mask,frame_valid,relative_dt):
        if (not isinstance(rgb,torch.Tensor) or rgb.ndim!=5 or rgb.shape[2:]!=(3,96,96)
                or rgb.dtype!=torch.float32 or not 1<=rgb.shape[1]<=65
                or not torch.isfinite(rgb).all().item() or (rgb<0).any().item() or (rgb>1).any().item()):
            raise ValueError('finite normalized RGB[B,T,3,96,96] required')
        b,t=rgb.shape[:2]
        if (image_xy.shape!=(b,t,33,2) or confidence.shape!=(b,t,33)
                or valid_mask.shape!=(b,t,33) or valid_mask.dtype!=torch.bool
                or frame_valid.shape!=(b,t) or frame_valid.dtype!=torch.bool
                or relative_dt.shape!=(b,t) or not torch.isfinite(relative_dt).all().item()
                or (relative_dt<=0).any().item() or (relative_dt>1).any().item()
                or not torch.isfinite(confidence).all().item()
                or (confidence<0).any().item() or (confidence>1).any().item()):
            raise ValueError('explicit IMAGE33/confidence/missing-state and positive relative dt required')
        finite=torch.isfinite(image_xy).all(-1)
        if (valid_mask&~finite).any().item():raise ValueError('observed image coordinates must be finite')
        observed=valid_mask&frame_valid[...,None]&finite
        clean=torch.where(observed[...,None],image_xy,torch.zeros_like(image_xy))
        q,c,m=map_image33_to_body17(clean,confidence,observed)
        relative_mask=m&m[...,:1]
        relative=q-q[...,:1,:]
        relative=relative*torch.tensor([1.,-1.],device=rgb.device,dtype=rgb.dtype)
        relative=torch.where(relative_mask[...,None],relative,torch.zeros_like(relative))
        c=torch.where(relative_mask,c,torch.zeros_like(c))
        pose=torch.cat([relative,c[...,None],relative_mask.float()[...,None]],dim=-1).flatten(-2)
        dt=torch.log2((relative_dt/.04).clamp(.025,25.))
        pose=torch.cat([pose,frame_valid.float()[...,None],dt[...,None]],dim=-1)
        image_features=self.image_encoder(pose)
        rgb_features=self.rgb_encoder(rgb.reshape(b*t,3,96,96)).reshape(b,t,64)
        hidden=self.fuse(torch.cat([image_features,rgb_features],dim=-1))
        hidden=self.temporal(hidden.transpose(1,2)).transpose(1,2)
        rotations=identity_6d((b,t,17),device=rgb.device,dtype=rgb.dtype)+self.rotation_head(hidden).reshape(b,t,17,6)
        root=torch.zeros(b,t,3,device=rgb.device,dtype=rgb.dtype)
        final=forward_kinematics(rotations,root,self.fixed_offsets_m)
        direct=self.direct_head(hidden).reshape(b,t,17,3)
        direct=direct-direct[...,:1,:]
        return {'joints_3d':final,'direct_joints_3d':direct,'rotations_6d':rotations,
                'tracking_frame_valid':frame_valid.clone(),'observed_joint_mask17':m}
