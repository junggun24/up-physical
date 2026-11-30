"""Unchanged3D gates plus coverage-honest paired/all-native diagnostics."""
from __future__ import annotations
import json
from pathlib import Path
import numpy as np
import torch
from .mpi_inf_3dhp import digest
from .tracked_motion_evaluation import evaluate_tracked_model,CORE


def all_native_pck150(prediction,emitted,target,gt_mask):
    p=np.asarray(prediction);y=np.asarray(target);emit=np.asarray(emitted,bool);mask=np.asarray(gt_mask,bool)
    if (p.ndim!=3 or p.shape[1:]!=(17,3) or y.shape!=p.shape or emit.shape!=(len(p),)
            or mask.shape!=p.shape[:2] or not np.isfinite(p[emit]).all() or not np.isfinite(y).all()):
        raise ValueError('aligned finite emitted poses and separately masked GT required')
    valid=mask[:,CORE];errors=np.linalg.norm(p[:,CORE]-y[:,CORE],axis=-1)
    correct=valid&emit[:,None]&(errors<=.150);count=int(valid.sum())
    return {'PCK_threshold_m':.150,'all_native_GT_joint_samples':count,
        'correct_joint_samples':int(correct.sum()),'PCK150_missing_predictions_fail':float(correct.sum()/count) if count else None,
        'denominator_uses_tracking_or_prediction_mask':False,'diagnostic_not_replacement_for_quality_gates':True}


def _motion_pairs(keep,times,*tracking_states):
    times=np.asarray(times)
    if (times.shape!=(len(keep),) or times.dtype.kind not in 'iu'
            or any(not 0<=int(t)<2**63 for t in times)
            or (np.diff(times.astype(np.int64))<=0).any()):
        raise ValueError('increasing original source clock required')
    dt=np.diff(times.astype(np.int64))/1e6
    pair=keep[1:]&keep[:-1]&(dt[:,None]<=1.5*np.median(dt))
    before=pair.copy()
    for states in tracking_states:
        state=np.asarray(states)
        if state.shape!=(len(keep),) or not np.isin(state,[0,1,2]).all():
            raise ValueError('aligned RGB-only tracking states required')
        pair&=(state[1:]!=2)[:,None]
    counts={'eligible_adjacent_joint_pairs_before_hard_reset':int(before.sum()),
        'eligible_adjacent_frame_edges_before_hard_reset':int(before.any(1).sum()),
        'hard_reset_excluded_joint_pairs':int((before&~pair).sum()),
        'hard_reset_excluded_frame_edges':int((before.any(1)&~pair.any(1)).sum())}
    return pair,dt,counts


def motion_metrics(prediction,emitted,target,gt_mask,times,tracking_state):
    """Original adjacent GT edges, excluding hard RGB identity/run resets."""
    keep=np.asarray(gt_mask,bool)[:,CORE]&np.asarray(emitted,bool)[:,None]
    pair,dt,counts=_motion_pairs(keep,times,tracking_state)
    pv=np.diff(np.asarray(prediction)[:,CORE],axis=0)/dt[:,None,None]
    tv=np.diff(np.asarray(target)[:,CORE],axis=0)/dt[:,None,None]
    prms=trms=vel=static=speed=None
    if pair.any():
        prms=float(np.sqrt(np.square(pv[pair]).sum(-1).mean()))
        trms=float(np.sqrt(np.square(tv[pair]).sum(-1).mean()))
        vel=float(np.linalg.norm(pv-tv,axis=-1)[pair].mean())
        static=float(np.linalg.norm(tv,axis=-1)[pair].mean())
        speed=prms/trms if trms>1e-6 else None
    return {'rms_speed_ratio':speed,'velocity_error_m_per_s':vel,'static_velocity_error_m_per_s':static,
        'prediction_rms_velocity_m_per_s':prms,'target_rms_velocity_m_per_s':trms,
        'velocity_joint_pair_samples':int(pair.sum()),'motion_edges_exclude_hard_reacquire_state2':True,**counts}


def paired_pose_comparison(old_prediction,old_emitted,new_prediction,new_emitted,target,gt_mask,*,times,
        old_tracking_state=None,new_tracking_state=None):
    old=np.asarray(old_prediction);new=np.asarray(new_prediction);target=np.asarray(target);mask=np.asarray(gt_mask,bool)
    oe=np.asarray(old_emitted,bool);ne=np.asarray(new_emitted,bool)
    opck=all_native_pck150(old,oe,target,mask);npck=all_native_pck150(new,ne,target,mask)
    times=np.asarray(times)
    if times.shape!=(len(target),) or times.dtype.kind not in 'iu' or (np.diff(times.astype(np.int64))<=0).any():
        raise ValueError('paired comparison requires identical increasing original source clocks')
    common=oe&ne;keep=common[:,None]&mask[:,CORE];old_only=oe&~ne;new_only=ne&~oe
    old_error=np.linalg.norm(old[:,CORE]-target[:,CORE],axis=-1);new_error=np.linalg.norm(new[:,CORE]-target[:,CORE],axis=-1)
    own_new=new_only[:,None]&mask[:,CORE];own_old=old_only[:,None]&mask[:,CORE]
    result={'native_frames':len(target),'old_emitted_frames':int(oe.sum()),'new_emitted_frames':int(ne.sum()),
        'common_emitted_frames':int(common.sum()),'union_emitted_frames':int((oe|ne).sum()),
        'old_only_emitted_frames':int(old_only.sum()),'new_only_emitted_frames':int(new_only.sum()),
        'neither_emitted_frames':int((~oe&~ne).sum()),
        'common_GT_joint_samples':int(keep.sum()),
        'old_common_MPJPE_m':float(old_error[keep].mean()) if keep.any() else None,
        'new_common_MPJPE_m':float(new_error[keep].mean()) if keep.any() else None,
        'new_only_GT_joint_samples':int(own_new.sum()),'new_only_MPJPE_m':float(new_error[own_new].mean()) if own_new.any() else None,
        'old_only_GT_joint_samples':int(own_old.sum()),'old_only_MPJPE_m':float(old_error[own_old].mean()) if own_old.any() else None,
        'old_all_native_PCK150':opck,'new_all_native_PCK150':npck,
        'GT_or_similarity_fitting_used':False,'comparison_scope':'two_frozen_FULL_pipelines_not_single_factor_causal'}
    xyz={};z={};velocity={};speed={};dt=np.diff(times.astype(np.int64))/1e6
    old_states=np.ones(len(target),np.int8) if old_tracking_state is None else old_tracking_state
    new_states=np.ones(len(target),np.int8) if new_tracking_state is None else new_tracking_state
    pairs,dt,counts=_motion_pairs(keep,times,old_states,new_states)
    tv=np.diff(target[:,CORE],axis=0)/dt[:,None,None]
    gt_rms=float(np.sqrt(np.square(tv[pairs]).sum(-1).mean())) if pairs.any() else None
    for name,pred in [('old',old),('new',new)]:
        difference=np.abs(pred[:,CORE]-target[:,CORE])
        xyz[name]=difference[keep].mean(0).tolist() if keep.any() else None
        z[name]=xyz[name][2] if xyz[name] is not None else None
        pv=np.diff(pred[:,CORE],axis=0)/dt[:,None,None]
        velocity[name]=float(np.linalg.norm(pv-tv,axis=-1)[pairs].mean()) if pairs.any() else None
        pred_rms=float(np.sqrt(np.square(pv[pairs]).sum(-1).mean())) if pairs.any() else None
        speed[name]=pred_rms/gt_rms if gt_rms is not None and gt_rms>1e-6 else None
    limbs={}
    for name,joints in [('arms',[11,12,13,14,15,16]),('legs',[1,2,3,4,5,6])]:
        valid=common[:,None]&mask[:,joints]
        limbs[name]={'GT_joint_samples':int(valid.sum())}
        for label,pred in [('old',old),('new',new)]:
            error=np.linalg.norm(pred[:,joints]-target[:,joints],axis=-1)
            limbs[name][label+'_MPJPE_m']=float(error[valid].mean()) if valid.any() else None
    result.update(common_xyz_MAE_m=xyz,common_z_MAE_m=z,common_velocity_joint_pairs=int(pairs.sum()),
        common_velocity_error_m_per_s=velocity,common_RMS_speed_ratio=speed,
        common_GT_RMS_speed_m_per_s=gt_rms,common_limbs=limbs,
        common_velocity_scope='identical_GT_valid_original_adjacent_edges_with_both_pipelines_emitted_no_gap_or_hard_reacquire_bridging')
    result.update({'common_'+key:value for key,value in counts.items()})
    return result


def evaluate_floor_model(model,dataset,statistics,*,device,batch_size=8,return_predictions=False):
    report,records=evaluate_tracked_model(model,dataset,statistics,device=device,batch_size=batch_size,return_predictions=True)
    for segment,record,clip in zip(dataset.segments,records,report['clips']):
        motion=motion_metrics(record['prediction'],record['emitted_mask'],segment['target'].numpy(),
            segment['target_mask'].numpy(),record['timestamps_us'],record['tracking_state'])
        clip.update(motion)
        speed=motion['rms_speed_ratio'];vel=motion['velocity_error_m_per_s'];static=motion['static_velocity_error_m_per_s']
        clip['checks']['rms_speed_at_least_half']=speed is not None and speed>=.5
        clip['checks']['velocity_at_most_90percent_static']=vel is not None and static is not None and vel<=.9*static
        clip['feasible']=bool(all(clip['checks'].values()))
        clip['all_native_PCK150']=all_native_pck150(record['prediction'],record['emitted_mask'],
            segment['target'].numpy(),segment['target_mask'].numpy())
    report['feasible']=bool(report['clips'] and all(c['feasible'] for c in report['clips']))
    report['all_native_PCK150_is_additive_diagnostic_not_quality_gate']=True
    return (report,records) if return_predictions else report


def save_floor_evaluation(model,dataset,statistics,output_dir,*,device,batch_size=8):
    out=Path(output_dir)
    if out.exists():raise FileExistsError('floor evaluation output already exists')
    if dataset.split=='test':
        path=Path(dataset.frozen_selection_path);lock=json.loads(path.read_text())
        if digest(lock['selected_checkpoint'])!=lock['selected_checkpoint_sha256']:raise ValueError('frozen selected weights changed')
        with (path.parent/'final-paired-test-consumed.json').open('x') as handle:
            handle.write(json.dumps({'schema_version':'motion-lab-floor-final-test-consumed-v1',
                'selection_lock_sha256':digest(path),'test_materialization_sha256':digest(dataset.test_registry_path),
                'supervised_manifest_sha256':dataset.manifest_sha256,'selected_weights_sha256':lock['selected_checkpoint_sha256'],
                'primary_evaluation_count':1,'test_based_tuning_allowed':False},indent=2)+'\n')
    report,records=evaluate_floor_model(model,dataset,statistics,device=device,batch_size=batch_size,return_predictions=True)
    out.mkdir(parents=True,exist_ok=False)
    for segment,record,score in zip(dataset.segments,records,report['clips']):
        folder=out/segment['segment_id'];folder.mkdir()
        np.savez_compressed(folder/'predictions.npz',prediction=record['prediction'],
            raw_network_prediction_diagnostic=record['raw_prediction'],direct_aux_diagnostic=record['direct_prediction'],
            prediction_valid_mask=record['emitted_mask'],context_available=record['context_available'],
            source_frame_indices=record['source_frame_indices'],timestamps_us=record['timestamps_us'],
            tracking_frame_valid=record['tracking_frame_valid'],tracking_state=record['tracking_state'],quality_flags=record['quality_flags'])
        (folder/'report.json').write_text(json.dumps(score,indent=2,allow_nan=False)+'\n')
    report.update(schema_version='motion-lab-floor-evaluation-report-v1',split=dataset.split,
        supervised_manifest_sha256=dataset.manifest_sha256,source_registry=dataset.registry,
        training_or_test_refit_used=False,missing_current_output='NULL_not_model_bias')
    (out/'report.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
    return report
