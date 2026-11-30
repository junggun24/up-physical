"""Bounded own 3D optimization, exact optimizer/RNG resume and VAL selection.

GT is confined to losses/statistics/scoring. Model calls receive only tracked
RGB, IMAGE2D/confidence/missing masks and relative dt. Final-test data is not a
training argument and is guarded by a separate frozen selection registry.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path
import time
import hashlib

import numpy as np
import torch

from .runtime import select_device,synchronize
from .tracked_motion_model import TrackedMotionModel,MODEL_SCHEMA,LEGACY_MODEL_SCHEMA
from .tracked_motion_data import BalancedWindowSampler,balanced_training_statistics,fit_planar_baseline,planar_predictions

CHECKPOINT_SCHEMA='motion-lab-tracked-hybrid-checkpoint-v1'
CORE=(1,2,3,4,5,6,7,8,11,12,13,14,15,16)
LOSS_WEIGHTS={'fk_position':1.,'direct_xyz_aux':.5,'velocity':.03}
OPTIMIZER={'lr':.0025,'weight_decay':1e-5}


def masked_training_loss(output,target,mask,relative_dt):
    prediction=output['joints_3d'];direct=output['direct_joints_3d']
    if (target.shape!=prediction.shape or direct.shape!=target.shape or mask.shape!=target.shape[:-1]
            or mask.dtype!=torch.bool or relative_dt.shape!=target.shape[:2]
            or not torch.isfinite(target).all().item() or not torch.isfinite(prediction).all().item()
            or not torch.isfinite(direct).all().item() or (relative_dt<=0).any().item()):
        raise ValueError('finite aligned training targets, masks, predictions and relative dt required')
    valid=mask[:,:,CORE]
    if not valid.any().item():raise ValueError('batch has no available source GT; it is not a successful optimizer step')
    difference=prediction[:,:,CORE]-target[:,:,CORE]
    position=difference[valid].square().mean()
    auxiliary=(direct[:,:,CORE]-target[:,:,CORE])[valid].square().mean()
    adjacent=valid[:,1:]&valid[:,:-1]
    velocity=(difference[:,1:]-difference[:,:-1])/relative_dt[:,1:,None,None]
    velocity_loss=velocity[adjacent].square().mean() if adjacent.any().item() else position*0
    total=position+.5*auxiliary+.03*velocity_loss
    return {'total':total,'fk_position_mse':position,'direct_xyz_aux_mse':auxiliary,'velocity_mse':velocity_loss}


def augment_training_inputs(inputs,generator):
    """Window-consistent photometric jitter, image-joint noise/drop; no geometry flip."""
    result={k:v.clone() for k,v in inputs.items()};rgb=result['rgb'];b=rgb.shape[0]
    if rgb.device.type!='cpu':raise ValueError('CPU generator augmentation precedes device transfer')
    brightness=(torch.rand(b,1,1,1,1,generator=generator)*2-1)*.1
    contrast=.8+torch.rand(b,1,1,1,1,generator=generator)*.4
    gains=.9+torch.rand(b,1,3,1,1,generator=generator)*.2
    mean=rgb.mean((1,3,4),keepdim=True)
    result['rgb']=((rgb-mean)*contrast+mean+brightness).mul(gains).clamp(0,1)
    # Cache coordinates are[-1,1]. Sigma.01 in[0,1] equals sigma.02 here.
    xy=result['image_xy']+torch.randn((b,1,33,2),generator=generator)*.02
    drop=torch.rand(b,1,33,generator=generator)<.1
    valid=result['valid_mask']&~drop
    result['valid_mask']=valid
    result['image_xy']=torch.where(valid[...,None],xy,torch.zeros_like(xy))
    result['confidence']=torch.where(valid,result['confidence'],torch.zeros_like(result['confidence']))
    return result


def _cpu_tree(value):
    if isinstance(value,torch.Tensor):return value.detach().cpu()
    if isinstance(value,np.ndarray):return torch.from_numpy(value.copy())
    if isinstance(value,np.generic):return value.item()
    if isinstance(value,dict):return {k:_cpu_tree(v) for k,v in value.items()}
    if isinstance(value,list):return [_cpu_tree(v) for v in value]
    if isinstance(value,tuple):return tuple(_cpu_tree(v) for v in value)
    return value


def save_training_checkpoint(path,model,optimizer,generator,*,step,metadata,statistics):
    path=Path(path)
    if path.exists():raise FileExistsError(path)
    device=model.fixed_offsets_m.device;synchronize(device)
    wire={'schema_version':CHECKPOINT_SCHEMA,'model_schema':MODEL_SCHEMA,'model_config':model.config,
        'state_dict':_cpu_tree(model.state_dict()),'fixed_offsets_m':model.fixed_offsets_m.detach().cpu(),
        'optimizer_state':_cpu_tree(optimizer.state_dict()),'optimizer_config':OPTIMIZER,
        'completed_steps':step,'device_type':device.type,'metadata':json.loads(json.dumps(metadata)),
        'statistics':_cpu_tree(statistics),'rng':{'torch_cpu':torch.get_rng_state(),
            'sampler_augmentation':generator.get_state(),
            'mps':torch.mps.get_rng_state().cpu() if device.type=='mps' else None}}
    with path.open('xb') as handle:torch.save(wire,handle)
    return wire


def load_training_checkpoint(path,*,device='cpu',resume=False):
    wire=torch.load(path,map_location='cpu',weights_only=True)
    if wire.get('schema_version')!=CHECKPOINT_SCHEMA or wire.get('model_schema') not in (MODEL_SCHEMA,LEGACY_MODEL_SCHEMA):
        raise ValueError('unsupported own tracked3D checkpoint')
    selected=select_device(device)
    if resume and wire['device_type']!=selected.type:raise ValueError('exact optimizer/RNG continuation requires the same device backend')
    if not torch.equal(wire['fixed_offsets_m'],wire['state_dict']['fixed_offsets_m']):
        raise ValueError('frozen checkpoint body reference differs from model buffer')
    config=dict(wire['model_config'])
    if wire['model_schema']==LEGACY_MODEL_SCHEMA:config.setdefault('temporal_dropout','pointwise')
    model=TrackedMotionModel(wire['fixed_offsets_m'],**config).to(selected)
    model.load_state_dict(wire['state_dict'],strict=True)
    optimizer=torch.optim.Adam(model.parameters(),**wire['optimizer_config']);optimizer.load_state_dict(wire['optimizer_state'])
    generator=torch.Generator()
    if resume:
        torch.set_rng_state(wire['rng']['torch_cpu']);generator.set_state(wire['rng']['sampler_augmentation'])
        if selected.type=='mps':torch.mps.set_rng_state(wire['rng']['mps'])
        model.train()
    else:model.eval()
    return model,optimizer,generator,wire


def select_validation_checkpoint(records):
    if not records:raise ValueError('validation checkpoint records required')
    feasible=[r for r in records if r['feasible']]
    chosen=min(feasible or records,key=lambda r:(r['macro_mpjpe_m'],r['step']))
    return copy.deepcopy(chosen)


def _json_value(value):
    if isinstance(value,torch.Tensor):return value.detach().cpu().tolist()
    if isinstance(value,np.ndarray):return value.tolist()
    if isinstance(value,np.generic):return value.item()
    if isinstance(value,dict):return {k:_json_value(v) for k,v in value.items()}
    if isinstance(value,(list,tuple)):return [_json_value(v) for v in value]
    return value


def _code_hashes():
    names=['tracked_motion_model.py','tracked_motion_data.py','tracked_motion_training.py',
           'tracked_motion_evaluation.py','person_tracking.py','structured_body.py','runtime.py',
           'mpi_inf_3dhp.py','rgb_dataset.py']
    if Path(__file__).with_name('person_tracking_temporal.py').exists():names.append('person_tracking_temporal.py')
    return {name:hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest() for name in names}


def validation_input_coverage(dataset):
    """Source-only preflight: more optimizer steps cannot repair absent tracking."""
    values=[]
    for i,s in enumerate(dataset.segments):
        valid=np.asarray(s['arrays']['frame_valid'],bool);context=np.zeros(len(valid),bool)
        for si,start,stop in dataset.windows:
            if si==i:context[start:stop]=True
        values.append({'segment_id':s['segment_id'],'subject_id':s.get('subject_id','unavailable'),
            'native_frames':len(valid),'tracking_present_frames':int(valid.sum()),
            'tracking_missing_frames':int((~valid).sum()),'eligible_context_frames':int(context.sum()),
            'emittable_current_frames':int((valid&context).sum()),
            'window_count':sum(si==i for si,_,_ in dataset.windows),
            'current_observed_context_coverage':float((valid&context).mean())})
    people={}
    for value in values:
        person=people.setdefault(value['subject_id'],{k:0 for k in ('native_frames','tracking_present_frames',
            'tracking_missing_frames','eligible_context_frames','emittable_current_frames','window_count')})
        for key in person:person[key]+=value[key]
    return {'clips':values,'macro_coverage':float(np.mean([v['current_observed_context_coverage'] for v in values])),
        'passes_all_clips':bool(values and all(v['current_observed_context_coverage']>=.9 for v in values)),
        'by_subject_counts':people,'uses_GT_or_model_predictions':False}


def train_tracked_model(train,validation,output_dir,*,device='mps',steps=6000,max_seconds=600,seed=17,
                        resume_from=None):
    """One fixed run; optional caller-approved exact-state continuation, no TEST argument."""
    from .tracked_motion_evaluation import evaluate_tracked_model
    if (train.split!='train' or validation.split!='validation'
            or train.manifest_sha256!=validation.manifest_sha256
            or type(steps) is not int or not 1<=steps<=6000
            or type(max_seconds) not in (int,float) or not 0<max_seconds<=600
            or seed!=17):raise ValueError('locked train/validation manifest and bounded protocol required')
    input_preflight=validation_input_coverage(validation)
    if not input_preflight['passes_all_clips']:
        raise ValueError('VAL RGB tracking/context coverage below.9; fix the input frontend before spending the training budget: '+json.dumps(input_preflight))
    output=Path(output_dir);output.mkdir(parents=True,exist_ok=False)
    selected=select_device(device);code=_code_hashes()
    if resume_from is None:
        torch.manual_seed(seed);generator=torch.Generator().manual_seed(seed)
        statistics=balanced_training_statistics(train.segments)
        planar=fit_planar_baseline(train.segments);statistics['planar_xy_matrix']=torch.tensor(planar.pop('xy_matrix'),dtype=torch.float64)
        statistics['planar_fit']=planar
        model=TrackedMotionModel(statistics['fixed_offsets_m']).to(selected)
        optimizer=torch.optim.Adam(model.parameters(),**OPTIMIZER);completed=0;history=[]
    else:
        model,optimizer,generator,wire=load_training_checkpoint(resume_from,device=device,resume=True)
        if (wire['metadata']['supervised_manifest_sha256']!=train.manifest_sha256
                or wire['metadata']['code_sha256']!=code):raise ValueError('continuation source/data/config differs from frozen checkpoint')
        statistics=wire['statistics'];completed=wire['completed_steps'];history=wire['metadata']['validation_records']
    initial_steps=completed;sampler=BalancedWindowSampler(train.segments,train.windows)
    (output/'train-statistics.json').write_text(json.dumps(_json_value(statistics),indent=2)+'\n')
    (output/'registry.json').write_text(json.dumps(train.registry,indent=2)+'\n')
    metadata={'supervised_manifest_path':str(train.manifest_path),'supervised_manifest_sha256':train.manifest_sha256,
        'code_sha256':code,'seed':seed,'batch_size':8,'window_size':9,'stride':4,
        'temporal_policy':'short_masked_missing_max3_hard_longloss_reacquire_source_time_reset_min5of9_currentmissingNULL',
        'loss_weights':LOSS_WEIGHTS,'optimizer':OPTIMIZER,'sampler':'equal_person_then_equal_usable_segment_then_equal_window',
        'loss_mask':'source_GT_valid_AND_current_RGB_frame_valid_with_eligible_context_no_GT_tracking_filter',
        'augmentation':{'brightness':[-.1,.1],'contrast':[.8,1.2],'channel_gain':[.9,1.1],
                        'same_transform_all9frames':True,'IMAGE_xy_sigma_in_minus1_plus1':.02,'joint_dropout':.1,
                        'IMAGE_noise_and_joint_dropout_shared_across_time':True,'geometry_flip':False},
        'temporal_stochastic_policy_version':'channel_locked_Dropout1d_and_window_shared_IMAGE_noise_dropout_v2',
        'external_frontend':'MediaPipe IMAGE x/y/confidence only; no z/world3D teacher',
        'final_test_used_for_selection':False,'resume_from':str(resume_from) if resume_from else None}
    synchronize(selected);started=time.perf_counter();loss_history=[];finite_gradients=False;skipped_empty=0
    initial_validation=evaluate_tracked_model(model,validation,statistics,device=selected)
    print(json.dumps({'stage':'initial_validation','macro_mpjpe_m':initial_validation['macro_mpjpe_m'],
                      'coverage':initial_validation['macro_prediction_frame_coverage'],'feasible':initial_validation['feasible']}),flush=True)

    def validate_and_save():
        report=evaluate_tracked_model(model,validation,statistics,device=selected)
        checkpoint=(output/f'step-{completed:07d}.pt').resolve()
        record={'step':completed,'macro_mpjpe_m':report['macro_mpjpe_m'],'feasible':report['feasible'],
                'macro_prediction_frame_coverage':report['macro_prediction_frame_coverage'],'checkpoint':str(checkpoint),
                'validation':report}
        history.append(record)
        save_training_checkpoint(checkpoint,model,optimizer,generator,step=completed,
            metadata={**metadata,'validation_records':history},statistics=statistics)
        (output/f'validation-{completed:07d}.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
        print(json.dumps({'stage':'validation','step':completed,'macro_mpjpe_m':report['macro_mpjpe_m'],
            'coverage':report['macro_prediction_frame_coverage'],'feasible':report['feasible'],
            'elapsed_seconds':time.perf_counter()-started}),flush=True)
        return record

    while (completed-initial_steps<steps and time.perf_counter()-started<max_seconds
           and not (output/'STOP_REQUESTED').exists()):
        indices=sampler.draw(8,generator);inputs,labels=train.batch(indices,device='cpu')
        inputs=augment_training_inputs(inputs,generator)
        loss_mask=labels['target_mask']&inputs['frame_valid'][...,None]
        if not loss_mask[:,:,CORE].any():skipped_empty+=1;continue
        inputs={k:v.to(selected) for k,v in inputs.items()};target=labels['target'].to(selected);loss_mask=loss_mask.to(selected)
        model.train();optimizer.zero_grad();prediction=model(**inputs)
        losses=masked_training_loss(prediction,target,loss_mask,inputs['relative_dt'])
        loss=losses['total']
        if not torch.isfinite(loss).item():raise RuntimeError('nonfinite own3D training objective')
        loss.backward();grads=[p.grad for p in model.parameters() if p.grad is not None]
        if not grads:raise RuntimeError('missing own3D gradients')
        # One aggregate norm catches nonfinite gradients without a per-parameter
        # GPU synchronization; the same norm performs the preregistered clipping.
        norm=torch.nn.utils.clip_grad_norm_(model.parameters(),5.,error_if_nonfinite=True)
        finite_gradients|=bool(norm.item()>0)
        optimizer.step();completed+=1
        if completed==initial_steps+1 or completed%100==0:
            point={'step':completed,'loss':float(loss.item()),'elapsed_seconds':time.perf_counter()-started}
            loss_history.append(point);print(json.dumps({'stage':'training',**point}),flush=True)
        if completed%1000==0:validate_and_save()
    if not history or history[-1]['step']!=completed:latest=validate_and_save()
    else:latest=history[-1]
    synchronize(selected);elapsed=time.perf_counter()-started
    chosen=select_validation_checkpoint(history)
    previous=history[-2] if len(history)>=2 else None
    improvement=((previous['macro_mpjpe_m']-latest['macro_mpjpe_m'])/previous['macro_mpjpe_m']
                 if previous is not None and previous['macro_mpjpe_m']>0 else None)
    continuation_eligible=(resume_from is None and not latest['feasible'] and previous is not None
        and improvement is not None and improvement>=.05 and latest['macro_prediction_frame_coverage']>=.9)
    report={'schema_version':'motion-lab-tracked-training-report-v1','device':str(selected),
        'requested_additional_steps':steps,'initial_steps':initial_steps,'completed_steps':completed,
        'completed_additional_steps':completed-initial_steps,'elapsed_seconds_including_regular_validation':elapsed,
        'max_seconds':max_seconds,'status':('interrupted_safe_step_boundary' if (output/'STOP_REQUESTED').exists()
                                          else 'completed' if completed-initial_steps==steps else 'time_limit'),
        'parameter_count':sum(p.numel() for p in model.parameters()),'initial_validation':initial_validation,
        'validation_records':history,'selected':chosen,'latest_checkpoint':latest['checkpoint'],
        'selection_rule':'best_macro_FK_error_among_feasible_VAL_checkpoints_else_lowest_diagnostic_only',
        'continuation_eligible':bool(continuation_eligible),'last_two_validation_relative_improvement':improvement,
        'continuation_already_used':resume_from is not None,'skipped_batches_with_no_available_observed_GT':skipped_empty,
        'finite_nonzero_gradients_observed':finite_gradients,'loss_history':loss_history,
        'metadata':metadata,'source_only_input_preflight':input_preflight,
        'source_only_TRAIN_tracking_context_counts':validation_input_coverage(train),
        'train_native_frames':sum(len(s['source_frame_indices']) for s in train.segments),
        'validation_native_frames':sum(len(s['source_frame_indices']) for s in validation.segments),
        'lazy_rgb_uint8_cache_bytes':train.rgb_cache_bytes,'train_window_count':len(train),
        'torch_version':str(torch.__version__),'final_test_evaluated':False,'commercial_use_allowed':False}
    (output/'report.json').write_text(json.dumps(_json_value(report),indent=2,allow_nan=False)+'\n')
    return report
