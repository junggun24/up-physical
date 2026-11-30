"""Frozen-model real-video IMAGE consistency diagnostics, never 3D truth.

Thresholds were selected before the held-out videos were inferred. They are
engineering alarms under an assumed camera, not calibrated acceptance limits
for real 3D pose, and matching input XY cannot establish depth accuracy.
"""
from __future__ import annotations

import copy
import json
import math

import numpy as np

from .data import JOINT_NAMES
from .player import _read_json
from .skeleton_v2 import canonicalize_xy
from .video import validate_observations

SCHEMA='motion-lab-real-video-qa-v1'
SCOPE='Real-video image consistency under declared camera assumptions; true 3D accuracy unverified'
CORE=(1,2,3,4,5,6,7,8,11,12,13,14,15,16)
EDGES=((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,7),(7,8),
       (8,11),(11,12),(12,13),(8,14),(14,15),(15,16),(1,4),(11,14))
DEFAULT_THRESHOLDS={
    'maximum_reprojection_to_torso_ratio':.15,
    'minimum_motion_retention':.8,'maximum_motion_retention':1.2,
    'minimum_motion_correlation':.9,'maximum_mean_bone_direction_error_degrees':15.,
    'minimum_inference_coverage':.9,'minimum_shoulder_width_m':.10,'minimum_hip_width_m':.06,
    'minimum_observed_motion_rms_px':2.,'minimum_torso_length_px':2.,
}


def _validate_pair(observations,reconstruction):
    validate_observations(observations)
    if (not isinstance(reconstruction,dict)
            or reconstruction.get('schema_version')!='motion-lab-reconstruction-v1'
            or reconstruction.get('reconstruction_method')!='canonical_tcn_v2'
            or reconstruction.get('joint_names')!=list(JOINT_NAMES)):
        raise ValueError('raw canonical_tcn_v2 reconstruction is required; no constraint-assisted substitute')
    if reconstruction.get('units')!='meters_estimated' or reconstruction.get('coordinate_space')!='root_relative_camera_x_right_y_up_z_toward_scene':
        raise ValueError('unsupported reconstruction units or axes')
    if reconstruction.get('source')!=observations['source'] or reconstruction.get('range')!=observations['range']:
        raise ValueError('reconstruction and observations have different source/range')
    if reconstruction.get('duration_us')!=observations['range']['duration_us']:
        raise ValueError('reconstruction duration differs')
    frames=reconstruction.get('frames')
    if not isinstance(frames,list) or len(frames)!=len(observations['frames']):
        raise ValueError('matching original observation frames required')
    for frame,original in zip(frames,observations['frames']):
        if not isinstance(frame,dict):raise ValueError('invalid reconstruction frame')
        for a,b in (('timestamp_us','timestamp_us'),('source_time_us','source_time_us'),
                    ('source_pts','source_pts'),('time_base','time_base'),
                    ('observation_xy','xy'),('observation_confidence','confidence'),
                    ('observed','observed'),('observation_status','status')):
            if frame.get(a)!=original[b]:raise ValueError('original clock/2D observation changed: '+a)
        if frame.get('status') not in {'inferred','missing','insufficient_observations'}:
            raise ValueError('unknown inference status')
        if frame['status']=='inferred':
            p=np.asarray(frame.get('joints_3d'))
            if p.shape!=(17,3) or p.dtype.kind not in 'fiu' or not np.isfinite(p).all():
                raise ValueError('finite raw predicted [17,3] points required')
            body=original['observed']
            if not (original['status']=='observed' and all(body[i] for i in (1,4,11,14))):
                raise ValueError('inferred frame lacks original hip/shoulder observations')
        elif frame.get('joints_3d') is not None:
            raise ValueError('missing/insufficient frame cannot contain a pose')
    return frames


def _limits(thresholds):
    limits=dict(DEFAULT_THRESHOLDS)
    if thresholds is not None:
        if not isinstance(thresholds,dict) or set(thresholds)-set(limits):
            raise ValueError('unknown consistency threshold')
        limits.update(thresholds)
    if any(type(v) not in (float,int) or not math.isfinite(v) or v<0 for v in limits.values()):
        raise ValueError('finite nonnegative numeric thresholds required')
    if (limits['minimum_motion_retention']>limits['maximum_motion_retention']
            or limits['minimum_motion_correlation']>1 or limits['minimum_inference_coverage']>1):
        raise ValueError('invalid motion/coverage thresholds')
    return limits


def _stats(values):
    values=np.asarray(values)
    return {'min':float(values.min()),'median':float(np.median(values)),
            'mean':float(values.mean()),'max':float(values.max())} if len(values) else None


def audit_real_video(observations,reconstruction,*,thresholds=None,holdout_evidence=None):
    """Compare observed body XY with raw predictions under one fixed camera.

    Original observation masks/coordinates remain untouched. Image midpoint
    definitions are recomputed on projected limb points, matching v2 training.
    Head/neck are excluded from all body metrics. Null frames reduce coverage.
    """
    frames=_validate_pair(observations,reconstruction);limits=_limits(thresholds)
    if holdout_evidence is not None:
        if not isinstance(holdout_evidence,dict):raise ValueError('holdout evidence must be explicit JSON object')
        json.dumps(holdout_evidence,allow_nan=False)
        if holdout_evidence.get('source_sha256',observations['source']['sha256'])!=observations['source']['sha256']:
            raise ValueError('holdout source SHA does not match observations')
    source=observations['source'];width,height=source['display_width'],source['display_height']
    norm=reconstruction.get('normalization',{})
    if norm.get('camera_model','perspective')!='perspective':raise ValueError('raw perspective camera required')
    focal=float(norm.get('focal_px',height));depth=float(norm.get('reference_depth_m',4.))
    if not np.isfinite([focal,depth]).all() or focal<=0 or depth<=0:
        raise ValueError('positive finite focal/depth assumptions required')
    n=len(frames);points=np.zeros((n,17,3));inferred=np.zeros(n,dtype=bool)
    for i,f in enumerate(frames):
        if f['joints_3d'] is not None:points[i]=f['joints_3d'];inferred[i]=True
    xy,observed=canonicalize_xy(np.asarray([f['xy'] for f in observations['frames']]),
                                np.asarray([f['observed'] for f in observations['frames']]))
    observed_pixel=(xy-xy[:,:1])*[width,-height]
    denominator=points[...,2]+depth
    positive=denominator>1e-6
    projected=np.divide(focal*points[...,:2],denominator[...,None],out=np.zeros((n,17,2)),where=positive[...,None])
    projected,projection_mask=canonicalize_xy(projected,positive)
    projected-=projected[:,:1]
    whole_frame_projectable=projection_mask[:,0]
    available=(observed&projection_mask&inferred[:,None]&whole_frame_projectable[:,None])
    available[:,[0,9,10]]=False
    # Each joint must have at least two samples before temporal centering.
    temporal_mask=available&(available.sum(0)>=2)[None,:]
    count=int(temporal_mask.sum());energies=[];centered=[]
    for values in (observed_pixel,projected):
        counts=temporal_mask.sum(0)
        mean=(values*temporal_mask[...,None]).sum(0)/np.maximum(counts,1)[:,None]
        c=np.where(temporal_mask[...,None],values-mean,0);centered.append(c);energies.append(float(np.square(c).sum()))
    observed_rms=float(np.sqrt(energies[0]/count)) if count else None
    predicted_rms=float(np.sqrt(energies[1]/count)) if count else None
    retention=float(np.sqrt(energies[1]/energies[0])) if energies[0]>1e-12 else None
    correlation=float(np.clip((centered[0]*centered[1]).sum()/np.sqrt(energies[0]*energies[1]),-1,1)) if energies[0]*energies[1]>1e-12 else None
    moving=observed_rms is not None and observed_rms>=limits['minimum_observed_motion_rms_px']
    source_torso=np.linalg.norm(observed_pixel[:,8]-observed_pixel[:,0],axis=-1)
    torso_valid=observed[:,0]&observed[:,8]
    torso_median=float(np.median(source_torso[torso_valid])) if torso_valid.any() else None
    meaningful_torso=torso_median is not None and torso_median>=limits['minimum_torso_length_px']
    errors=np.linalg.norm(projected-observed_pixel,axis=-1)
    selected=errors[available]
    reprojection_mean=float(selected.mean()) if len(selected) else None
    ratio=reprojection_mean/torso_median if meaningful_torso and reprojection_mean is not None else None
    directions=[];bone_variation=[]
    for a,b in EDGES:
        visible=(available[:,a] if a else observed[:,0]&projection_mask[:,0]&inferred)&available[:,b]
        u=observed_pixel[:,b]-observed_pixel[:,a];v=projected[:,b]-projected[:,a]
        lengths=np.linalg.norm(u,axis=-1)*np.linalg.norm(v,axis=-1)
        useful=visible&(lengths>1e-8)
        directions.extend(np.rad2deg(np.arccos(np.clip((u*v).sum(-1)[useful]/lengths[useful],-1,1))).tolist())
        estimated=np.linalg.norm(points[:,b]-points[:,a],axis=-1)[inferred]
        mean=float(estimated.mean()) if len(estimated) else None
        bone_variation.append({'joint_indices':[a,b],'length_m':_stats(estimated),
            'relative_std':float(estimated.std()/mean) if mean is not None and mean>1e-8 else None})
    angle=float(np.mean(directions)) if directions else None
    shoulder=np.linalg.norm(points[:,11]-points[:,14],axis=-1)[inferred]
    hip=np.linalg.norm(points[:,1]-points[:,4],axis=-1)[inferred]
    shoulder_min=float(shoulder.min()) if len(shoulder) else None
    hip_min=float(hip.min()) if len(hip) else None
    coverage=float(inferred.mean());positive_ok=bool(positive[inferred][:,CORE].all()) if inferred.any() else None
    def gate(value,meaning):return {'passed':None if value is None else bool(value),'meaning':meaning}
    gates={
        'reprojection_consistency':gate(None if ratio is None else ratio<=limits['maximum_reprojection_to_torso_ratio'],'Mean body image error divided by median observed torso length'),
        'motion_retention':gate(None if not moving or retention is None else limits['minimum_motion_retention']<=retention<=limits['maximum_motion_retention'],'Centered body image motion amplitude retained'),
        'motion_correlation':gate(None if not moving or correlation is None else correlation>=limits['minimum_motion_correlation'],'Centered body image motion follows observed direction'),
        'bone_direction':gate(None if angle is None else angle<=limits['maximum_mean_bone_direction_error_degrees'],'Mean projected body bone direction agrees with image observations'),
        'inference_coverage':gate(coverage>=limits['minimum_inference_coverage'],'Fraction of all sampled video frames with raw model estimates'),
        'anatomical_widths':gate(None if shoulder_min is None else shoulder_min>=limits['minimum_shoulder_width_m'] and hip_min>=limits['minimum_hip_width_m'],'Estimated shoulder/hip widths above collapse alarms under assumed scale'),
        'positive_camera_depth':gate(positive_ok,'All inferred body points remain in front of the assumed camera plane'),
    }
    outcomes=[g['passed'] for g in gates.values()]
    status='consistency_targets_failed' if False in outcomes else 'inconclusive' if None in outcomes else 'consistency_targets_passed'
    identity=reconstruction.get('checkpoint',{}).get('training_identity',{})
    training_sources=identity.get('sources',[])
    capture_id=(holdout_evidence or {}).get('source_capture_id')
    if capture_id is not None and capture_id in {s.get('source_id') for s in training_sources}:
        raise ValueError('holdout capture overlaps a training source')
    if source['sha256'] in {s.get('sha256') for s in training_sources}:
        raise ValueError('holdout source SHA overlaps training input')
    variations=[b['relative_std'] for b in bone_variation if b['relative_std'] is not None]
    single_person=sum(f['status']=='observed' for f in observations['frames'])
    return {'schema_version':SCHEMA,'scope':SCOPE,'status':status,'passed':status=='consistency_targets_passed',
        'consistency_passed':status=='consistency_targets_passed','accuracy_verified':False,
        'accuracy_status':'unverified_no_3d_ground_truth','excluded_joint_indices':[0,9,10],
        'threshold_scope':'Predeclared engineering image/collapse alarms; not calibrated 3D accuracy certification',
        'thresholds':limits,'gates':gates,
        'source_sha256':source['sha256'],'checkpoint_sha256':reconstruction.get('checkpoint',{}).get('sha256'),
        'camera_assumptions':{'camera_model':'perspective','focal_px':focal,'focal_origin':norm.get('focal_origin','declared_or_display_height_fallback'),
            'reference_depth_m':depth,'metric_scale_known':False,'camera_calibrated':False,
            'formula':'focal*XYZ[:2]/(reference_depth+Z); recompute projected image hip/shoulder/spine midpoints, then subtract projected hip midpoint',
            'interpretation':'Failure is image inconsistency under these camera assumptions; it does not isolate model error from camera error'},
        'metrics':{'reprojection_mean_px':reprojection_mean,'reprojection_p95_px':float(np.percentile(selected,95)) if len(selected) else None,
            'reprojection_mean_to_torso_ratio':ratio,'median_observed_torso_length_px':torso_median,
            'observed_motion_rms_px':observed_rms,'predicted_motion_rms_px':predicted_rms,
            'motion_retention_ratio':retention,'motion_correlation':correlation,
            'mean_bone_direction_error_degrees':angle,'inference_coverage':coverage,
            'single_person_detection_coverage':single_person/n,'inferred_frames':int(inferred.sum()),'sampled_frames':n,
            'compared_joint_samples':int(available.sum()),'temporal_joint_samples':count,
            'minimum_shoulder_width_m':shoulder_min,'minimum_hip_width_m':hip_min,
            'mean_bone_length_relative_std':float(np.mean(variations)) if variations else None,
            'invalid_camera_depth_body_points':int(np.count_nonzero(~positive[inferred][:,CORE]))},
        'anatomy':{'shoulder_width_m':_stats(shoulder),'hip_width_m':_stats(hip),'bone_length_variation':bone_variation},
        'per_frame_reprojection_mean_px':[float(e[m].mean()) if m.any() else None for e,m in zip(errors,available)],
        'training_source_ids':[s.get('source_id') for s in training_sources],
        'holdout_evidence':copy.deepcopy(holdout_evidence),
        'holdout_verification_note':'Capture independence relies on explicit source provenance review; different video/mocap byte hashes alone do not establish independent capture',
        'limitations':['No measured 3D ground truth: no 3D MPJPE or depth accuracy claim is made',
            'A projection-identical but wrong-depth pose can pass all image consistency targets',
            'Unknown focal length, metric scale, detector noise and joint definitions can affect these diagnostics',
            'Bone-length variation is a raw model consistency measurement, not source-person anatomical truth',
            'Head/neck display proxies, world travel, contact and hand/foot articulation are excluded']}


def audit_real_video_files(observations_path,reconstruction_path,*,thresholds=None,holdout_evidence=None):
    """Link diagnostics to exact bounded input snapshots, refusing changed files."""
    observations,ohash=_read_json(observations_path)
    reconstruction,rhash=_read_json(reconstruction_path)
    if reconstruction.get('observations_sha256')!=ohash:
        raise ValueError('reconstruction observation SHA does not match input snapshot')
    result=audit_real_video(observations,reconstruction,thresholds=thresholds,holdout_evidence=holdout_evidence)
    if _read_json(observations_path)[1]!=ohash or _read_json(reconstruction_path)[1]!=rhash:
        raise ValueError('input changed during real-video audit; no diagnostic snapshot returned')
    return {**result,'observations_sha256':ohash,'reconstruction_sha256':rhash}
