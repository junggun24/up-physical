"""Bounded from-scratch canonical TCN reproduction experiment.

This module intentionally trains and measures the SAME sources: a small
memorization/reproduction gate, never a held-out or real-video accuracy result.
No detector depth, posthoc image fitting or reference-pose substitution is used.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path
import sys
import time

import numpy as np
import torch

from .data import JOINT_NAMES, load_sequence
from .inference import _publish_json
from .model_v2 import TemporalPoseModelV2
from .runtime import select_device, synchronize, memory_usage
from .skeleton_v2 import CANONICAL_SKELETON, canonicalize_xy
from .training import _atomic_torch_save, _rng_state, _restore_rng

VERSION='motion-lab-canonical-checkpoint-v2'
SCOPE='training-source reproduction; no held-out generalization claim'
EDGES=((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,7),(7,8),
       (8,11),(11,12),(12,13),(8,14),(14,15),(15,16),(1,4),(11,14))
WEIGHTS={'position':1.,'depth':1.,'bone':.5,'reprojection':16.,'velocity':.03}


def _deadline(deadline):
    if deadline is not None and time.perf_counter()>=deadline:raise TimeoutError('v2 soft wall-clock budget reached')


def _hash(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def _load(paths,deadline=None):
    if not paths or len(paths)>32:raise ValueError('expected 1..32 sequence paths')
    sequences=[];identities=[];seen=set();raw_seen=set();total=0
    for p in paths:
        _deadline(deadline);p=Path(p)
        if p.stat().st_size>32*1024*1024:raise ValueError('sequence exceeds 32MiB prototype limit')
        seq=load_sequence(p);total+=len(seq.timestamps_us)
        if total>20000:raise ValueError('total frames exceed bounded 20000-frame pilot')
        if seq.provenance.get('source_type')=='estimated':raise ValueError('estimated labels are not independent 3D targets')
        if seq.provenance.get('canonical_skeleton')!=CANONICAL_SKELETON:
            raise ValueError('canonical v2 skeleton preprocessing required')
        if seq.provenance.get('resampling',{}).get('target_fps')!=30:
            raise ValueError('canonical 30Hz preprocessing required')
        intervals=np.diff(seq.timestamps_us.astype(np.float64))
        if len(seq.timestamps_us)<3 or np.any(np.abs(intervals-1e6/30)>1.1):
            raise ValueError('expected at least three contiguous uniformly sampled 30Hz frames')
        if seq.valid_mask[:,9:11].any():raise ValueError('head/neck proxies must not be supervised')
        if (not np.allclose(seq.joints_3d[:,0],(seq.joints_3d[:,1]+seq.joints_3d[:,4])/2,atol=1e-6)
            or not np.allclose(seq.joints_3d[:,8],(seq.joints_3d[:,11]+seq.joints_3d[:,14])/2,atol=1e-6)
            or not np.allclose(seq.joints_3d[:,7],(seq.joints_3d[:,0]+seq.joints_3d[:,8])/2,atol=1e-6)):
            raise ValueError('canonical midpoint identities do not hold')
        raw=seq.provenance.get('amc_sha256')
        if seq.source_id in seen or (raw is not None and raw in raw_seen):raise ValueError('duplicate original source')
        seen.add(seq.source_id);raw_seen.add(raw)
        sequences.append(seq);identities.append({'source_id':seq.source_id,'subject_id':seq.subject_id,
            'sha256':_hash(p),'amc_sha256':raw,'source_type':seq.provenance['source_type'],
            'rights_basis':seq.provenance['rights_basis'],'frames':len(seq.timestamps_us)})
    return sequences,identities


def make_sample(sequence,*,yaw=0.,noise_std=0.,dropout=0.,rng=None):
    """Known +4m perspective camera; canonicalize projected midpoints BEFORE centering.

    Noise is image-normalized. Hips and shoulders remain observed so the same
    eligible pelvis/thorax normalization as the runtime is available.
    """
    if not np.isfinite([yaw,noise_std,dropout]).all() or noise_std<0 or not 0<=dropout<1:
        raise ValueError('invalid sample camera/noise/dropout')
    rng=np.random.default_rng(0) if rng is None else rng
    c,s=math.cos(yaw),math.sin(yaw);rotation=np.array([[c,0,s],[0,1,0],[-s,0,c]],dtype=np.float32)
    y=(sequence.joints_3d-sequence.joints_3d[:,:1]).astype(np.float32)@rotation.T
    z=y[:,:,2]+4.
    valid=sequence.valid_mask.copy()&(z>0.25);valid[:,9:11]=False
    xy=y[:,:,:2]/np.maximum(z[:,:,None],.25)
    # Detector convention: root/torso are image-midpoints, not projections of
    # the 3D midpoint. This distinction matters under perspective.
    xy,visible=canonicalize_xy(xy,valid)
    observed=visible.copy()
    if noise_std:xy=xy+rng.normal(0,noise_std,xy.shape)
    if dropout:
        keep=rng.random(observed.shape)>=dropout
        keep[:,[1,4,11,14]]=True
        observed&=keep
    xy,observed=canonicalize_xy(xy,observed)
    xy=xy-xy[:,:1]
    xy=np.where(observed[:,:,None],xy,0)
    dt=np.zeros(len(y),np.float32);dt[1:]=np.diff(sequence.timestamps_us)/1e6
    confidence=observed.astype(np.float32)
    features=np.concatenate((xy,confidence[:,:,None],observed[:,:,None],
        np.broadcast_to(dt[:,None,None],(*observed.shape,1))),axis=-1).astype(np.float32)
    # Validity is an observation/supervision contract, independent of whether a
    # structurally zero root is included in a particular loss or metric.
    target_mask=valid&valid[:,:1]
    return features,y.astype(np.float32),target_mask


def structured_loss(prediction,target,mask,*,dt=1/30):
    if prediction.shape!=target.shape or prediction.shape[-2:]!=(17,3) or mask.shape!=target.shape[:-1]:
        raise ValueError('loss input shape mismatch')
    position_mask=mask.clone();position_mask[:,:,0]=False
    m=position_mask.to(prediction.dtype);count=m.sum().clamp_min(1)
    position=((prediction-target).square().sum(-1)*m).sum()/(3*count)
    depth=((prediction[:,:,:,2]-target[:,:,:,2]).square()*m).sum()/count
    left=[e[0] for e in EDGES];right=[e[1] for e in EDGES]
    bone_mask=mask[:,:,left]&mask[:,:,right]
    # Root is structurally zero and excluded from position loss, but its bones
    # are still supervised if the distal endpoint is available.
    for k,(a,b) in enumerate(EDGES):
        if a==0:bone_mask[:,:,k]=mask[:,:,b]
    lengths=lambda p:torch.linalg.vector_norm(p[:,:,right]-p[:,:,left],dim=-1)
    bone=((lengths(prediction)-lengths(target)).square()*bone_mask).sum()/bone_mask.sum().clamp_min(1)
    def project(p):
        uv=p[:,:,:,:2]/(p[:,:,:,2:]+4.).clamp_min(.25)
        root=(uv[:,:,1]+uv[:,:,4])*.5
        uv=uv-root[:,:,None]
        # Only the directly observed body joints enter this reprojection term.
        return uv
    direct_mask=mask.clone();direct_mask[:,:,[0,7,8,9,10]]=False
    reprojection=((project(prediction)-project(target)).square().sum(-1)*direct_mask).sum()/(2*direct_mask.sum().clamp_min(1))
    vm=position_mask[:,1:]&position_mask[:,:-1]
    pv=(prediction[:,1:]-prediction[:,:-1])/dt;tv=(target[:,1:]-target[:,:-1])/dt
    velocity=((pv-tv).square().sum(-1)*vm).sum()/(3*vm.sum().clamp_min(1)) if prediction.shape[1]>1 else prediction.sum()*0
    values=dict(position=position,depth=depth,bone=bone,reprojection=reprojection,velocity=velocity)
    values['total']=sum(WEIGHTS[k]*v for k,v in values.items())
    return values


def predict_features(model,features,device,*,batch_size=128,deadline=None):
    if type(batch_size) is not int or not 1<=batch_size<=512:raise ValueError('batch_size must be in 1..512')
    x=np.asarray(features,dtype=np.float32)
    if x.ndim!=3 or x.shape[1:]!=(17,5) or not len(x) or not np.isfinite(x).all():raise ValueError('invalid features')
    half=model.receptive_field//2;pred=[];model.eval()
    with torch.no_grad():
        for start in range(0,len(x),batch_size):
            _deadline(deadline)
            centers=np.arange(start,min(start+batch_size,len(x)))
            indices=np.clip(centers[:,None]+np.arange(-half,half+1),0,len(x)-1)
            output=model(torch.from_numpy(x[indices]).to(device))[:,half]
            pred.append(output.detach().cpu().numpy())
    out=np.concatenate(pred)
    if not np.isfinite(out).all():raise RuntimeError('nonfinite learned output')
    return out


def reproduction_metrics(reference,prediction,mask):
    m=mask.copy();m[:,[0,9,10]]=False
    error=np.linalg.norm(prediction-reference,axis=-1);count=int(m.sum())
    if not count:raise ValueError('no supervised body targets')
    means=np.sum(reference*m[:,:,None],axis=0)/np.maximum(m.sum(0),1)[:,None]
    baseline=np.linalg.norm(reference-means,axis=-1)[m].mean()
    a=np.where(m[:,:,None],reference-means,0)
    pred_mean=np.sum(prediction*m[:,:,None],axis=0)/np.maximum(m.sum(0),1)[:,None]
    b=np.where(m[:,:,None],prediction-pred_mean,0)
    ae=float(np.square(a).sum());be=float(np.square(b).sum())
    vm=m[1:]&m[:-1];tv=np.diff(reference,axis=0)*30;pv=np.diff(prediction,axis=0)*30
    v_error=float(np.sqrt(np.square(pv-tv).sum(-1)[vm].mean())) if vm.any() else None
    v_target=float(np.sqrt(np.square(tv).sum(-1)[vm].mean())) if vm.any() else None
    bones=[]
    for start,end in EDGES:
        good=m[:,end] if start==0 else m[:,start]&m[:,end]
        d=np.linalg.norm(prediction[:,end]-prediction[:,start],axis=-1)-np.linalg.norm(reference[:,end]-reference[:,start],axis=-1)
        bones.extend(np.abs(d[good]).tolist())
    return {'mpjpe_m':float(error[m].mean()),'depth_mae_m':float(np.abs(prediction[:,:,2]-reference[:,:,2])[m].mean()),
        'static_per_clip_mean_baseline_mpjpe_m':float(baseline),
        'error_to_static_baseline_ratio':float(error[m].mean()/baseline) if baseline>1e-12 else None,
        'motion_rms_ratio':float(np.sqrt(be/ae)) if ae>1e-12 else None,
        'temporal_correlation':float(np.clip((a*b).sum()/np.sqrt(ae*be),-1,1)) if ae*be>1e-12 else None,
        'velocity_rmse_mps':v_error,'reference_velocity_rms_mps':v_target,
        'relative_velocity_error':v_error/v_target if v_target is not None and v_target>1e-12 else None,
        'bone_length_mae_m':float(np.mean(bones)),'valid_joint_samples':count,
        'head_neck_supervised':False,'baseline_scope':'oracle per-clip static temporal mean, computed from the same reference labels'}


def _evaluate(model,sequences,device,*,yaw=0.,deadline=None,export=False,batch_size=128):
    clips=[]
    for sequence in sequences:
        _deadline(deadline);x,y,m=make_sample(sequence,yaw=yaw)
        p=predict_features(model,x,device,batch_size=batch_size,deadline=deadline)
        clip={'source_id':sequence.source_id,'subject_id':sequence.subject_id,'metrics':reproduction_metrics(y,p,m)}
        if export:clip.update(timestamps_us=sequence.timestamps_us.tolist(),reference=y.tolist(),prediction=p.tolist(),
            valid_mask=m.tolist(),projection_xy=x[:,:,:2].tolist(),observed=x[:,:,3].astype(bool).tolist())
        clips.append(clip)
    return {'mean_mpjpe_m':float(np.mean([c['metrics']['mpjpe_m'] for c in clips])),
            'mean_depth_mae_m':float(np.mean([c['metrics']['depth_mae_m'] for c in clips])),
            'aggregation':'equal mean over original clips; per-clip metrics also reported','clips':clips}


def load_checkpoint_v2(path):
    path=Path(path)
    if path.stat().st_size>100*1024*1024:raise ValueError('checkpoint exceeds 100MiB')
    state=torch.load(path,weights_only=True,map_location='cpu')
    if not isinstance(state,dict) or state.get('version')!=VERSION or state.get('joint_names')!=list(JOINT_NAMES):
        raise ValueError('unsupported canonical v2 checkpoint')
    if type(state.get('step')) is not int or state['step']<0:raise ValueError('invalid checkpoint step')
    return state


def fit_overfit(sequence_paths,output,*,device='auto',steps=2000,channels=128,blocks=3,batch_size=32,
                learning_rate=.001,seed=17,noise_std=0.,dropout=0.,random_yaw=False,max_seconds=600.,resume=None,
                progress_callback=None):
    if type(steps) is not int or not 1<=steps<=100000 or type(batch_size) is not int or not 1<=batch_size<=128:
        raise ValueError('invalid bounded steps/batch_size')
    if not np.isfinite([learning_rate,noise_std,dropout,max_seconds]).all() or not 0<learning_rate<=.05 or noise_std<0 or not 0<=dropout<.8 or not 0<max_seconds<=3600:
        raise ValueError('invalid learning/noise/dropout/wall-clock bound')
    started=time.perf_counter();deadline=started+max_seconds
    sequences,identities=_load(sequence_paths,deadline);selected=select_device(device)
    torch.manual_seed(seed);rng=np.random.default_rng(seed)
    model=TemporalPoseModelV2(channels=channels,blocks=blocks).to(selected)
    optimizer=torch.optim.Adam(model.parameters(),lr=learning_rate)
    identity={'sources':identities,'canonical_skeleton':CANONICAL_SKELETON,'model':model.config,
        'fps':30,'features':'root-centered projected image xy,confidence,observed,delta_seconds',
        'projection':'perspective at +4m; image midpoints recomputed before root centering',
        'loss_weights':WEIGHTS,'batch_size':batch_size,'learning_rate':learning_rate,'seed':seed,
        'noise_std':noise_std,'dropout':dropout,'random_yaw':bool(random_yaw),
        'implementation_sha256':{n:_hash(Path(__file__).with_name(n)) for n in ('model_v2.py','training_v2.py','skeleton_v2.py','dataset_v2.py')},
        'decoder':'learned XYZ residual plus image XY*4m skip; midpoint identities; unsupervised head/neck trunk display proxy',
        'derived_input':'30Hz central image-XY velocity, with repeated raw clip endpoints',
        'initialization':'random; no pretrained weights','context_frames':model.receptive_field,
        'training_window':model.receptive_field+2,'supervised_output':'central three frames; velocity uses consecutive targets',
        'boundary':'same-source endpoint repetition; same in training and prediction'}
    step0=0
    if resume:
        state=load_checkpoint_v2(resume)
        if state['identity']!=identity:raise ValueError('resume identity differs from data, code or configuration')
        if state['step']>=steps:raise ValueError('total steps must exceed resumed step')
        model.load_state_dict(state['model_state']);optimizer.load_state_dict(state['optimizer_state'])
        _restore_rng(state['rng_state'],rng,selected);step0=state['step']
    output=Path(output)
    if output.exists():raise FileExistsError('output directory already exists; resume into a new run')
    output.mkdir(parents=True)
    initial=_evaluate(model,sequences,selected,deadline=deadline)
    half=model.receptive_field//2+1;losses=[];completed=step0
    for step in range(step0,steps):
        if time.perf_counter()>=deadline:break
        chunks=[];targets=[];masks=[]
        # Equal clip probability rather than weighting a long recording more.
        assignments=rng.integers(len(sequences),size=batch_size)
        for i in np.unique(assignments):
            count=int(np.sum(assignments==i));seq=sequences[int(i)]
            yaw=float(rng.uniform(-math.pi,math.pi)) if random_yaw else 0.
            x,y,m=make_sample(seq,yaw=yaw,noise_std=noise_std,dropout=dropout,rng=rng)
            centers=rng.integers(len(x),size=count)
            context=np.clip(centers[:,None]+np.arange(-half,half+1),0,len(x)-1)
            central=np.clip(centers[:,None]+[-1,0,1],0,len(x)-1)
            chunks.append(x[context]);targets.append(y[central]);masks.append(m[central])
        x=torch.from_numpy(np.concatenate(chunks)).to(selected)
        y=torch.from_numpy(np.concatenate(targets)).to(selected)
        m=torch.from_numpy(np.concatenate(masks)).to(selected)
        model.train();optimizer.zero_grad(set_to_none=True)
        prediction=model(x)[:,half-1:half+2]
        terms=structured_loss(prediction,y,m);loss=terms['total']
        if not torch.isfinite(loss).item():raise RuntimeError('nonfinite v2 training loss')
        loss.backward()
        if any(not torch.isfinite(p.grad).all().item() for p in model.parameters() if p.grad is not None):
            raise RuntimeError('nonfinite v2 training gradients')
        torch.nn.utils.clip_grad_norm_(model.parameters(),1.);optimizer.step();completed=step+1
        if (step-step0)%100==0:
            record={'step':completed,**{k:float(v.detach().item()) for k,v in terms.items()}}
            losses.append(record)
            if progress_callback is not None:
                progress_callback({'stage':'training_in_progress','elapsed_seconds':time.perf_counter()-started,
                                   'requested_total_steps':steps,**record})
    synchronize(selected)
    if completed==step0:raise TimeoutError('time limit reached before a training update')
    final=None
    try:final=_evaluate(model,sequences,selected,deadline=deadline)
    except TimeoutError:pass
    for path,item in zip(sequence_paths,identities):
        if _hash(path)!=item['sha256']:raise ValueError('training source changed during run; checkpoint not published')
    state={'version':VERSION,'joint_names':list(JOINT_NAMES),'identity':identity,'step':completed,
        'model_state':model.state_dict(),'optimizer_state':optimizer.state_dict(),'rng_state':_rng_state(rng,selected),'device':str(selected)}
    _atomic_torch_save(state,output/'checkpoint.pt')
    report={'schema_version':'motion-lab-training-v2','scope':SCOPE,'identity':identity,'device':str(selected),
        'parameter_device':str(next(model.parameters()).device),'requested_device':device,
        'completed_steps':completed,'start_step':step0,'requested_total_steps':steps,'parameter_count':sum(p.numel() for p in model.parameters()),
        'initial':initial,'final':final,'final_metrics_complete':final is not None,'sampled_losses':losses,
        'wall_seconds':time.perf_counter()-started,'max_seconds':max_seconds,
        'budget':'soft wall-clock checked between operations; checkpoint/report writes may overrun',
        'stop_reason':'step_limit' if completed==steps else 'time_limit','memory':memory_usage(selected),
        'limitations':['Training-source reproduction only, not person/action-independent evaluation',
            'Input is mocap-projected 2D; matching a real detector or monocular depth generalization is unverified',
            'Known assumed projection/depth and fixed 30Hz; no camera calibration or global travel recovery',
            'Image skip preserves XY by architecture; report depth and motion metrics separately',
            'Head/neck are derived display proxies excluded from independent body supervision']}
    _publish_json(report,output/'report.json')
    return report


def predict_checkpoint(checkpoint,sequence_paths,*,device='cpu',camera_yaw=0.,batch_size=128,max_seconds=120.):
    if not np.isfinite([camera_yaw,max_seconds]).all() or not 0<max_seconds<=3600:raise ValueError('invalid prediction bounds')
    started=time.perf_counter();deadline=started+max_seconds
    state=load_checkpoint_v2(checkpoint)
    actual={n:_hash(Path(__file__).with_name(n)) for n in ('model_v2.py','training_v2.py','skeleton_v2.py','dataset_v2.py')}
    if state['identity'].get('implementation_sha256')!=actual:
        raise ValueError('checkpoint implementation identity differs from current inference/preprocessing code')
    sequences,identities=_load(sequence_paths,deadline)
    selected=select_device(device);model=TemporalPoseModelV2(**state['identity']['model']).to(selected);model.load_state_dict(state['model_state'])
    result=_evaluate(model,sequences,selected,yaw=camera_yaw,deadline=deadline,export=True,batch_size=batch_size)
    train_ids={x['source_id'] for x in state['identity']['sources']}
    train_raw={x['amc_sha256'] for x in state['identity']['sources'] if x.get('amc_sha256')}
    for clip,identity,sequence in zip(result['clips'],identities,sequences):
        clip.update(input_sha256=identity['sha256'],training_source_reused=clip['source_id'] in train_ids or identity.get('amc_sha256') in train_raw,
                    reference_provenance=sequence.provenance)
    for p,i in zip(sequence_paths,identities):
        if _hash(p)!=i['sha256']:raise ValueError('prediction source changed during evaluation')
    return {'schema_version':'motion-lab-reproduction-pairs-v2','metadata':{
        'checkpoint_sha256':_hash(checkpoint),'checkpoint_step':state['step'],'training_identity':state['identity'],
        'joint_names':list(JOINT_NAMES),'canonical_skeleton':CANONICAL_SKELETON,'fps':30,
        'camera_yaw_radians':camera_yaw,'projection_depth_m':4.,'scope':SCOPE,
        'device':str(selected),'parameter_device':str(next(model.parameters()).device),'seconds':time.perf_counter()-started,
        'inference':'pure learned model forward; no posthoc IK or reference replacement',
        'head_neck':'unsupervised trunk-derived display proxy'},**result}


def main():
    parser=argparse.ArgumentParser(description=__doc__);sub=parser.add_subparsers(dest='command',required=True)
    p=sub.add_parser('train');p.add_argument('--sequences',nargs='+',required=True);p.add_argument('--output',required=True)
    p.add_argument('--device',default='auto');p.add_argument('--steps',type=int,default=2000);p.add_argument('--channels',type=int,default=128)
    p.add_argument('--blocks',type=int,default=3);p.add_argument('--batch-size',type=int,default=32);p.add_argument('--learning-rate',type=float,default=.001)
    p.add_argument('--seed',type=int,default=17);p.add_argument('--noise-std',type=float,default=0.);p.add_argument('--dropout',type=float,default=0.)
    p.add_argument('--random-yaw',action='store_true');p.add_argument('--max-seconds',type=float,default=600.);p.add_argument('--resume')
    p=sub.add_parser('predict');p.add_argument('--checkpoint',required=True);p.add_argument('--sequences',nargs='+',required=True)
    p.add_argument('--output',required=True);p.add_argument('--device',default='cpu');p.add_argument('--yaw-degrees',type=float,default=0.)
    p.add_argument('--batch-size',type=int,default=128);p.add_argument('--max-seconds',type=float,default=120.)
    args=parser.parse_args();options=vars(args).copy();command=options.pop('command')
    if command=='train':
        paths=options.pop('sequences');out=options.pop('output')
        report=fit_overfit(paths,out,progress_callback=lambda item:print(json.dumps(item),file=sys.stderr,flush=True),**options)
        print(json.dumps({k:report[k] for k in ('scope','completed_steps','device','wall_seconds','initial','final')},indent=2,allow_nan=False))
    else:
        paths=options.pop('sequences');out=options.pop('output');options['camera_yaw']=math.radians(options.pop('yaw_degrees'))
        result=predict_checkpoint(sequence_paths=paths,**options);_publish_json(result,out)
        print(json.dumps({'output':str(out),'mean_mpjpe_m':result['mean_mpjpe_m'],'clips':len(result['clips'])},indent=2))


if __name__=='__main__':main()
