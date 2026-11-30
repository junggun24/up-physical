"""Frozen E2 RGB-only evaluation; no training, ROI/body fitting or PA alignment.

Same-capture new times and independent subjects are distinct protocols. Source
projection/visibility checks use labels only for auditing and scoring. The
inference function receives native RGB and the frozen predictor, never targets.
"""
from __future__ import annotations

from collections import deque
import json
from pathlib import Path
import re

import av
import cv2
import numpy as np
import torch
from scipy.io import loadmat

from .mpi_inf_3dhp import digest,load_annotations,read_calibration,project_camera,map_body28,DIRECT,EDGES

CORE=np.array([1,2,3,4,5,6,7,8,11,12,13,14,15,16])
GROUPS={'arms':np.array([11,12,13,14,15,16]),'legs':np.array([1,2,3,4,5,6])}


def _frame_ids(values,minimum=1):
    a=np.asarray(list(values))
    if (a.ndim!=1 or a.dtype.kind not in 'iu' or not minimum<=len(a)<=480
            or any(not 0<=int(x)<1000 for x in a)):
        raise ValueError('bounded integer source frame IDs required')
    a=a.astype(np.int64)
    if len(a)>1 and not (np.diff(a)==1).all():raise ValueError('consecutive increasing source frames required')
    return a


def load_selected_annotations(path,camera_id,frame_indices):
    """Validate every selected row without excluding invalid selected samples.

    Some other clips in a full sequence have zero depth. Those unselected rows
    do not change a predeclared valid interval; no target/frame is repaired.
    """
    ids=_frame_ids(frame_indices)
    wire=loadmat(path,variable_names=['cameras','frames','annot3','annot2'])
    cameras=np.asarray(wire['cameras']).reshape(-1);frames=np.asarray(wire['frames']).reshape(-1)
    if (cameras.dtype.kind not in 'iu' or frames.dtype.kind not in 'iu' or not len(frames)
            or frames[0]!=0 or (np.diff(frames.astype(np.int64))<=0).any()
            or len(set(cameras.tolist()))!=len(cameras)):
        raise ValueError('official camera/frame correspondence invalid')
    cell=np.flatnonzero(cameras==camera_id);rows=np.searchsorted(frames,ids)
    if len(cell)!=1 or (rows>=len(frames)).any() or not np.array_equal(frames[rows],ids):
        raise ValueError('selected camera/frame annotation missing')
    arrays=[]
    for name,dim in [('annot3',3),('annot2',2)]:
        cells=wire[name]
        if cells.dtype!=object or cells.size!=len(cameras):raise ValueError('invalid annotation cells')
        all_rows=np.asarray(cells.flat[int(cell[0])],dtype=np.float64)
        if all_rows.shape!=(len(frames),28*dim):raise ValueError('annotation frame shape invalid')
        selected=all_rows[rows].reshape(len(ids),28,dim)
        if not np.isfinite(selected).all():raise ValueError('nonfinite selected source label')
        arrays.append(selected)
    if (arrays[0][...,2]<=0).any():raise ValueError('selected source label has nonpositive camera depth')
    return {'frame_indices':ids,'camera_points_m':arrays[0]/1000.,'source_xy_px':arrays[1],
            'source_total_frame_count':len(frames),'annotation_row_indices':rows}


def validate_partition(capture,subject,frame_indices,source_hashes,training_hashes,protocol):
    ids=_frame_ids(frame_indices)
    if (not re.fullmatch(r'S[1-8]-Seq[12]',capture) or capture.split('-')[0]!=subject
            or any(set(x)!={'video','annotation'} for x in (source_hashes,training_hashes))
            or any(not isinstance(h,str) or not re.fullmatch('[0-9a-f]{64}',h)
                   for x in (source_hashes,training_hashes) for h in x.values())):
        raise ValueError('explicit official capture/subject identities and source hashes required')
    same=capture=='S1-Seq1'
    if protocol=='same_capture_temporal_holdout':
        if not same or subject!='S1' or source_hashes!=training_hashes:
            raise ValueError('same-capture holdout must match original training source identity')
        if set(ids.tolist())&set(range(200,440)):
            raise ValueError('evaluation overlaps optimized frames or ROI/source-reviewed frames200..439')
    elif protocol=='independent_subject_and_capture':
        if same or subject=='S1' or any(source_hashes[k]==training_hashes[k] for k in source_hashes):
            raise ValueError('independent protocol overlaps training person/capture/source')
    else:raise ValueError('explicit temporal or subject/capture held-out protocol required')
    return {'protocol':protocol,'capture':capture,'subject':subject,
            'person_independent':not same and subject!='S1','capture_independent':not same,
            'optimized_source_frame_overlap':False,'ROI_design_frame_overlap':False,
            'source_identity_verified':True}


def verify_frozen_files(paths,expected=None):
    observed={str(Path(p).resolve()):digest(p) for p in paths}
    if expected is not None and observed!=expected:raise ValueError('frozen model/preprocessing/source files changed')
    return observed


def projection_roi_coverage(xy,frame_indices,roi_xyxy):
    xy=np.asarray(xy);ids=_frame_ids(frame_indices)
    if xy.ndim!=3 or xy.shape[0]!=len(ids) or xy.shape[-1]!=2 or not np.isfinite(xy).all():
        raise ValueError('finite source-projected XY per original frame required')
    x0,y0,x1,y1=roi_xyxy
    inside=((xy[...,0]>=x0)&(xy[...,0]<x1)&(xy[...,1]>=y0)&(xy[...,1]<y1))
    return {'joint_visibility_fraction':float(inside.mean()),'all_direct_joints_inside':bool(inside.all()),
        'any_joint_outside_frame_indices':ids[~inside.all(1)].tolist(),'source_frame_count':len(ids)}


def infer_video_windows(video_path,frame_indices,predictor,*,fps):
    """Streaming native RGB-only 5-frame calls; keeps ordinal and raw PTS apart."""
    ids=_frame_ids(frame_indices,5)
    if type(fps) is not int or not 1<=fps<=120:raise ValueError('documented integer source FPS required')
    config=predictor.preprocessing
    if config['window_size']!=5:raise ValueError('frozen model requires five frames')
    windows=[ids[s:s+5].tolist() for s in range(0,len(ids)-4,2)]
    by_end={x[-1]:x for x in windows};records={};ring=deque(maxlen=5);reports=[]
    raw_pts=[];bases=[];raw_times=[];selected=set(ids.tolist());decoded=0
    with av.open(str(video_path)) as video:
        stream=video.streams.video[0]
        if stream.average_rate!=fps or [stream.width,stream.height]!=config['native_size']:
            raise ValueError('native video rate/size differ from frozen inference contract')
        for index,frame in enumerate(video.decode(video=0)):
            decoded+=1
            if frame.pts is None or frame.time_base is None:raise ValueError('raw decoded PTS required')
            if index in selected:
                ring.append(frame.to_ndarray(format='rgb24'))
                raw_pts.append(int(frame.pts));bases.append([frame.time_base.numerator,frame.time_base.denominator])
                raw_times.append(float(frame.pts*frame.time_base))
                if index in by_end:
                    # Only native RGB enters the bound model API: no labels,
                    # timestamps, camera parameters, person ID or body lengths.
                    result=predictor.predict_native_rgb_with_quality(np.stack(ring))
                    pred=result['prediction_3d'].detach().cpu().numpy()
                    if pred.shape!=(5,17,3) or not np.isfinite(pred).all() or np.abs(pred[:,0]).max()>1e-5:
                        raise ValueError('finite root-relative model output required')
                    fids=by_end[index];reports.append({'source_frame_indices':fids,'rgb_quality':result['rgb_quality']})
                    for t,fid in enumerate(fids):
                        central=min(t,4-t)
                        if fid not in records or central>records[fid]['central']:
                            records[fid]={'central':central,'prediction':pred[t].copy()}
            if index>=int(ids[-1]):break
    if len(raw_pts)!=len(ids):raise ValueError('selected frame missing from actual decoded prefix')
    inferred=sorted(records)
    return {'prediction':np.stack([records[i]['prediction'] for i in inferred]),
        'source_frame_indices':np.array(inferred,np.int64),
        'nominal_timestamps_us':np.rint(np.array(inferred)*1e6/fps).astype(np.int64),
        'unpredicted_selected_frame_indices':sorted(selected-set(inferred)),
        'decoded_prefix_frames':decoded,'raw_selected_pts':raw_pts,'raw_selected_time_bases':bases,
        'raw_selected_pts_nonmonotonic_count':sum(b<=a for a,b in zip(raw_times,raw_times[1:])),
        'window_quality_reports':reports,'window_count':len(windows),
        'window_policy':'five_consecutive_source_frames_stride2_most_central_context_stable_ties',
        'clock_basis':'official_zero_based_frame_ordinal_divided_by_documented_FPS_raw_PTS_retained_unsorted'}


def score_against_training_mean(prediction,target,training_mean,*,fps):
    pred=np.asarray(prediction,dtype=np.float64);gt=np.asarray(target,dtype=np.float64)
    mean=np.asarray(training_mean,dtype=np.float64)
    if (pred.ndim!=3 or pred.shape[1:]!=(17,3) or len(pred)<3 or gt.shape!=pred.shape
            or mean.shape!=(17,3) or not all(np.isfinite(x).all() for x in (pred,gt,mean))
            or max(np.abs(pred[:,0]).max(),np.abs(gt[:,0]).max(),np.abs(mean[0]).max())>1e-5
            or type(fps) is not int or not 1<=fps<=120):
        raise ValueError('finite root-relative predictions/targets and frozen training mean required')
    error=np.linalg.norm(pred-gt,axis=-1);baseline=np.linalg.norm(mean[None]-gt,axis=-1)
    pv=np.diff(pred[:,CORE],axis=0)*fps;tv=np.diff(gt[:,CORE],axis=0)*fps
    prms=float(np.sqrt(np.square(pv).sum(-1).mean()));trms=float(np.sqrt(np.square(tv).sum(-1).mean()))
    vel=float(np.linalg.norm(pv-tv,axis=-1).mean());static_vel=float(np.linalg.norm(tv,axis=-1).mean())
    mpjpe=float(error[:,CORE].mean());static_error=float(baseline[:,CORE].mean())
    motion_informative=trms>1e-6
    ratio=prms/trms if motion_informative else None
    aggregate={'beat_frozen_training_mean':mpjpe<static_error,
        'rms_speed_at_least_half':ratio is not None and ratio>=.5,
        'velocity_error_at_most_90percent_static':vel<=.9*static_vel and motion_informative}
    groups={};checks={}
    for name,indices in GROUPS.items():
        e=float(error[:,indices].mean());b=float(baseline[:,indices].mean())
        groups[name]={'mpjpe_m':e,'frozen_training_mean_mpjpe_m':b,'blocks':[]}
        checks[name+'_overall_at_least_10percent_better']=b>1e-9 and e<=.9*b
        for block,rows in enumerate(np.array_split(np.arange(len(pred)),3)):
            be=float(error[rows][:,indices].mean());bb=float(baseline[rows][:,indices].mean())
            groups[name]['blocks'].append({'relative_frame_interval':[int(rows[0]),int(rows[-1])+1],
                'mpjpe_m':be,'frozen_training_mean_mpjpe_m':bb})
            checks[name+'_block'+str(block)+'_no_more_than_10percent_worse']=bb>1e-9 and be<=1.1*bb
    return {'mpjpe_m':mpjpe,'p95_joint_error_m':float(np.percentile(error[:,CORE],95)),
        'frozen_training_mean_mpjpe_m':static_error,
        'static_baseline_source':'frozen_training_frames200_to438_only',
        'prediction_rms_velocity_m_per_s':prms,'target_rms_velocity_m_per_s':trms,
        'motion_signal_identifiable':motion_informative,'motion_informative_threshold_m_per_s':1e-6,
        'rms_speed_ratio':ratio,'velocity_error_m_per_s':vel,
        'static_velocity_error_m_per_s':static_vel,'aggregate_checks':aggregate,
        'limb_groups':groups,'limb_checks':checks,
        'acceptance_passed':bool(all(aggregate.values()) and all(checks.values())),
        'alignment':'root_relative_only_no_rotation_scale_or_PA_fit',
        'test_mean_or_test_body_fit_used':False}


def _frozen_contract(model_dir,protocol_dir):
    model=Path(model_dir).resolve();protocol=Path(protocol_dir).resolve()
    wire=json.loads((protocol/'frozen-protocol.json').read_text())
    if model!=Path(wire['frozen_model_dir']).resolve():raise ValueError('selected frozen E2 model required')
    files=[]
    for name,sha in wire['frozen_model_files_sha256'].items():
        p=model/name
        if digest(p)!=sha:raise ValueError('frozen E2 asset changed: '+name)
        files.append(p)
    for name,sha in wire['frozen_module_sha256'].items():
        p=Path(__file__).parent/name
        if digest(p)!=sha:raise ValueError('frozen E2 module changed: '+name)
        files.append(p)
    baseline=protocol/'frozen-training-mean.npz'
    if digest(baseline)!=wire['baseline_npz_sha256']:raise ValueError('frozen training baseline changed')
    files.extend([baseline,protocol/'frozen-protocol.json'])
    return model,protocol,wire,verify_frozen_files(files)


def _training_hashes(model):
    audit=json.loads((model/'report.json').read_text())['train_pairing_audits'][0]['source_sha256']
    result={}
    for key,name in [('video','video_0.avi'),('annotation','annot.mat')]:
        matches=[value for path,value in audit.items() if Path(path).name==name]
        if len(matches)!=1:raise ValueError('training source identities missing')
        result[key]=matches[0]
    return result


def audit_source_case(case,*,model_dir,protocol_dir,output_dir):
    """Before inference: source provenance, frame correspondence and fixed ROI QA."""
    model,protocol,wire,frozen=_frozen_contract(model_dir,protocol_dir)
    selected=_frame_ids(range(case['frame_start'],case['frame_stop']),5)
    planned=[p for p in wire['planned_clips'] if p['capture']==case['capture']]
    if (len(planned)!=1 or planned[0]['subject']!=case['subject']
            or planned[0]['protocol']!=case['protocol']
            or planned[0]['selected_frames']!=[case['frame_start'],case['frame_stop']]
            or case['fps']!=25):raise ValueError('case differs from preregistered unseen protocol')
    source=Path(case['source_dir']).resolve();video_path=source/'video_0.avi'
    paths=[video_path,source/'annot.mat',source/'camera.calibration']
    hashes=verify_frozen_files(paths);source_ids={'video':digest(video_path),'annotation':digest(source/'annot.mat')}
    partition=validate_partition(case['capture'],case['subject'],selected,source_ids,_training_hashes(model),case['protocol'])
    labels=load_selected_annotations(source/'annot.mat',0,selected);calib=read_calibration(source/'camera.calibration',0)
    rows=np.searchsorted(labels['frame_indices'],selected)
    if ((rows>=len(labels['frame_indices'])).any()
            or not np.array_equal(labels['frame_indices'][rows],selected)):
        raise ValueError('selected official annotation frame missing')
    points=labels['camera_points_m'][rows];xy=labels['source_xy_px'][rows]
    projected=project_camera(points,calib['K']);errors=np.linalg.norm(projected-xy,axis=-1)
    if np.median(errors)>.1 or np.percentile(errors,95)>2 or errors.max()>3:
        raise ValueError('source calibration projection inconsistent with published annotations')
    crop=json.loads((model/'native-crop.json').read_text());x0,y0,x1,y1=crop['roi_xyxy']
    direct=np.array(list(DIRECT.values()));landmarks=projected[:,direct]
    inside=((landmarks[...,0]>=x0)&(landmarks[...,0]<x1)&(landmarks[...,1]>=y0)&(landmarks[...,1]<y1))
    full=((landmarks[...,0]>=0)&(landmarks[...,0]<calib['image_size'][0])&
          (landmarks[...,1]>=0)&(landmarks[...,1]<calib['image_size'][1]))
    review_ids=set(selected[np.linspace(0,len(selected)-1,6).astype(int)].tolist())
    panels=[];decoded=0;raw_times=[];raw_first=[]
    with av.open(str(video_path)) as container:
        stream=container.streams.video[0]
        if (stream.average_rate!=case['fps'] or [stream.width,stream.height]!=crop['native_size']
                or tuple(crop['native_size'])!=calib['image_size']
                or stream.frames!=case['expected_source_frames']
                or labels['source_total_frame_count']!=case['expected_source_frames']):
            raise ValueError('official capture rate/count/calibration/native RGB disagree')
        declared=int(stream.frames)
        for index,frame in enumerate(container.decode(video=0)):
            decoded+=1
            if frame.pts is None or frame.time_base is None:raise ValueError('raw source PTS missing')
            time=float(frame.pts*frame.time_base);raw_times.append(time)
            if len(raw_first)<12:raw_first.append({'decoded_index':index,'pts':int(frame.pts),
                'time_base':[frame.time_base.numerator,frame.time_base.denominator]})
            if index in review_ids:
                rgb=frame.to_ndarray(format='rgb24');small=cv2.resize(rgb,(320,320));scale=320/stream.width
                cv2.rectangle(small,(round(x0*scale),round(y0*scale)),(round(x1*scale),round(y1*scale)),(255,70,30),2)
                row=int(np.searchsorted(selected,index))
                for a,b in EDGES:
                    if a in DIRECT and b in DIRECT:
                        aa=projected[row,DIRECT[a]]*scale;bb=projected[row,DIRECT[b]]*scale
                        cv2.line(small,tuple(np.rint(aa).astype(int)),tuple(np.rint(bb).astype(int)),(40,255,30),2)
                raw_crop=cv2.resize(rgb[y0:y1,x0:x1],(320,320))
                panel=np.concatenate([small,raw_crop],axis=1)
                cv2.rectangle(panel,(0,0),(640,23),(245,245,245),-1)
                cv2.putText(panel,case['capture']+f' frame{index}: source projection | frozen RGB ROI',
                            (4,16),cv2.FONT_HERSHEY_SIMPLEX,.41,(20,20,20),1)
                panels.append(panel)
            if index>=selected[-1]:break
    if decoded<=selected[-1]:raise ValueError('selected source frame missing in actual decoded prefix')
    verify_frozen_files(paths,hashes);verify_frozen_files(frozen.keys(),frozen)
    out=Path(output_dir);out.mkdir(parents=True,exist_ok=False)
    cv2.imwrite(str(out/'raw-source-frozen-roi.jpg'),cv2.cvtColor(np.concatenate([
        np.concatenate(panels[:3],axis=1),np.concatenate(panels[3:],axis=1)],axis=0),cv2.COLOR_RGB2BGR))
    value={'schema_version':'motion-lab-unseen-source-audit-v1','case':case,'source_dir':str(source),
        'model_dir':str(model),'protocol_dir':str(protocol),'partition':partition,
        'source_sha256':hashes,'frozen_assets_sha256':frozen,
        'source_fps':case['fps'],'expected_source_frames':case['expected_source_frames'],
        'declared_video_frames':declared,'decoded_prefix_frames':decoded,'full_video_tail_validated':False,
        'camera_id':0,'annotation_array':'annot3_camera_space_mm_not_univ_annot3',
        'projection_consistency_px':{'median':float(np.median(errors)),'p95':float(np.percentile(errors,95)),'max':float(errors.max())},
        'source_camera_projection_passed':True,'raw_pts_first12':raw_first,
        'raw_prefix_pts_nonmonotonic_count':sum(b<=a for a,b in zip(raw_times,raw_times[1:])),
        'clock_basis':'official_zero_based_frame_ordinal_25Hz_nominal_raw_PTS_unsorted',
        'frozen_roi_xyxy':crop['roi_xyxy'],'source_direct_joint_count':len(direct),
        'GT_projection_roi_visibility_fraction':float(inside.mean()),
        'GT_projection_full_image_visibility_fraction':float(full.mean()),
        'GT_projection_any_direct_joint_outside_roi_frame_ids':selected[~inside.all(1)].tolist(),
        'GT_projection_full_roi_coverage_passed':bool(inside.all()),
        'visibility_is_label_only_audit_not_predictor_input':True,
        'label_origin':'multi_camera_markerless_reconstructed_benchmark_ground_truth',
        'paired_gate_passed':False,'manual_landmark_gate_passed':False,
        'source_projection_is_independent_2d_measurement':False,
        'new_training_or_ROI_or_body_or_camera_fit':False}
    (out/'source-audit.json').write_text(json.dumps(value,indent=2,allow_nan=False)+'\n')
    return value


def evaluate_audited_case(audit_dir,*,source_review_approved=False):
    """After actual source review, infer the frozen model and score without fit."""
    if source_review_approved is not True:raise ValueError('actual source RGB review is required before frozen inference')
    out=Path(audit_dir);audit=json.loads((out/'source-audit.json').read_text());case=audit['case']
    if (out/'predictions.npz').exists():raise FileExistsError('unseen evaluation already exists')
    frozen=audit['frozen_assets_sha256'];sources=audit['source_sha256']
    verify_frozen_files(frozen.keys(),frozen);verify_frozen_files(sources.keys(),sources)
    model,protocol,wire,_=_frozen_contract(audit['model_dir'],audit['protocol_dir'])
    from .rgb_quality import load_rgb_quality_bundle
    from .structured_body import PARENTS
    predictor=load_rgb_quality_bundle(model,device='cpu')
    selected=range(case['frame_start'],case['frame_stop'])
    # This call cannot receive GT arrays; labels are loaded for scoring only
    # after all RGB-only predictions have been produced.
    result=infer_video_windows(Path(audit['source_dir'])/'video_0.avi',selected,predictor,fps=case['fps'])
    ids=result['source_frame_indices'];pred=result['prediction']
    labels=load_selected_annotations(Path(audit['source_dir'])/'annot.mat',0,ids)
    rows=np.searchsorted(labels['frame_indices'],ids)
    target,_=map_body28(labels['camera_points_m'][rows]);target-=target[:,:1]
    crop=json.loads((model/'native-crop.json').read_text())
    camera=read_calibration(Path(audit['source_dir'])/'camera.calibration',0)
    projected=project_camera(labels['camera_points_m'][rows],camera['K'])
    coverage=projection_roi_coverage(projected[:,list(DIRECT.values())],ids,crop['roi_xyxy'])
    with np.load(protocol/'frozen-training-mean.npz',allow_pickle=False) as baseline:mean=baseline['mean_pose']
    score=score_against_training_mean(pred,target,mean,fps=case['fps'])
    checkpoint=torch.load(model/'checkpoint.pt',map_location='cpu',weights_only=True)
    offsets=checkpoint['fixed_offsets_m'].numpy()
    bone_error=max(float(np.max(np.abs(np.linalg.norm(pred[:,j]-pred[:,p],axis=-1)-np.linalg.norm(offsets[j]))))
                   for j,p in enumerate(PARENTS[1:],1))
    if bone_error>1e-5:raise ValueError('prediction does not preserve frozen E2 body lengths')
    score.update({'schema_version':'motion-lab-frozen-rgb-unseen-score-v1','case':case,
        'partition':audit['partition'],'unique_source_frames':len(ids),
        'scored_source_frame_interval_half_open':[int(ids[0]),int(ids[-1])+1],
        'unpredicted_selected_frame_indices':result['unpredicted_selected_frame_indices'],
        'window_count':result['window_count'],'window_policy':result['window_policy'],
        'clock_basis':result['clock_basis'],'raw_selected_pts':result['raw_selected_pts'],
        'raw_selected_time_bases':result['raw_selected_time_bases'],
        'raw_selected_pts_nonmonotonic_count':result['raw_selected_pts_nonmonotonic_count'],
        'frozen_bone_length_max_abs_error_m':bone_error,
        'body_length_source':'saved_E2_checkpoint_only_no_held_out_subject_fit',
        'selected_frame_GT_projection_full_roi_coverage_passed':audit['GT_projection_full_roi_coverage_passed'],
        'scored_frame_GT_projection_roi_coverage':coverage,
        'GT_projection_full_roi_coverage_passed':coverage['all_direct_joints_inside'],
        'pipeline_acceptance_with_roi_coverage':bool(score['acceptance_passed'] and coverage['all_direct_joints_inside']),
        'source_review_kind':'agent_visual_source_RGB_and_projection_not_manual_landmark_measurement',
        'frozen_assets_sha256':frozen,'source_sha256':sources,
        'baseline_npz_sha256':wire['baseline_npz_sha256'],
        'new_training_or_test_mean_or_body_or_camera_or_ROI_fit':False,
        'scope':'frozen_model_published_benchmark_held_out_diagnostic_not_manual_full_pairing_certification'})
    verify_frozen_files(frozen.keys(),frozen);verify_frozen_files(sources.keys(),sources)
    np.savez(out/'predictions.npz',prediction=pred,source_frame_indices=ids,
             nominal_timestamps_us=result['nominal_timestamps_us'])
    (out/'evaluation.json').write_text(json.dumps(score,indent=2,allow_nan=False)+'\n')
    (out/'window-quality-reports.json').write_text(json.dumps(result['window_quality_reports'],indent=2)+'\n')
    return score
