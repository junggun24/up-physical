"""Experimental 2D/bone-constrained fitting; NOT an improved learned TCN.

This deliberately publishes a different method. Image XY overrides the collapsed
network output, while a small depth prior, assumed anatomy and temporal penalties
choose one of many monocular solutions. Neither depth nor scale is measured.
"""
from __future__ import annotations

import copy
import hashlib
import math
from pathlib import Path
import time

import numpy as np
import torch

from .data import JOINT_NAMES
from .inference import _publish_json
from .player import _read_json
from .video import validate_observations

METHOD = 'tcn_2d_bone_constraints'
# Approximate adult DISPLAY anatomy in meters, not subject measurements. Derived
# torso/head proxies use the same explicit image mapping as video.py.
EDGES = ((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,7),(7,8),(8,9),(9,10),
         (8,11),(11,12),(12,13),(8,14),(14,15),(15,16),(1,4),(11,14),(0,8))
LENGTHS = np.array([.13,.43,.43,.13,.43,.43,.23,.23,.09,.16,.18,.28,.26,.18,.28,.26,.26,.36,.46],dtype=np.float32)


def _validate_frames(frames):
    if not isinstance(frames,list) or not 1 <= len(frames) <= 3600:
        raise ValueError('expected 1..3600 frames')
    previous=-1
    for f in frames:
        t=f.get('timestamp_us')
        if type(t) is not int or t <= previous or t < 0:
            raise ValueError('timestamps must strictly increase')
        previous=t
        for key,shape in (('observation_xy',(17,2)),('observation_confidence',(17,)),('observed',(17,))):
            a=np.asarray(f.get(key))
            if a.shape != shape or a.dtype.kind not in 'buif' or not np.isfinite(a).all():
                raise ValueError('invalid '+key)
            if key=='observed' and a.dtype!=np.bool_:
                raise ValueError('observed must contain booleans')
            if key=='observation_confidence' and (np.any(a<0) or np.any(a>1)):
                raise ValueError('invalid observation confidence')
        if f.get('status')=='inferred':
            a=np.asarray(f.get('joints_3d'))
            if a.shape!=(17,3) or a.dtype.kind not in 'uif' or not np.isfinite(a).all() or np.max(np.abs(a))>20:
                raise ValueError('invalid raw joints')
            if f.get('observation_status')!='observed' or not f['observed'][0] or not f['observed'][8] or sum(f['observed'])<6:
                raise ValueError('eligible original observations required')
        elif f.get('status') not in {'missing','insufficient_observations'} or f.get('joints_3d') is not None:
            raise ValueError('invalid missing frame')


def _pixel_xy(frames,width,height):
    xy=np.array([f['observation_xy'] for f in frames],dtype=np.float32)*[width,height]
    xy-=xy[:,:1];xy[:,:,1]*=-1
    return xy.astype(np.float32)


def _scale(xy,observed):
    ratios=[]
    # Use high-percentile observed segment extent to make a conservative assumed
    # scale; foreshortening remains unresolved. Proxy neck/spine are excluded.
    for k in (1,2,4,5,11,12,14,15,16,17,18):
        a,b=EDGES[k];valid=observed[:,a]&observed[:,b]
        extent=np.linalg.norm(xy[:,b]-xy[:,a],axis=-1)[valid]
        if len(extent) and np.percentile(extent,99) > 2:
            ratios.append(float(LENGTHS[k]/np.percentile(extent,99)))
    if not ratios:
        raise ValueError('insufficient nondegenerate image extents to assume body scale')
    scale=.97*min(ratios)
    if not .0001 <= scale <= .1:
        raise ValueError('assumed meters/pixel outside prototype bounds')
    return scale


def _initialize(xy,raw):
    p=np.zeros((*xy.shape[:2],3),dtype=np.float32);p[:,:,:2]=xy
    # Explicit branch convention seeds an ambiguous depth solution. A small real
    # TCN dz can choose sign only when >4cm; otherwise this is an authored prior.
    signs=(-1,-1,1,1,-1,1,-1,-1,-1,-1,1,-1,1,-1,-1,1)
    for k,(a,b) in enumerate(EDGES[:16]):
        planar=np.linalg.norm(p[:,b,:2]-p[:,a,:2],axis=-1)
        dz=np.sqrt(np.maximum(.0004,LENGTHS[k]**2-planar**2))
        prior=raw[:,b,2]-raw[:,a,2]
        sign=np.where(np.abs(prior)>.04,np.sign(prior),signs[k])
        p[:,b,2]=p[:,a,2]+sign*dz
    return p


def _diagnostics(p,raw_xy,observed,scale):
    pixel=np.linalg.norm(p[:,:,:2]/scale-raw_xy,axis=-1)
    selected=observed.copy();selected[:,0]=False
    repro=pixel[selected]
    bone=np.stack([np.linalg.norm(p[:,b]-p[:,a],axis=-1) for a,b in EDGES],axis=-1)
    up=(p[:,11]+p[:,14]-p[:,1]-p[:,4])/2
    up/=np.maximum(np.linalg.norm(up,axis=-1,keepdims=True),1e-8)
    h=p[:,4]-p[:,1];s=p[:,11]-p[:,14]
    h-=up*(h*up).sum(-1,keepdims=True);s-=up*(s*up).sum(-1,keepdims=True)
    cos=(h*s).sum(-1)/np.maximum(np.linalg.norm(h,axis=-1)*np.linalg.norm(s,axis=-1),1e-8)
    return {'reprojection_mean_px':float(repro.mean()) if len(repro) else None,
            'reprojection_p95_px':float(np.percentile(repro,95)) if len(repro) else None,
            'bone_length_mean_error_m':float(np.abs(bone-LENGTHS).mean()),
            'bone_length_max_error_m':float(np.abs(bone-LENGTHS).max()),
            'minimum_hip_width_m':float(np.linalg.norm(p[:,4]-p[:,1],axis=-1).min()),
            'minimum_shoulder_width_m':float(np.linalg.norm(p[:,11]-p[:,14],axis=-1).min()),
            'maximum_torso_lateral_mismatch_degrees':float(np.rad2deg(np.arccos(np.clip(cos,-1,1))).max()),
            'root_relative_temporal_rms_m':float(np.sqrt(np.mean((p-p.mean(0))**2)))}


def _solve(frames,width,height,steps,deadline):
    xy_pixels=_pixel_xy(frames,width,height)
    observed=np.array([f['observed'] for f in frames]);confidence=np.array([f['observation_confidence'] for f in frames],dtype=np.float32)
    raw=np.array([f['joints_3d'] for f in frames],dtype=np.float32);raw-=raw[:,:1]
    scale=_scale(xy_pixels,observed);xy=xy_pixels*scale
    # Mask BEFORE the depth branch initialization too: otherwise a discarded
    # placeholder's planar extent could still change the depth solution.
    xy=np.where(observed[:,:,None],xy,raw[:,:,:2])
    initial=_initialize(xy,raw)
    p=torch.nn.Parameter(torch.tensor(initial));target=torch.tensor(xy);weight=torch.tensor(observed*confidence)
    depth_prior=torch.tensor(raw[:,:,2]);lengths=torch.tensor(LENGTHS)
    a=torch.tensor([x[0] for x in EDGES]);b=torch.tensor([x[1] for x in EDGES])
    optimizer=torch.optim.Adam([p],lr=.012)
    completed=0
    for step in range(steps):
        if time.perf_counter()>=deadline:
            raise TimeoutError('constraint solve exceeded soft wall-clock budget; no output published')
        optimizer.zero_grad(set_to_none=True)
        q=p-p[:,:1]
        image=((q[:,:,:2]-target).square().sum(-1)*weight).sum()/weight.sum().clamp_min(1)
        bone=(torch.linalg.vector_norm(q[:,b]-q[:,a],dim=-1)-lengths).square().mean()
        centered=(q[:,0]-(q[:,1]+q[:,4])*.5).square().mean()+(q[:,8]-(q[:,11]+q[:,14])*.5).square().mean()
        derived=(q[:,7]-(q[:,0]+q[:,8])*.5).square().mean()
        up=(q[:,11]+q[:,14]-q[:,1]-q[:,4])*.5
        up=up/torch.linalg.vector_norm(up,dim=-1,keepdim=True).clamp_min(.01)
        hip=q[:,4]-q[:,1];shoulder=q[:,11]-q[:,14]
        hip=hip-up*(hip*up).sum(-1,keepdim=True);shoulder=shoulder-up*(shoulder*up).sum(-1,keepdim=True)
        hip=hip/torch.linalg.vector_norm(hip,dim=-1,keepdim=True).clamp_min(.01)
        shoulder=shoulder/torch.linalg.vector_norm(shoulder,dim=-1,keepdim=True).clamp_min(.01)
        # A soft shared torso plane prevents the collapsed prior turning chest
        # and pelvis in opposing directions. It is not a measured torso twist.
        torso=(1-(hip*shoulder).sum(-1)).clamp_min(0).square().mean()
        depth=(q[:,:,2]-depth_prior).square().mean()
        acceleration=(q[2:]-2*q[1:-1]+q[:-2]).square().mean() if len(q)>2 else q.sum()*0
        loss=12*image+4*bone+2*centered+2*derived+.015*torso+.003*depth+.25*acceleration
        if not torch.isfinite(loss):raise RuntimeError('nonfinite constraint objective')
        loss.backward();optimizer.step();completed=step+1
    out=(p-p[:,:1]).detach().numpy()
    if not np.isfinite(out).all():raise RuntimeError('nonfinite constrained coordinates')
    return out,scale,{'frames':len(frames),'completed_steps':completed,'assumed_meters_per_pixel':scale,
        'pixels_per_meter':1/scale,'before':_diagnostics(raw,xy_pixels,observed,scale),
        'after':_diagnostics(out,xy_pixels,observed,scale)}


def constrain_frames(frames,*,width,height,steps=600,max_seconds=60,max_gap_us=250000):
    if type(width) is not int or type(height) is not int or width<=0 or height<=0:
        raise ValueError('positive integer display dimensions required')
    if type(steps) is not int or not 1<=steps<=2000 or not math.isfinite(max_seconds) or not 0<max_seconds<=60:
        raise ValueError('steps 1..2000 and max_seconds (0,60] required')
    if type(max_gap_us) is not int or not 0<max_gap_us<=1_000_000:
        raise ValueError('invalid context gap')
    _validate_frames(frames)
    started=time.perf_counter();deadline=started+max_seconds;out=copy.deepcopy(frames)
    segments=[];active=[]
    for i,f in enumerate(frames):
        eligible=f['status']=='inferred'
        if active and (not eligible or f['timestamp_us']-frames[active[-1]]['timestamp_us']>max_gap_us or f.get('context_segment')!=frames[active[-1]].get('context_segment')):
            segments.append(active);active=[]
        if eligible:active.append(i)
    if active:segments.append(active)
    reports=[];old_threads=torch.get_num_threads()
    try:
        torch.set_num_threads(1)
        for indices in segments:
            p,scale,report=_solve([frames[i] for i in indices],width,height,steps,deadline)
            report['first_frame_index']=indices[0];report['last_frame_index']=indices[-1];reports.append(report)
            for i,value in zip(indices,p):out[i]['joints_3d']=value.tolist();out[i]['constraint_pixels_per_meter']=1/scale
    finally:torch.set_num_threads(old_threads)
    def aggregate(key):
        if not reports:return None
        weights=np.array([r['frames'] for r in reports])
        values=[r[key] for r in reports]
        result={}
        for name in values[0]:
            a=[r[name] for r in values]
            result[name]=min(a) if name.startswith('minimum') else max(a) if name.startswith('maximum') or 'max_error' in name or 'p95' in name else float(np.average(a,weights=weights))
        return result
    after=aggregate('after');before=aggregate('before')
    gates=None if after is None else {'source_reprojection_mean_below_12px':after['reprojection_mean_px']<12,
        'assumed_bone_mean_error_below_4cm':after['bone_length_mean_error_m']<.04,
        'hip_width_above_15cm':after['minimum_hip_width_m']>.15,
        'shoulder_width_above_20cm':after['minimum_shoulder_width_m']>.20,
        'torso_mismatch_below_50deg':after['maximum_torso_lateral_mismatch_degrees']<50}
    return out,{'method':METHOD,'camera':{'model':'weak_perspective_root_relative','scale_source':'assumed adult bone lengths and high-percentile observed image extents; independent per context segment','frame_scale_field':'constraint_pixels_per_meter'},
        'metric_scale_known':False,'depth_accuracy_validated':False,'seconds':time.perf_counter()-started,'device':'cpu',
        'assumed_anatomy':{'edges':[list(x) for x in EDGES],'lengths_m':LENGTHS.tolist(),'subject_measured':False},
        'depth_seed':'TCN dz sign only above 4cm, otherwise authored branch convention; depth solution is ambiguous',
        'objective_weights':{'image_xy':12,'bone_lengths':4,'pelvis_thorax_centers':2,'spine_proxy':2,'shared_torso_plane':.015,'tcn_depth_prior':.003,'temporal_acceleration':.25},
        'segments':reports,'before':before,'after':after,'diagnostic_gates':gates,'diagnostic_gates_pass':None if gates is None else all(gates.values()),
        'aggregate_policy':'frame-weighted segment means; extrema preserved; p95 is maximum segment p95, not pooled percentile',
        'gate_scope':'engineering residual checks only; thresholds are not calibrated 3D accuracy certification',
        'world_translation_recovered':False,'missing_frames_filled':False}


def refine_reconstruction(reconstruction_path,observations_path,output,*,steps=600,max_seconds=60):
    if not math.isfinite(max_seconds) or not 0<max_seconds<=60:
        raise ValueError('max_seconds must be in (0,60]')
    output=Path(output)
    if output.exists():raise FileExistsError(f'refusing to overwrite {output}')
    started=time.perf_counter()
    raw,rhash=_read_json(reconstruction_path);obs,ohash=_read_json(observations_path);validate_observations(obs)
    if raw.get('schema_version')!='motion-lab-reconstruction-v1' or raw.get('joint_names')!=list(JOINT_NAMES) or raw.get('reconstruction_method','tcn_only')!='tcn_only':
        raise ValueError('a raw own-TCN reconstruction is required')
    if raw.get('coordinate_space')!='root_relative_camera_x_right_y_up_z_toward_scene' or raw.get('units')!='meters_estimated':
        raise ValueError('unsupported raw coordinate convention')
    if raw.get('observations_sha256')!=ohash or raw.get('source')!=obs['source'] or raw.get('range')!=obs['range'] or raw.get('duration_us')!=obs['range']['duration_us']:
        raise ValueError('raw reconstruction and observations differ in source identity')
    if len(raw.get('frames',[]))!=len(obs['frames']):raise ValueError('raw frame count differs')
    for f,o in zip(raw['frames'],obs['frames']):
        for a,b in [('timestamp_us','timestamp_us'),('source_time_us','source_time_us'),('source_pts','source_pts'),('time_base','time_base'),('observation_xy','xy'),('observation_confidence','confidence'),('observed','observed'),('observation_status','status')]:
            if f.get(a)!=o.get(b):raise ValueError('raw reconstruction changed observations or timing')
    remaining=max_seconds-(time.perf_counter()-started)
    if remaining<=0:raise TimeoutError('constraint loading exceeded soft budget')
    frames,report=constrain_frames(raw['frames'],width=obs['source']['display_width'],height=obs['source']['display_height'],steps=steps,max_seconds=remaining)
    out=copy.deepcopy(raw);out['frames']=frames;out['reconstruction_method']=METHOD
    report.update(raw_reconstruction_sha256=rhash,implementation_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest())
    report['raw_tcn_normalization']=out.get('normalization')
    report['raw_tcn_runtime']=out.get('runtime')
    if 'quality_diagnostics' in out:report['raw_tcn_quality_diagnostics']=out.pop('quality_diagnostics')
    out['constraints']=report
    out['normalization']={'projection_model':'weak_perspective_root_relative','root_centered':True,
        'metric_scale_known':False,'frame_scale_field':'constraint_pixels_per_meter',
        'assumptions':['Per-context body scale estimated from assumed adult lengths; no measured camera calibration',
            'Image XY constraints override raw TCN output; ambiguous depth is selected by anatomy/temporal/weak TCN priors',
            'Temporal acceleration regularizer uses sample indices within each segment, not measured physical accelerations']}
    out['runtime']={'device':'cpu','stage':'experimental_constraint_fitting','seconds':time.perf_counter()-started}
    out['limitations']=raw.get('limitations',[])+[
        'EXPERIMENTAL HYBRID: image XY constraints override raw TCN output; not a newly trained or accurate TCN',
        'Weak-perspective camera and approximate adult anatomy are assumptions, not calibration',
        'Depth branch and torso plane are prior conventions; monocular depth accuracy remains unvalidated',
        'Root-relative only; image pelvis travel is not reconstructed as world motion',
        'Constraint residual reductions measure image/bone consistency, not actual 3D accuracy']
    if time.perf_counter()-started>=max_seconds:raise TimeoutError('constraint publication exceeded soft budget')
    if _read_json(reconstruction_path)[1]!=rhash or _read_json(observations_path)[1]!=ohash:
        raise ValueError('input changed during constraint fitting; no output published')
    _publish_json(out,output)
    return out
