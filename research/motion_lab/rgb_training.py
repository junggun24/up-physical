"""Small own RGB temporal predictor with a fixed rotation/FK body.

This is a bounded research baseline. Body lengths come ONLY from the training
labels and remain shared for evaluation. No target positions, rotations or root
trajectory enter the prediction network. A root-relative pose is predicted;
global travel, camera estimation, contact and anatomical limits are not modeled.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import tempfile
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from .runtime import select_device, synchronize, memory_usage
from .structured_body import PARENTS, RIG_SCHEMA, default_offsets, identity_6d, forward_kinematics
from .structured_fit import publish_json

CORE = (1,2,3,4,5,6,7,8,11,12,13,14,15,16)
CHECKPOINT_SCHEMA = 'motion-lab-tiny-rgb-fk-v1'


class TinyRGBMotionModel(nn.Module):
    def __init__(self, channels=16):
        super().__init__()
        if type(channels) is not int or not 8 <= channels <= 64:
            raise ValueError('channels must be an integer in 8..64')
        self.config = {'channels': channels}
        hidden = channels*2
        self.encoder = nn.Sequential(
            nn.Conv2d(3,channels,5,stride=2,padding=2), nn.ReLU(),
            nn.Conv2d(channels,hidden,3,stride=2,padding=1), nn.ReLU(),
            nn.Conv2d(hidden,hidden,3,padding=1), nn.ReLU(), nn.AdaptiveAvgPool2d((4,4)),
        )
        self.features = nn.Linear(hidden*16,hidden)
        self.temporal = nn.Conv1d(hidden,hidden,3)
        self.rotations = nn.Linear(hidden,17*6)
        nn.init.normal_(self.rotations.weight,std=.001)
        nn.init.zeros_(self.rotations.bias)

    def forward(self, rgb, offsets):
        if (not isinstance(rgb,torch.Tensor) or rgb.ndim != 5 or rgb.shape[2] != 3
                or not rgb.is_floating_point() or not 1 <= rgb.shape[1] <= 1000
                or min(rgb.shape[-2:]) < 16 or max(rgb.shape[-2:]) > 256
                or not torch.isfinite(rgb).all().item()):
            raise ValueError('expected finite float RGB [B,T,3,H,W], sides16..256')
        b,t = rgb.shape[:2]
        encoded = self.encoder(rgb.reshape(b*t,3,*rgb.shape[-2:])).flatten(1)
        features = F.relu(self.features(encoded)).reshape(b,t,-1).transpose(1,2)
        features = F.relu(self.temporal(F.pad(features,(1,1),mode='replicate'))).transpose(1,2)
        rotations = identity_6d((b,t,17),device=rgb.device,dtype=rgb.dtype) + self.rotations(features).reshape(b,t,17,6)
        return forward_kinematics(rotations,torch.zeros(b,t,3,device=rgb.device,dtype=rgb.dtype),offsets)


def _text(value):
    return isinstance(value,str) and bool(value.strip()) and value == value.strip()


def _samples(dataset, *, allow_synthetic, allow_published_dataset=False):
    if not 1 <= len(dataset) <= 2048:
        raise ValueError('bounded baseline requires 1..2048 windows')
    audits = getattr(dataset,'audits',None)
    if (not isinstance(audits,list) or not audits or any(
            not a.get('paired_gate_passed',False) and not
            (allow_published_dataset and a.get('published_temporal_pair_passed') is True)
            for a in audits)):
        raise ValueError('dataset needs current passing pairing audit or explicit published temporal diagnostic records')
    result = []; bytes_used = 0
    for index in range(len(dataset)):
        item = dataset[index]
        rgb, target, mask = item['rgb'],item['joints_3d_root_relative'],item['root_relative_mask']
        times = item['video_timestamps_us']
        if (not isinstance(rgb,torch.Tensor) or rgb.ndim != 4 or rgb.shape[1] != 3
                or rgb.dtype != torch.float32 or not 1 <= rgb.shape[0] <= 1000
                or min(rgb.shape[-2:]) < 16 or max(rgb.shape[-2:]) > 256
                or not torch.isfinite(rgb).all() or (rgb<0).any() or (rgb>1).any()
                or not isinstance(target,torch.Tensor) or target.shape != (len(rgb),17,3)
                or not target.is_floating_point() or not torch.isfinite(target).all()
                or not isinstance(mask,torch.Tensor) or mask.shape != (len(rgb),17) or mask.dtype != torch.bool
                or not isinstance(times,torch.Tensor) or times.shape != (len(rgb),)
                or times.dtype not in (torch.int64,torch.int32)
                or any(int(b) <= int(a) for a,b in zip(times,times[1:]))):
            raise ValueError('RGB, 3D, masks and original times must satisfy training contract')
        if not mask[:,0].all() or not mask[:,CORE].any() or target[:,0].abs().max() > 1e-6:
            raise ValueError('valid zero root and at least one supervised body joint required')
        for key in ('capture_id','subject_group_id','joint_definition','split'):
            if not _text(item[key]): raise ValueError('explicit data group IDs and joint definition required')
        synthetic = item.get('synthetic_fixture')
        if type(synthetic) is not bool or (synthetic and not allow_synthetic):
            raise ValueError('synthetic training needs explicit fixture opt-in')
        published = item.get('published_dataset_training_ready',False)
        if type(published) is not bool:
            raise ValueError('published dataset readiness must be native boolean')
        if not synthetic and item.get('measured_training_ready') is not True:
            if not (allow_published_dataset and published):
                raise ValueError('real samples require a current measured gate or explicit published dataset opt-in')
        hashes = json.loads(item.get('raw_source_hashes_json','[]'))
        if (not isinstance(hashes,list) or any(not isinstance(h,str) or len(h)!=64
                or any(c not in '0123456789abcdef' for c in h) for h in hashes)):
            raise ValueError('raw source digests must be a JSON list of lowercase SHA256')
        if not synthetic and not hashes:
            raise ValueError('real samples need capture-specific original source hashes')
        mask = mask.cpu().clone(); mask[:,9:11] = False
        sample = dict(item)
        sample.update(rgb=rgb.cpu().clone(),target=target.cpu().float().clone(),mask=mask,
                      times=times.cpu().long().clone(),raw_hashes=hashes)
        bytes_used += rgb.numel()*rgb.element_size()+target.numel()*target.element_size()
        if bytes_used > 512*1024*1024: raise ValueError('training snapshot exceeds512MiB')
        result.append(sample)
    shapes = {tuple(s['rgb'].shape) for s in result}
    if len(shapes) != 1: raise ValueError('baseline batches need one RGB/window shape')
    return result


def infer_training_offsets(samples):
    """Estimate one reference body's lengths from TRAIN labels, never test GT."""
    offsets = default_offsets()
    for j,parent in enumerate(PARENTS[1:],1):
        if j in (9,10): continue
        lengths = []
        for item in samples:
            target = item.get('target',item.get('joints_3d_root_relative'))
            mask = item.get('mask',item.get('root_relative_mask'))
            valid = mask[:,j] & mask[:,parent]
            lengths.append((target[:,j]-target[:,parent]).norm(dim=-1)[valid].cpu())
        lengths = torch.cat(lengths)
        if not len(lengths) or not torch.isfinite(lengths).all() or lengths.median() <= 1e-6:
            raise ValueError(f'no valid training reference length for edge{parent}->{j}')
        offsets[j] *= lengths.median()/offsets[j].norm()
    return offsets


def _groups(samples):
    return {'captures':sorted({s['capture_id'] for s in samples}),
            'subjects':sorted({s['subject_group_id'] for s in samples}),
            'raw_hashes':sorted({h for s in samples for h in s['raw_hashes']}),
            'splits':sorted({s['split'] for s in samples}),
            'windows':len(samples),'joint_definitions':sorted({s['joint_definition'] for s in samples})}


def _validate_partitions(train,validation,protocol):
    a,b = _groups(train),_groups(validation)
    if protocol not in ('person_independent','capture_independent'):
        raise ValueError('explicit person_independent or capture_independent protocol required')
    if a['splits'] != ['train'] or b['splits'] not in (['validation'],['test']):
        raise ValueError('training and evaluation must declare distinct correct splits')
    if a['joint_definitions'] != b['joint_definitions'] or len(a['joint_definitions']) != 1:
        raise ValueError('training and evaluation joint definitions must agree')
    if set(a['captures']) & set(b['captures']) or set(a['raw_hashes']) & set(b['raw_hashes']):
        raise ValueError('original capture/source leaks across train/evaluation')
    overlap = sorted(set(a['subjects']) & set(b['subjects']))
    if overlap and protocol == 'person_independent':
        raise ValueError('subject leaks across person-independent evaluation')
    return a,b,overlap


def _stack(samples,indices,device):
    selected = [samples[i] for i in indices]
    return (torch.stack([s['rgb'] for s in selected]).to(device),
            torch.stack([s['target'] for s in selected]).to(device),
            torch.stack([s['mask'] for s in selected]).to(device),
            torch.stack([s['times'] for s in selected]).to(device))


def _loss(prediction,target,mask,times,velocity_loss_weight=.002):
    valid = mask[:,:,CORE]
    difference = prediction[:,:,CORE]-target[:,:,CORE]
    if not valid.any(): raise ValueError('empty supervised training batch')
    position = difference[valid].square().mean()
    if prediction.shape[1] <= 1: return position
    velocity_mask = valid[:,1:] & valid[:,:-1]
    dt = (times[:,1:]-times[:,:-1]).float()/1e6
    if (dt<=0).any(): raise ValueError('nonpositive original frame dt')
    velocity_difference = (difference[:,1:]-difference[:,:-1])/dt[:,:,None,None]
    return position + (velocity_loss_weight*velocity_difference[velocity_mask].square().mean() if velocity_mask.any() else 0)


def _mean_pose(samples):
    sums = torch.zeros(17,3); counts = torch.zeros(17)
    seen = set()
    for s in samples:
        for i,timestamp in enumerate(s['times'].tolist()):
            key = (s['capture_id'],timestamp)
            if key in seen: continue
            seen.add(key); sums += s['target'][i]*s['mask'][i,:,None]; counts += s['mask'][i]
    return sums/counts.clamp_min(1)[:,None]


def _evaluate(model,offsets,samples,device,batch_size,constant_pose=None):
    model.eval(); records = {}; observed_adjacencies = set()
    with torch.no_grad():
        for start in range(0,len(samples),batch_size):
            indices = list(range(start,min(start+batch_size,len(samples))))
            rgb,target,mask,_ = _stack(samples,indices,device)
            predicted = (model(rgb,offsets) if constant_pose is None else
                         constant_pose.to(device).expand(len(indices),rgb.shape[1],17,3)).cpu()
            for b,index in enumerate(indices):
                s = samples[index]
                for left,right in zip(s['times'].tolist(),s['times'][1:].tolist()):
                    observed_adjacencies.add(((s['capture_id'],left),(s['capture_id'],right)))
                for t,timestamp in enumerate(s['times'].tolist()):
                    key = (s['capture_id'],timestamp)
                    score = min(t,len(s['times'])-1-t)
                    if key in records:
                        old = records[key]
                        if not torch.equal(old['mask'],s['mask'][t]) or not torch.allclose(old['target'],s['target'][t]):
                            raise ValueError('overlapping windows contradict original labels')
                        if score > old['context_score']:
                            old['prediction'] = predicted[b,t].clone(); old['context_score'] = score
                    else:
                        records[key] = {'prediction':predicted[b,t].clone(),'context_score':score,
                                        'target':s['target'][t],'mask':s['mask'][t]}
    errors = []; velocity_errors = []; pred_energy = []; target_energy = []
    keys = sorted(records)
    for key in keys:
        r = records[key]
        valid = r['mask'][list(CORE)]
        errors.extend((r['prediction'][list(CORE)]-r['target'][list(CORE)]).norm(dim=-1)[valid].tolist())
    for a,b in sorted(observed_adjacencies):
        x,y = records[a],records[b]; mask = x['mask'][list(CORE)] & y['mask'][list(CORE)]
        if not mask.any(): continue
        dt = (b[1]-a[1])/1e6
        pv = (y['prediction'][list(CORE)]-x['prediction'][list(CORE)])/dt
        tv = (y['target'][list(CORE)]-x['target'][list(CORE)])/dt
        velocity_errors.extend((pv-tv).norm(dim=-1)[mask].tolist())
        pred_energy.extend(pv[mask].square().sum(dim=-1).tolist())
        target_energy.extend(tv[mask].square().sum(dim=-1).tolist())
    if not errors: raise ValueError('no evaluable held-out labels')
    prms = math.sqrt(float(np.mean(pred_energy))) if pred_energy else None
    trms = math.sqrt(float(np.mean(target_energy))) if target_energy else None
    length_error = None
    if constant_pose is None:
        predicted_points = torch.stack([records[key]['prediction'] for key in keys])
        length_error = max(((predicted_points[:,j]-predicted_points[:,p]).norm(dim=-1)
                            -offsets[j].detach().cpu().norm()).abs().max().item()
                           for j,p in enumerate(PARENTS[1:],1))
    return {'mpjpe_m':float(np.mean(errors)),'p95_joint_error_m':float(np.percentile(errors,95)),
            'velocity_error_m_per_s':float(np.mean(velocity_errors)) if velocity_errors else None,
            'prediction_rms_velocity_m_per_s':prms,'target_rms_velocity_m_per_s':trms,
            'motion_energy_ratio':prms/trms if trms is not None and trms>1e-9 else None,
            'unique_capture_frames':len(records),'supervised_joint_samples':len(errors),
            'fixed_bone_length_max_error_m':length_error,
            'window_overlap_policy':'one_most_central_context_prediction_per_capture_timestamp_stable_ties',
            'alignment':'root_relative_only_no_rotation_scale_or_PA_alignment'}


def _save_checkpoint(value,path):
    path=Path(path); temporary=None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as handle:
            temporary=Path(handle.name)
        torch.save(value,temporary)
        os.link(temporary,path)
    finally:
        if temporary is not None: temporary.unlink(missing_ok=True)


def load_rgb_checkpoint(path,*,device='cpu'):
    selected=select_device(device)
    wire=torch.load(path,map_location='cpu',weights_only=True)
    expected={'schema_version','rig_schema','config','state_dict','fixed_offsets_m','metadata'}
    if (not isinstance(wire,dict) or set(wire)!=expected or wire['schema_version']!=CHECKPOINT_SCHEMA
            or wire['rig_schema']!=RIG_SCHEMA): raise ValueError('unsupported RGB checkpoint')
    model=TinyRGBMotionModel(**wire['config'])
    for tensor in wire['state_dict'].values():
        if not isinstance(tensor,torch.Tensor) or not torch.isfinite(tensor).all():
            raise ValueError('checkpoint has nonfinite model weights')
    model.load_state_dict(wire['state_dict'],strict=True)
    offsets=wire['fixed_offsets_m']
    forward_kinematics(identity_6d((17,)),torch.zeros(3),offsets)
    return model.to(selected).eval(),offsets.to(selected),wire['metadata']


def train_rgb(train_dataset,validation_dataset,output,*,device='cpu',steps=500,max_seconds=180,
              batch_size=8,channels=16,seed=17,allow_synthetic=False,
              allow_published_dataset=False,evaluation_protocol='person_independent',velocity_loss_weight=.002):
    output=Path(output)
    if output.exists(): raise FileExistsError(output)
    if (type(steps) is not int or not 1<=steps<=10000 or type(batch_size) is not int or not 1<=batch_size<=64
            or type(seed) is not int or type(allow_synthetic) is not bool or type(allow_published_dataset) is not bool
            or type(max_seconds) not in (int,float) or not math.isfinite(max_seconds) or not 0<max_seconds<=600):
        raise ValueError('bounded integer steps/batch/seed,boolean fixture optin and finite time limit required')
    if (type(velocity_loss_weight) not in (int,float) or not math.isfinite(velocity_loss_weight)
            or not 0 <= velocity_loss_weight <= 1):
        raise ValueError('velocity loss weight must be finite numeric in0..1')
    train=_samples(train_dataset,allow_synthetic=allow_synthetic,allow_published_dataset=allow_published_dataset)
    partial_audit=any(not audit.get('paired_gate_passed',False) for audit in train_dataset.audits)
    if partial_audit and evaluation_protocol != 'reproduction_only':
        raise ValueError('temporal-only source audits allow reproduction_only, not held-out accuracy claims')
    if evaluation_protocol == 'reproduction_only':
        if validation_dataset is not None:
            raise ValueError('reproduction_only must not provide or imply held-out evaluation')
        validation=[]; a=_groups(train); b=None; subject_overlap=[]
        if a['splits'] != ['train'] or len(a['joint_definitions']) != 1:
            raise ValueError('reproduction still requires correctly declared training data')
    else:
        if validation_dataset is None:
            raise ValueError('held-out protocols require a distinct evaluation dataset')
        validation=_samples(validation_dataset,allow_synthetic=allow_synthetic,allow_published_dataset=allow_published_dataset)
        if any(not audit.get('paired_gate_passed',False) for audit in validation_dataset.audits):
            raise ValueError('held-out protocols require fully paired evaluation audits, not temporal-only sources')
        a,b,subject_overlap=_validate_partitions(train,validation,evaluation_protocol)
    torch.manual_seed(seed); np.random.seed(seed)
    selected=select_device(device)
    model=TinyRGBMotionModel(channels=channels).to(selected)
    offsets=infer_training_offsets(train).to(selected)
    mean_pose=_mean_pose(train)
    optimizer=torch.optim.Adam(model.parameters(),lr=.0025,weight_decay=1e-5)
    generator=torch.Generator().manual_seed(seed)
    synchronize(selected); started=time.perf_counter()
    initial_train=_evaluate(model,offsets,train,selected,batch_size)
    initial_validation=_evaluate(model,offsets,validation,selected,batch_size) if validation else None
    completed=0; gradient_seen=False; loss_history=[]
    for step in range(steps):
        if time.perf_counter()-started>=max_seconds: break
        model.train(); indices=torch.randint(len(train),(min(batch_size,len(train)),),generator=generator).tolist()
        rgb,target,mask,times=_stack(train,indices,selected)
        optimizer.zero_grad(); predicted=model(rgb,offsets)
        loss=_loss(predicted,target,mask,times,velocity_loss_weight)
        if not torch.isfinite(loss).item(): raise RuntimeError('nonfinite RGB loss')
        loss.backward()
        grads=[p.grad for p in model.parameters() if p.grad is not None]
        if not grads or any(not torch.isfinite(g).all().item() for g in grads):
            raise RuntimeError('missing/nonfinite learned gradients')
        gradient_seen |= any(g.abs().sum().item()>0 for g in grads)
        nn.utils.clip_grad_norm_(model.parameters(),5.)
        optimizer.step(); completed+=1
        if step==0 or (step+1)%50==0: loss_history.append({'step':step+1,'loss':float(loss.item())})
    final_train=_evaluate(model,offsets,train,selected,batch_size)
    final_validation=_evaluate(model,offsets,validation,selected,batch_size) if validation else None
    train_baseline=_evaluate(model,offsets,train,selected,batch_size,constant_pose=mean_pose)
    val_baseline=_evaluate(model,offsets,validation,selected,batch_size,constant_pose=mean_pose) if validation else None
    synchronize(selected)
    elapsed=time.perf_counter()-started
    output.mkdir(parents=True,exist_ok=False)
    metadata={'body_source':'training_labels_only_shared_reference_body','evaluation_protocol':evaluation_protocol,
              'train_groups':a,'evaluation_groups':b,'subject_overlap':subject_overlap,
              'root_source':'zero_root_relative_prediction_no_gt_root_input'}
    _save_checkpoint({'schema_version':CHECKPOINT_SCHEMA,'rig_schema':RIG_SCHEMA,'config':model.config,
                      'state_dict':{k:v.detach().cpu() for k,v in model.state_dict().items()},
                      'fixed_offsets_m':offsets.cpu(),'metadata':metadata},output/'checkpoint.pt')
    replay,replay_offsets,_=load_rgb_checkpoint(output/'checkpoint.pt',device=str(selected))
    with torch.no_grad():
        rgb,_,_,_=_stack(validation or train,[0],selected)
        actual_prediction=model(rgb,offsets)
        deviation=(actual_prediction-replay(rgb,replay_offsets)).abs().max().item()
        ablated=model(torch.zeros_like(rgb),offsets)
        rgb_sensitivity=(actual_prediction-ablated).norm(dim=-1).mean().item()
    if deviation>1e-5: raise RuntimeError('saved RGB checkpoint prediction replay differs')
    synthetic=any(s['synthetic_fixture'] for s in train+validation)
    sources={str(Path(__file__)):hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
             str(Path(__file__).with_name('structured_body.py')):hashlib.sha256(Path(__file__).with_name('structured_body.py').read_bytes()).hexdigest()}
    report={'schema_version':'motion-lab-rgb-training-report-v1','experiment_kind':'from_scratch_rgb_temporal_fk_baseline',
            'selected_device':str(selected),'parameter_count':sum(p.numel() for p in model.parameters()),
            'requested_steps':steps,'completed_steps':completed,'status':'completed' if completed==steps else 'time_limit',
            'elapsed_seconds':elapsed,'finite_nonzero_gradients_observed':gradient_seen,
            'initial_train':initial_train,'initial_validation':initial_validation,'final_train':final_train,
            'final_validation':final_validation,'train_baselines':{'train_mean_pose':train_baseline},
            'validation_baselines':{'train_mean_pose':val_baseline} if validation else {},
            'held_out_evaluation':bool(validation),
            'checkpoint_replay':{'passed':deviation<=1e-5,'max_abs_difference_m':deviation},
            'input_ablation':{'kind':'black_rgb_same_shape','mean_prediction_change_m':rgb_sensitivity,
                              'scope':'Input dependence diagnostic, not a pose accuracy score.'},
            'seed':seed,'model_config':model.config,'loss_history':loss_history,'data_protocol':metadata,
            'torch_version':str(torch.__version__),'optimizer':{'name':'Adam','learning_rate':.0025,'weight_decay':1e-5},
            'loss_weights':{'position_m_mse':1.,'velocity_m_per_s_mse':float(velocity_loss_weight)},
            'rgb_window_shape':list(train[0]['rgb'].shape),'batch_size':batch_size,
            'published_dataset_opt_in':allow_published_dataset,
            'training_data_scope':'published_temporal_only_diagnostic' if partial_audit else 'paired_consistency_audited',
            'geometric_alignment_verified':not partial_audit,
            'synthetic_fixture_used':synthetic,'real_video_quality_verified':False,
            'code_sha256':sources,'checkpoint_sha256':hashlib.sha256((output/'checkpoint.pt').read_bytes()).hexdigest(),
            'train_pairing_audits':train_dataset.audits,'validation_pairing_audits':validation_dataset.audits if validation else [],
            'memory':memory_usage(selected),
            'limitations':['Small bounded baseline, not established generalizable or commercial-quality motion capture.',
                          'Shared body lengths use training labels only; unseen subject proportions are not estimated.',
                          'Root-relative pose only: no global travel, camera estimation, feet contact or anatomical joint limits.',
                          'Head/neck display proxies excluded; twist is not determined by joint positions alone.',
                          'Spine chain and midpoint landmark labels may differ; output is a distinct rig schema.',
                          'Evaluation split metrics are not proof of broad real-world generalization.']}
    publish_json(report,output/'report.json')
    preview_sample=(validation or train)[0]
    publish_json({'schema_version':'motion-lab-rgb-prediction-preview-v1','units':'meters',
                  'coordinate_space':'root_relative_source_world_axes',
                  'capture_id':preview_sample['capture_id'],'timestamps_us':preview_sample['times'].tolist(),
                  'prediction_3d':actual_prediction[0].detach().cpu().tolist(),
                  'target_3d':preview_sample['target'].tolist(),'target_mask':preview_sample['mask'].tolist(),
                  'split':'evaluation' if validation else 'training_reproduction_only',
                  'scope':'Raw learned RGB network output, not same-target per-frame optimization.'},
                 output/'prediction-preview.json')
    return report


def main(argv=None):
    from .rgb_dataset import RGBPoseDataset
    parser=argparse.ArgumentParser(description=__doc__)
    inputs=parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument('--train',nargs='+')
    inputs.add_argument('--published-manifest')
    parser.add_argument('--validation',nargs='+')
    parser.add_argument('--output',required=True)
    parser.add_argument('--device',choices=('cpu','mps','cuda','auto'),default='cpu')
    parser.add_argument('--steps',type=int,default=500)
    parser.add_argument('--max-seconds',type=float,default=180)
    parser.add_argument('--image-side',type=int,default=64)
    parser.add_argument('--window-size',type=int,default=3)
    parser.add_argument('--batch-size',type=int,default=8)
    parser.add_argument('--channels',type=int,default=16)
    parser.add_argument('--velocity-loss-weight',type=float,default=.002)
    parser.add_argument('--allow-synthetic',action='store_true')
    parser.add_argument('--allow-published-dataset',action='store_true')
    parser.add_argument('--evaluation-protocol',choices=('person_independent','capture_independent','reproduction_only'),default='person_independent')
    args=parser.parse_args(argv)
    options={'window_size':args.window_size,'image_size':(args.image_side,args.image_side),'allow_synthetic':args.allow_synthetic}
    if args.published_manifest:
        from .public_rgb_data import PublicRGBDataset
        if args.validation:
            raise ValueError('published temporal-only manifest does not provide held-out validation')
        train=PublicRGBDataset(args.published_manifest,split='train',window_size=args.window_size,
                               image_size=(args.image_side,args.image_side),
                               allow_temporal_only=args.allow_published_dataset)
        validation=None
    else:
        train=RGBPoseDataset(args.train,split='train',**options)
        validation=RGBPoseDataset(args.validation,split='validation',**options) if args.validation else None
    report=train_rgb(train,validation,args.output,device=args.device,steps=args.steps,max_seconds=args.max_seconds,
                     batch_size=args.batch_size,channels=args.channels,allow_synthetic=args.allow_synthetic,
                     allow_published_dataset=args.allow_published_dataset,
                     velocity_loss_weight=args.velocity_loss_weight,
                     evaluation_protocol=args.evaluation_protocol)
    print(json.dumps(report,allow_nan=False,indent=2))


if __name__=='__main__': main()
