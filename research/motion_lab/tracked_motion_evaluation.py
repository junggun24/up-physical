"""Shared tracked-model inference and coverage-aware, true3D benchmark scoring."""
from __future__ import annotations

import numpy as np
import torch
import json
from pathlib import Path

from .tracked_motion_data import feature_window,tracking_window_spans,planar_predictions
from .structured_body import PARENTS

CORE=np.array([1,2,3,4,5,6,7,8,11,12,13,14,15,16])
GROUPS={'arms':np.array([11,12,13,14,15,16]),'legs':np.array([1,2,3,4,5,6])}


def infer_feature_segments(model,segments,*,device,batch_size=8):
    """Only six label-free feature fields enter NN; missing current output is null."""
    records=[];work=[]
    for si,segment in enumerate(segments):
        a=segment['arrays'];n=len(a['source_frame_indices'])
        cadence=float(np.median(np.diff(a['source_timestamps_us']))) if n>1 else 40000.
        spans=tracking_window_spans(a['source_frame_indices'],a['source_timestamps_us'],a['frame_valid'],
            a['tracking_state'],9,4,1.5*cadence)
        records.append({'raw_prediction':np.full((n,17,3),np.nan,np.float32),
            'direct_prediction':np.full((n,17,3),np.nan,np.float32),'central':np.full(n,-1,np.int16)})
        work.extend((si,start,stop) for start,stop in spans)
    model.eval()
    with torch.no_grad():
        for begin in range(0,len(work),batch_size):
            selected=work[begin:begin+batch_size]
            windows=[feature_window(segments[si]['arrays'],start,stop) for si,start,stop in selected]
            inputs={key:torch.stack([w[key] for w in windows]).to(device) for key in windows[0]}
            result=model(**inputs)
            pred=result['joints_3d'].detach().cpu().numpy();direct=result['direct_joints_3d'].detach().cpu().numpy()
            if not np.isfinite(pred).all() or not np.isfinite(direct).all():raise RuntimeError('nonfinite own3D output')
            for b,(si,start,stop) in enumerate(selected):
                record=records[si]
                for j,frame in enumerate(range(start,stop)):
                    central=min(j,stop-start-1-j)
                    if central>record['central'][frame]:
                        record['raw_prediction'][frame]=pred[b,j];record['direct_prediction'][frame]=direct[b,j]
                        record['central'][frame]=central
    for segment,record in zip(segments,records):
        a=segment['arrays'];context=record.pop('central')>=0
        emitted=context&a['frame_valid'];public=record['raw_prediction'].copy();public[~emitted]=np.nan
        record.update(prediction=public,emitted_mask=emitted,context_available=context,
            source_frame_indices=a['source_frame_indices'],timestamps_us=a['source_timestamps_us'],
            tracking_frame_valid=a['frame_valid'],tracking_state=a['tracking_state'],quality_flags=a['quality_flags'])
    return records


def score_tracked_segment(prediction,emitted,target,gt_mask,times,training_mean,planar,offsets,tracking_valid):
    pred=np.asarray(prediction,dtype=np.float64);target=np.asarray(target,dtype=np.float64)
    emitted=np.asarray(emitted,bool);gt_mask=np.asarray(gt_mask,bool);times=np.asarray(times)
    tracking_valid=np.asarray(tracking_valid,bool);planar=np.asarray(planar,dtype=np.float64)
    training_mean=np.asarray(training_mean,dtype=np.float64);offsets=np.asarray(offsets,dtype=np.float64)
    n=len(pred)
    if (not n or pred.shape!=(n,17,3) or target.shape!=pred.shape or gt_mask.shape!=(n,17)
            or emitted.shape!=(n,) or tracking_valid.shape!=(n,) or times.shape!=(n,)
            or times.dtype.kind not in 'iu' or any(not 0<=int(t)<2**63 for t in times)
            or planar.shape!=target.shape or training_mean.shape!=(17,3) or offsets.shape!=(17,3)):
        raise ValueError('aligned tracked predictions, GT masks and native frame axis required')
    times=times.astype(np.int64)
    if (np.diff(times)<=0).any():raise ValueError('native source timestamps must strictly increase')
    if (not np.isfinite(pred[emitted]).all() or not np.isfinite(target).all()
            or not np.isfinite(planar).all() or not np.isfinite(training_mean).all() or not np.isfinite(offsets).all()):
        raise ValueError('finite emitted predictions/source GT placeholders and frozen baselines required')
    static=np.broadcast_to(training_mean,target.shape)
    static_error=np.linalg.norm(static-target,axis=-1);planar_error=np.linalg.norm(planar-target,axis=-1)
    native_gt=gt_mask[:,CORE]
    valid=gt_mask&emitted[:,None];core_valid=valid[:,CORE]
    result={'native_frames':n,'tracking_frame_coverage':float(tracking_valid.mean()),
        'prediction_frame_coverage':float(emitted.mean()),'GT_root_relative_frame_coverage':float(gt_mask[:,0].mean()),
        'scored_emitted_frames':int((core_valid.any(1)).sum()),'scored_joint_samples':int(core_valid.sum()),
        'metric_scope':'conditional_on_image_only_emitted_predictions_with_separate_all_native_coverage',
        'all_native_GT_core_joint_samples':int(native_gt.sum()),
        'all_native_GT_training_mean_mpjpe_m':float(static_error[:,CORE][native_gt].mean()) if native_gt.any() else None,
        'all_native_GT_planar_mpjpe_m':float(planar_error[:,CORE][native_gt].mean()) if native_gt.any() else None,
        'all_native_baseline_scope':'all_native_GT_valid_core_joints_independent_of_prediction_or_tracking_coverage',
        'conditional_xyz_mae_m':None,'emitted_root_max_norm_m':float(np.linalg.norm(pred[emitted,0],axis=-1).max()) if emitted.any() else None,
        'GTmask_used_for_tracking_or_prediction_validity':False,'alignment':'root_relative_only_no_scale_rotation_PA_fit'}
    if not core_valid.any():
        result.update(mpjpe_m=None,feasible=False,checks={'coverage_at_least_90percent':False},limbs={},rms_speed_ratio=None)
        return result
    error=np.linalg.norm(pred-target,axis=-1)
    mpjpe=float(error[:,CORE][core_valid].mean());baseline=float(static_error[:,CORE][core_valid].mean())
    planar_mpjpe=float(planar_error[:,CORE][core_valid].mean())
    zerror=np.abs(pred[:,:,2]-target[:,:,2]);zero_z=np.abs(target[:,:,2])
    zmae=float(zerror[:,CORE][core_valid].mean());zero_mae=float(zero_z[:,CORE][core_valid].mean())
    dt=np.diff(times).astype(np.float64)/1e6
    pair=core_valid[1:]&core_valid[:-1]&(dt[:,None]>0)&(dt[:,None]<=1.5*np.median(dt))
    pv=np.diff(pred[:,CORE],axis=0)/dt[:,None,None];tv=np.diff(target[:,CORE],axis=0)/dt[:,None,None]
    motion=bool(pair.any());speed=None;vel=None;static_vel=None;prms=None;trms=None
    if motion:
        prms=float(np.sqrt(np.square(pv[pair]).sum(-1).mean()));trms=float(np.sqrt(np.square(tv[pair]).sum(-1).mean()))
        vel=float(np.linalg.norm(pv-tv,axis=-1)[pair].mean());static_vel=float(np.linalg.norm(tv,axis=-1)[pair].mean())
        speed=prms/trms if trms>1e-6 else None
    bone=max(float(np.max(np.abs(np.linalg.norm(pred[emitted,j]-pred[emitted,p],axis=-1)-np.linalg.norm(offsets[j]))))
             for j,p in enumerate(PARENTS[1:],1)) if emitted.any() else None
    checks={'coverage_at_least_90percent':result['prediction_frame_coverage']>=.9,
        'better_than_training_mean':mpjpe<baseline,'better_than_planar_3d':mpjpe<planar_mpjpe,
        'depth_better_than_zeroZ':zero_mae>1e-6 and zmae<=.9*zero_mae,
        'rms_speed_at_least_half':speed is not None and speed>=.5,
        'velocity_at_most_90percent_static':vel is not None and static_vel is not None and vel<=.9*static_vel,
        'fixed_bones':bone is not None and bone<=1e-5}
    limbs={}
    for name,indices in GROUPS.items():
        keep=valid[:,indices];e=float(error[:,indices][keep].mean()) if keep.any() else None
        b=float(static_error[:,indices][keep].mean()) if keep.any() else None
        limbs[name]={'mpjpe_m':e,'training_mean_mpjpe_m':b,'blocks':[]}
        checks[name+'_overall_10percent_better']=e is not None and b is not None and e<=.9*b
        for k,rows in enumerate(np.array_split(np.arange(n),3)):
            keep=valid[rows][:,indices];e=float(error[rows][:,indices][keep].mean()) if keep.any() else None
            b=float(static_error[rows][:,indices][keep].mean()) if keep.any() else None
            limbs[name]['blocks'].append({'native_relative_interval':[int(rows[0]),int(rows[-1])+1] if len(rows) else None,'mpjpe_m':e,'training_mean_mpjpe_m':b})
            checks[name+'_block'+str(k)+'_no_more_than_10percent_worse']=e is not None and b is not None and e<=1.1*b
    result.update(mpjpe_m=mpjpe,p95_joint_error_m=float(np.percentile(error[:,CORE][core_valid],95)),
        training_mean_mpjpe_m=baseline,planar_mpjpe_m=planar_mpjpe,z_mae_m=zmae,zero_depth_z_mae_m=zero_mae,
        conditional_xyz_mae_m=np.abs(pred-target)[:,CORE][core_valid].mean(0).tolist(),
        rms_speed_ratio=speed,velocity_error_m_per_s=vel,static_velocity_error_m_per_s=static_vel,
        prediction_rms_velocity_m_per_s=prms,target_rms_velocity_m_per_s=trms,
        velocity_joint_pair_samples=int(pair.sum()),fixed_bone_length_max_error_m=bone,
        checks=checks,limbs=limbs,feasible=bool(all(checks.values())))
    return result


def evaluate_tracked_model(model,dataset,statistics,*,device,batch_size=8,return_predictions=False):
    records=infer_feature_segments(model,dataset.segments,device=device,batch_size=batch_size)
    mean=statistics['mean_pose'].detach().cpu().numpy() if isinstance(statistics['mean_pose'],torch.Tensor) else statistics['mean_pose']
    offsets=model.fixed_offsets_m.detach().cpu().numpy()
    matrix=statistics['planar_xy_matrix'].detach().cpu().numpy() if isinstance(statistics['planar_xy_matrix'],torch.Tensor) else statistics['planar_xy_matrix']
    clips=[]
    for s,r in zip(dataset.segments,records):
        planar=planar_predictions(s,matrix,mean)
        score=score_tracked_segment(r['prediction'],r['emitted_mask'],s['target'].numpy(),s['target_mask'].numpy(),
            s['times'],mean,planar,offsets,s['arrays']['frame_valid'])
        score.update(segment_id=s['segment_id'],subject_id=s['subject_id'],capture_id=s['capture_id'],split=s['split'])
        clips.append(score)
    errors=[c['mpjpe_m'] for c in clips if c['mpjpe_m'] is not None]
    report={'clips':clips,'macro_mpjpe_m':float(np.mean(errors)) if len(errors)==len(clips) else 1e9,
        'feasible':bool(clips and all(c['feasible'] for c in clips)),
        'macro_prediction_frame_coverage':float(np.mean([c['prediction_frame_coverage'] for c in clips])),
        'statistics_source':'unique_TRAIN_frames_person_segment_balanced_frozen_body_mean_and_planar',
        'test_refit_or_PA_alignment':False}
    return (report,records) if return_predictions else report


def save_evaluation_artifacts(model,dataset,statistics,output_dir,*,device,batch_size=8):
    """One primary FINAL evaluation after lock; arrays keep nulls and coverage."""
    from .mpi_inf_3dhp import digest
    out=Path(output_dir)
    if out.exists():raise FileExistsError('evaluation output already exists')
    if dataset.split=='test':
        lock_path=Path(dataset.frozen_selection_path);lock=json.loads(lock_path.read_text())
        if digest(lock['selected_checkpoint'])!=lock['selected_checkpoint_sha256']:
            raise ValueError('selected checkpoint changed before final test')
        marker=lock_path.parent/'final-test-consumed.json'
        with marker.open('x') as handle:
            handle.write(json.dumps({'schema_version':'motion-lab-final-test-consumed-v1',
                'checkpoint_sha256':lock['selected_checkpoint_sha256'],'selection_lock_sha256':digest(lock_path),
                'supervised_manifest_sha256':dataset.manifest_sha256,'primary_final_evaluation_count':1,
                'test_subjects':dataset.registry['subjects']['test'],'output_dir':str(out.resolve()),
                'model_tuning_after_this_evaluation_allowed':False},indent=2)+'\n')
    report,records=evaluate_tracked_model(model,dataset,statistics,device=device,batch_size=batch_size,return_predictions=True)
    out.mkdir(parents=True,exist_ok=False)
    for segment,record in zip(dataset.segments,records):
        folder=out/segment['segment_id'];folder.mkdir()
        np.savez_compressed(folder/'predictions.npz',prediction=record['prediction'],
            raw_network_prediction_diagnostic=record['raw_prediction'],direct_aux_diagnostic=record['direct_prediction'],
            prediction_valid_mask=record['emitted_mask'],context_available=record['context_available'],
            source_frame_indices=record['source_frame_indices'],timestamps_us=record['timestamps_us'],
            tracking_frame_valid=record['tracking_frame_valid'],tracking_state=record['tracking_state'],
            quality_flags=record['quality_flags'])
        score=next(c for c in report['clips'] if c['segment_id']==segment['segment_id'])
        (folder/'report.json').write_text(json.dumps(score,indent=2,allow_nan=False)+'\n')
    report.update(schema_version='motion-lab-tracked-evaluation-report-v1',split=dataset.split,
        supervised_manifest_sha256=dataset.manifest_sha256,source_registry=dataset.registry,
        training_or_test_refit_used=False,current_missing_output='NULL; raw unobserved arrays are diagnostic only')
    (out/'report.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
    return report
