"""Learned temporal XYZ residual with explicit image skip and canonical decoder.

The image skip uses an assumed 4m pelvis depth. It is an architecture prior, not
camera calibration or a post-inference image fitting/IK step. Head/neck are display
proxies because the CMU and image detector head definitions are not equivalent.
"""
from __future__ import annotations

import torch
from torch import nn
from torch.nn import functional as F

DIRECT_JOINTS=(1,2,3,4,5,6,11,12,13,14,15,16)


class _Block(nn.Module):
    def __init__(self, channels, dilation):
        super().__init__();self.dilation=dilation
        self.a=nn.Conv1d(channels,channels,3,dilation=dilation)
        self.b=nn.Conv1d(channels,channels,3,dilation=dilation)
    def forward(self,x):
        y=F.relu(self.a(F.pad(x,(self.dilation,self.dilation),mode='replicate')))
        return F.relu(x+self.b(F.pad(y,(self.dilation,self.dilation),mode='replicate')))


class TemporalPoseModelV2(nn.Module):
    def __init__(self,channels=128,blocks=3,reference_depth=4.):
        super().__init__()
        if type(channels) is not int or not 8<=channels<=256 or type(blocks) is not int or not 1<=blocks<=4:
            raise ValueError('channels 8..256 and blocks 1..4 required')
        if not 2<=reference_depth<=10:raise ValueError('reference_depth must be in 2..10m')
        self.config={'channels':channels,'blocks':blocks,'reference_depth':float(reference_depth)}
        # Central image velocity adds one frame on each side of the TCN field.
        self.receptive_field=3+4*sum(2**i for i in range(blocks))
        self.input=nn.Conv1d(17*5+17*2,channels,1)
        self.temporal=nn.Sequential(*[_Block(channels,2**i) for i in range(blocks)])
        self.output=nn.Conv1d(channels,len(DIRECT_JOINTS)*3,1)
        nn.init.normal_(self.output.weight,std=.001);nn.init.zeros_(self.output.bias)
    def forward(self,x):
        if x.ndim!=4 or x.shape[2:]!=(17,5):raise ValueError('expected [batch,time,17,5]')
        b,t=x.shape[:2]
        # Put image coordinates and dt on body-scale numerical ranges so small
        # temporal/image changes are not drowned by binary confidence channels.
        coordinates=x[...,:2]*self.config['reference_depth']
        previous=torch.cat((coordinates[:,:1],coordinates[:,:-1]),dim=1)
        following=torch.cat((coordinates[:,1:],coordinates[:,-1:]),dim=1)
        velocity=(following-previous)*15 # fixed canonical 30Hz central difference
        normalized=torch.cat((coordinates,x[...,2:4],x[...,4:5]*30),dim=-1)
        features=torch.cat((normalized.reshape(b,t,85),velocity.reshape(b,t,34)),dim=-1)
        encoded=self.temporal(F.relu(self.input(features.transpose(1,2))))
        residual=self.output(encoded).transpose(1,2).reshape(b,t,len(DIRECT_JOINTS),3)
        points=[None]*17
        for k,j in enumerate(DIRECT_JOINTS):
            base=torch.cat((x[:,:,j,:2]*self.config['reference_depth'],torch.zeros_like(x[:,:,j,:1])),dim=-1)
            points[j]=base+residual[:,:,k]
        pelvis=(points[1]+points[4])*.5
        for j in DIRECT_JOINTS:points[j]=points[j]-pelvis
        points[0]=torch.zeros_like(pelvis)
        points[8]=(points[11]+points[14])*.5
        points[7]=points[8]*.5
        up=points[8]/torch.linalg.vector_norm(points[8],dim=-1,keepdim=True).clamp_min(.01)
        points[10]=points[8]+up*.24
        points[9]=points[8]+up*.06
        return torch.stack(points,dim=2)
