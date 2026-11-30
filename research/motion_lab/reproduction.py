"""Independent paired-3D checks and a local learned-motion reproduction viewer.

The gate is a declared engineering target for reproducing seen mocap motion.
It does not validate real video, unseen people, camera calibration or deployment.
No fitting, label replacement or post-processing changes a model prediction.
"""
from __future__ import annotations

import copy
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile

import numpy as np

from .data import JOINT_NAMES
from .player import THREE_FILES, _check_glb, _hash

SCOPE='seen-motion reproduction; not real-video or unseen-subject accuracy'
EDGES=((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,8),
       (8,11),(11,12),(12,13),(8,14),(14,15),(15,16),(1,4),(11,14))
DEFAULT_THRESHOLDS={'mpjpe_m':.05,'static_error_ratio':.5,'velocity_error_ratio':.5,
                    'motion_retention_min':.8,'motion_retention_max':1.2,
                    'temporal_correlation_min':.9,'bone_mae_m':.02,
                    'minimum_reference_motion_rms_m':.02,'maximum_velocity_gap_seconds':.1}
MAX_JSON_BYTES=64*1024*1024


def _arrays(reference,prediction,timestamps_us,valid_mask):
    reference=np.asarray(reference,dtype=float);prediction=np.asarray(prediction,dtype=float)
    times=np.asarray(timestamps_us);mask=np.asarray(valid_mask)
    if (reference.ndim!=3 or reference.shape[1:]!=(17,3) or not 3<=len(reference)<=10000
            or prediction.shape!=reference.shape or not np.isfinite(reference).all()
            or not np.isfinite(prediction).all()):
        raise ValueError('finite matching reference/prediction [3..10000,17,3] required')
    if times.shape!=(len(reference),) or times.dtype.kind not in 'iu':
        raise ValueError('integer timestamps_us required')
    if any(int(t)<0 for t in times) or any(int(b)<=int(a) for a,b in zip(times,times[1:])):
        raise ValueError('timestamps must strictly increase and be nonnegative')
    if mask.shape!=reference.shape[:2] or mask.dtype!=np.bool_:
        raise ValueError('boolean [T,17] valid_mask required')
    mask=mask.copy()&mask[:,:1];mask[:,[0,9,10]]=False
    if not mask.any():raise ValueError('no valid non-root body targets')
    return reference-reference[:,:1],prediction-prediction[:,:1],times,mask


def reproduction_metrics(reference,prediction,timestamps_us,valid_mask,*,thresholds=None):
    """Compare raw prediction and labels in the same root-relative camera frame.

    Head/neck are display proxies and never enter these metrics. The reference's
    temporal mean is an optimistic static baseline using this clip's labels.
    Smooth but stationary output must beat that baseline and retain motion.
    """
    limits=dict(DEFAULT_THRESHOLDS)
    if thresholds is not None:
        if not isinstance(thresholds,dict) or set(thresholds)-set(limits):
            raise ValueError('unknown reproduction threshold')
        limits.update(thresholds)
    if not np.isfinite(list(limits.values())).all() or any(v<0 for v in limits.values()):
        raise ValueError('finite nonnegative thresholds required')
    if limits['motion_retention_min']>limits['motion_retention_max'] or limits['temporal_correlation_min']>1:
        raise ValueError('inconsistent motion thresholds')
    truth,pred,times,mask=_arrays(reference,prediction,timestamps_us,valid_mask)
    errors=np.linalg.norm(pred-truth,axis=-1)
    counts=mask.sum(0);den=np.maximum(counts,1)[:,None]
    mean_truth=(truth*mask[...,None]).sum(0)/den
    mean_pred=(pred*mask[...,None]).sum(0)/den
    static=np.broadcast_to(mean_truth,truth.shape)
    baseline_error=float(np.linalg.norm(static-truth,axis=-1)[mask].mean())
    mpjpe=float(errors[mask].mean())
    a=np.where(mask[...,None],truth-mean_truth,0)
    b=np.where(mask[...,None],pred-mean_pred,0)
    reference_energy=float(np.square(a).sum());prediction_energy=float(np.square(b).sum())
    rms=float(np.sqrt(reference_energy/mask.sum()));pred_rms=float(np.sqrt(prediction_energy/mask.sum()))
    retention=float(np.sqrt(prediction_energy/reference_energy)) if reference_energy>1e-12 else None
    correlation=float(np.clip((a*b).sum()/np.sqrt(reference_energy*prediction_energy),-1,1)) if reference_energy*prediction_energy>1e-12 else None
    dt=np.array([int(b)-int(a) for a,b in zip(times,times[1:])],dtype=float)/1e6
    pair_mask=mask[1:]&mask[:-1]&(dt[:,None]<=limits['maximum_velocity_gap_seconds'])
    truth_velocity=np.diff(truth,axis=0)/dt[:,None,None]
    prediction_velocity=np.diff(pred,axis=0)/dt[:,None,None]
    velocity_distances=np.linalg.norm(prediction_velocity-truth_velocity,axis=-1)[pair_mask]
    static_velocity_distances=np.linalg.norm(truth_velocity,axis=-1)[pair_mask]
    velocity_error=float(velocity_distances.mean()) if pair_mask.any() else None
    static_velocity_error=float(static_velocity_distances.mean()) if pair_mask.any() else None
    velocity_error_rms=float(np.sqrt(np.square(velocity_distances).mean())) if pair_mask.any() else None
    static_velocity_rms=float(np.sqrt(np.square(static_velocity_distances).mean())) if pair_mask.any() else None
    velocity_ratio=velocity_error_rms/static_velocity_rms if static_velocity_rms is not None and static_velocity_rms>1e-8 else None
    mean_velocity_ratio=velocity_error/static_velocity_error if static_velocity_error is not None and static_velocity_error>1e-8 else None
    bone_errors=[];angles=[]
    root_valid=np.asarray(valid_mask)[:,0]
    for x,y in EDGES:
        valid=(mask[:,x] if x else root_valid)&mask[:,y]
        t=truth[:,y]-truth[:,x];p=pred[:,y]-pred[:,x]
        tl=np.linalg.norm(t,axis=-1);pl=np.linalg.norm(p,axis=-1)
        bone_errors.extend(np.abs(pl-tl)[valid].tolist())
        valid&=(tl*pl)>1e-8
        angles.extend(np.rad2deg(np.arccos(np.clip((t*p).sum(-1)[valid]/(tl*pl)[valid],-1,1))).tolist())
    bone_mae=float(np.mean(bone_errors)) if bone_errors else None
    moving=rms>=limits['minimum_reference_motion_rms_m']
    pose_ratio=mpjpe/baseline_error if baseline_error>1e-8 else None
    def gate(passed,meaning):return {'passed':None if passed is None else bool(passed),'meaning':meaning}
    gates={
        'pose_error':gate(mpjpe<=limits['mpjpe_m'],'Core root-relative MPJPE below declared reproduction limit'),
        'beats_static_pose':gate(None if not moving or pose_ratio is None else pose_ratio<=limits['static_error_ratio'],'Pose error beats the optimistic per-clip mean-pose baseline'),
        'velocity_fidelity':gate(None if not moving or velocity_ratio is None else velocity_ratio<=limits['velocity_error_ratio'],'RMS Euclidean velocity error / RMS ground-truth speed beats the zero-velocity baseline'),
        'motion_retention':gate(None if not moving or retention is None else limits['motion_retention_min']<=retention<=limits['motion_retention_max'],'Temporal displacement amplitude follows the reference'),
        'motion_correlation':gate(None if not moving or correlation is None else correlation>=limits['temporal_correlation_min'],'Centered 3D motion follows reference direction'),
        'bone_lengths':gate(None if bone_mae is None else bone_mae<=limits['bone_mae_m'],'Bone lengths match this reference subject, not one fixed adult template')}
    outcomes=[g['passed'] for g in gates.values()]
    status='failed' if False in outcomes else 'inconclusive' if None in outcomes else 'passed'
    frame_error=[float(e[m].mean()) if m.any() else None for e,m in zip(errors,mask)]
    return {'schema_version':'motion-lab-reproduction-metrics-v1','scope':SCOPE,
        'status':status,'passed':status=='passed','generalization_verified':False,
        'excluded_joint_indices':[0,9,10],'root_relative':True,'rigid_alignment_applied':False,
        'threshold_scope':'Declared small-data engineering targets, selected before pilot results; not calibrated commercial acceptance criteria',
        'thresholds':limits,'gates':gates,
        'counts':{'frames':len(truth),'pose_joint_samples':int(mask.sum()),'velocity_joint_pairs':int(pair_mask.sum()),'bone_samples':len(bone_errors)},
        'metrics':{'mpjpe_m':mpjpe,'p95_joint_error_m':float(np.percentile(errors[mask],95)),
            'static_baseline_mpjpe_m':baseline_error,'pose_error_to_static_ratio':pose_ratio,
            'velocity_error_m_per_second':velocity_error,'static_velocity_error_m_per_second':static_velocity_error,
            'velocity_error_rms_m_per_second':velocity_error_rms,'reference_velocity_rms_m_per_second':static_velocity_rms,
            'velocity_error_to_static_ratio':velocity_ratio,'mean_velocity_error_to_static_ratio':mean_velocity_ratio,
            'velocity_ratio_definition':'RMS of Euclidean velocity error divided by RMS of reference Euclidean speed; mean ratio is auxiliary only',
            'reference_temporal_rms_m':rms,
            'predicted_temporal_rms_m':pred_rms,'motion_retention_ratio':retention,'motion_correlation':correlation,
            'bone_length_mae_m':bone_mae,'p95_bone_length_error_m':float(np.percentile(bone_errors,95)) if bone_errors else None,
            'mean_bone_direction_error_degrees':float(np.mean(angles)) if angles else None},
        'per_frame_mpjpe_m':frame_error,
        'baseline_note':'Per-clip temporal mean calculated from reference labels: optimistic static collapse diagnostic, not a deployable model',
        'limitations':['This compares model predictions with the supplied mocap labels; the training-set relationship must be read from metadata',
            'Head and neck are display proxies excluded from every metric',
            'Global translation, hands, feet articulation, ground contact and real-video reconstruction are not assessed']}


def _wire(value):
    if isinstance(value,np.ndarray):return value.tolist()
    if isinstance(value,np.generic):return value.item()
    if isinstance(value,dict):return {k:_wire(v) for k,v in value.items()}
    if isinstance(value,(list,tuple)):return [_wire(v) for v in value]
    return value


def _display_rig():
    """Adapt the shared skin rig to native RH mocap; never mirror one axis.

    The RGB review rig reflects optical depth. That determinant-minus-one map
    cannot be reused with a right-handed skeleton whose front is cross(left,up):
    the cross product acquires the opposite parity, turning knees/punches back.
    This viewer has no RGB alignment constraint and uses identity XYZ instead.
    The original production RGB player remains unchanged.
    """
    template=Path(__file__).with_name('player.html').read_text()
    start=template.find('function basis(');stop=template.find('function drawOverlay(')
    if start<0 or stop<=start:raise RuntimeError('shared rig markers changed')
    rig=template[start:stop]
    reflected='new THREE.Vector3(v[0],v[1],-v[2])'
    if rig.count(reflected)!=2:raise RuntimeError('shared rig axis adapter changed; inspect handedness before reusing')
    rig=rig.replace(reflected,'new THREE.Vector3(v[0],v[1],v[2])')
    rig=rig.replace('// Learned camera +Z points into the scene; graphics +Z faces the initial camera.',
        '// Native right-handed mocap XYZ: no depth reflection or left/right parity change.')
    return rig


def build_reproduction(clips,checkpoint_metadata,output_dir,*,three_root,athlete_path,thresholds=None):
    """Build a new immutable local package from paired arrays; never synthesize RGB.

    Uses the current production display rig but keeps both raw 3D arrays intact.
    Can be served by the existing loopback-only serve_player handler.
    """
    output_dir=Path(output_dir);three_root=Path(three_root);athlete_path=Path(athlete_path)
    if output_dir.exists() or output_dir.is_symlink():raise FileExistsError('reproduction package already exists')
    if not isinstance(clips,(list,tuple)) or not 1<=len(clips)<=8:
        raise ValueError('expected 1..8 paired motion clips')
    if not isinstance(checkpoint_metadata,dict):raise ValueError('checkpoint metadata must be explicit')
    for name in THREE_FILES:
        p=three_root/name
        if not p.is_file() or p.stat().st_size>8*1024*1024:raise ValueError('missing or oversized local three file: '+name)
    if not athlete_path.is_file() or not 0<athlete_path.stat().st_size<=32*1024*1024:raise ValueError('bounded local athlete GLB required')
    _check_glb(athlete_path)
    prepared=[];source_ids=set()
    for clip in clips:
        if not isinstance(clip,dict) or not isinstance(clip.get('source_id'),str) or not clip['source_id'].strip():
            raise ValueError('each clip needs its original source_id')
        if clip['source_id'] in source_ids:raise ValueError('duplicate original source in reproduction package')
        source_ids.add(clip['source_id'])
        report=reproduction_metrics(clip['reference'],clip['prediction'],clip['timestamps_us'],clip['valid_mask'],thresholds=thresholds)
        item=_wire(copy.deepcopy(clip));item.pop('metrics',None);item['reproduction_metrics']=report
        for key in ('reference','prediction'):
            raw=json.dumps(item[key],allow_nan=False,separators=(',',':')).encode()
            item[key+'_array_sha256']=hashlib.sha256(raw).hexdigest()
        prepared.append(item)
    document={'schema_version':'motion-lab-reproduction-v1','joint_names':list(JOINT_NAMES),'scope':SCOPE,
        'checkpoint':_wire(checkpoint_metadata),'clips':prepared,'all_clips_passed':all(c['reproduction_metrics']['passed'] for c in prepared),
        'display':{'source_rgb_available':False,
            'source_rgb_available_scope':'No synchronized RGB pair or RGB in this package; official unpaired source previews may exist separately',
            'raw_predicted_positions_changed':False,
            'skinned_character':'Authored GLB proportions, unmeasured hand/foot/head articulation; label and model share the same display fit',
            'coordinate_mapping':'Native right-handed XYZ identity, determinant +1; no axis reflection',
            'skeleton_overlay':'Exact raw root-relative right-handed XYZ positions; identity axes',
            'ground_contact_recovered':False},
        'limitations':['Reproduction of supplied mocap motions is not generalization to real video or new people',
            'No 2D fitting or mocap substitution is applied to the learned model output',
            'Character appearance is authored and is not a measurement of the source person']}
    raw=json.dumps(document,ensure_ascii=True,allow_nan=False,separators=(',',':'))
    if len(raw.encode())>MAX_JSON_BYTES:raise ValueError('reproduction payload exceeds 64 MiB')
    safe=raw.replace('&',r'\u0026').replace('<',r'\u003c').replace('>',r'\u003e')
    template=Path(__file__).with_suffix('.html').read_text()
    if template.count('__REPRODUCTION_JSON__')!=1 or template.count('__RIG_IMPLEMENTATION__')!=1:
        raise RuntimeError('reproduction template or shared rig markers changed')
    rig=_display_rig()
    html=template.replace('__REPRODUCTION_JSON__',safe).replace('__RIG_IMPLEMENTATION__',rig)
    output_dir.parent.mkdir(parents=True,exist_ok=True)
    temporary=Path(tempfile.mkdtemp(prefix='.'+output_dir.name+'-',dir=output_dir.parent))
    try:
        for name in THREE_FILES:
            target=temporary/'vendor/three'/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copyfile(three_root/name,target)
        shutil.copyfile(athlete_path,temporary/'athlete.glb')
        (temporary/'reconstruction.json').write_text(raw+'\n')
        (temporary/'index.html').write_text(html)
        manifest={'schema_version':'motion-lab-player-v1','kind':'learned-motion-reproduction','scope':SCOPE,
            'all_clips_passed':document['all_clips_passed'],'clip_count':len(prepared),
            'athlete_sha256':_hash(temporary/'athlete.glb'),'reconstruction_sha256':_hash(temporary/'reconstruction.json'),
            'shared_rig_sha256':hashlib.sha256(rig.encode()).hexdigest(),'reproduction_implementation_sha256':_hash(Path(__file__)),
            'files':{'index.html':_hash(temporary/'index.html')},'network':'local package only; no uploads',
            'metrics':[{'source_id':c['source_id'],'status':c['reproduction_metrics']['status'],'metrics':c['reproduction_metrics']['metrics']} for c in prepared]}
        (temporary/'manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,allow_nan=False,indent=2)+'\n')
        (temporary/'NOTICE.txt').write_text('three.js MIT: vendor/three/LICENSE.\nCourt Athlete: MakeHuman CC0 authored display asset.\nReference source rights and learned checkpoint identity are recorded in reconstruction.json.\n')
        if (temporary/'manifest.json').stat().st_size>64*1024:raise ValueError('reproduction manifest exceeds server bound')
        if output_dir.exists() or output_dir.is_symlink():raise FileExistsError('output appeared while packaging')
        os.rename(temporary,output_dir)
    finally:
        if temporary.exists():shutil.rmtree(temporary)
    return output_dir/'index.html'
