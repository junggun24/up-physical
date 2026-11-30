"""Block registration-dependent retraining before any model/device is created.

This guard recomputes geometry from hash-bound observations; a saved `passed`
boolean is not approval. A supported review remains an engineering assessment,
not proof of absolute human 3D accuracy. Synthetic contracts need explicit opt-in.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

import numpy as np

from .capture_manifest import load_manifest, _hash_file
from .hum4d_calibration import (DIRECT_JOINTS, project_camera,
                                read_rgb_calibration, intrinsics_hypotheses)
from .hum4d_timing import sample_pose_rows

SCHEMA='motion-lab-registration-retrain-review-v1'
ROLES={'source_manifest','source_3d','camera_xml','frozen_protocol','fit_ranking',
       'check_observations','independent_annotations','validation_report'}


class RegistrationBlocked(RuntimeError):
    def __init__(self, decision):
        self.decision=decision
        super().__init__('Registration-dependent retraining blocked: '+', '.join(decision['blocking_reasons']))


def _path(root, value):
    if not isinstance(value,str) or not value or '://' in value or '..' in Path(value).parts:
        raise ValueError('evidence must name a local contained path')
    p=Path(value);p=(p if p.is_absolute() else root/p).resolve(strict=True)
    if not p.is_relative_to(root) or not p.is_file():raise ValueError('evidence escapes explicit root or is not a file')
    return p


def _asset(root, value, snapshot):
    if not isinstance(value,dict) or set(value)!={'path','sha256'}:raise ValueError('evidence needs path and SHA256')
    digest=value['sha256']
    if not isinstance(digest,str) or len(digest)!=64 or any(c not in '0123456789abcdef' for c in digest):
        raise ValueError('evidence requires lowercase SHA256')
    p=_path(root,value['path'])
    if not 0<p.stat().st_size<=128*1024*1024 or _hash_file(p)!=digest:raise ValueError('stale or oversized registration evidence')
    snapshot[p]=digest;return p


def _metrics(errors, height):
    errors=np.asarray(errors,float)
    if not len(errors):return {'count':0,'median_px':None,'p95_px':None,'passed':False}
    if not np.isfinite(errors).all():raise ValueError('nonfinite registration residual')
    median,p95=np.percentile(errors,[50,95])
    return {'count':len(errors),'median_px':float(median),'p95_px':float(p95),
            'passed':bool(median/height<=.03 and p95/height<=.05)}


def review_registration(review_path, *, root, allow_synthetic=False):
    root=Path(root).resolve(strict=True);review_path=_path(root,str(review_path))
    review_digest=_hash_file(review_path);review=load_manifest(review_path)
    if (not isinstance(review,dict) or set(review)!={'schema_version','purpose','assets',
            'target_association_supported','temporal_alignment_supported'} or review['schema_version']!=SCHEMA):
        raise ValueError('unsupported registration retrain review')
    purpose=review['purpose']
    if purpose not in ('real_estimated_registration','synthetic_fixture'):raise ValueError('explicit review purpose required')
    if type(allow_synthetic) is not bool or (purpose=='synthetic_fixture' and not allow_synthetic):
        raise ValueError('synthetic registration contract needs explicit opt-in')
    if any(type(review[key]) is not bool for key in ('target_association_supported','temporal_alignment_supported')):
        raise ValueError('target/time review conclusions must be native booleans')
    if not isinstance(review['assets'],dict) or set(review['assets'])!=ROLES:raise ValueError('complete evidence roles required')
    snapshot={review_path:review_digest}
    paths={role:_asset(root,ref,snapshot) for role,ref in review['assets'].items()}
    report=load_manifest(paths['validation_report']);rank=load_manifest(paths['fit_ranking'])
    protocol=load_manifest(paths['frozen_protocol']);obs=load_manifest(paths['check_observations'])
    ann=load_manifest(paths['independent_annotations']);manifest=load_manifest(paths['source_manifest'])
    if report.get('schema_version')!='hum4d-jump-global-pixel-validation-v1':raise ValueError('unsupported geometry evidence')
    if not isinstance(rank.get('candidates'),list) or not rank['candidates']:raise ValueError('frozen fit-only candidate required')
    winner=rank['candidates'][0];candidate_keys=('image_row_offset','image_frames_per_label','intrinsics_hypothesis')
    if any(protocol.get(k)!=winner[k] or report['fit_winner'].get(k)!=winner[k] for k in candidate_keys):
        raise ValueError('time/camera candidate changed after freezing')
    for key in ('K','distortion','rvec','tvec','R'):
        if not np.allclose(np.asarray(report['camera'][key],float),np.asarray(winner['camera'][key],float),atol=1e-9,rtol=0):
            raise ValueError('camera changed after fit-only selection')
    if purpose=='real_estimated_registration':
        if manifest.get('dataset')!='HUM4D' or manifest.get('license_id')!='CC-BY-4.0':raise ValueError('source rights/provenance mismatch')
        matching=[c for c in manifest['clips'] if c['pose_sha256']==review['assets']['source_3d']['sha256']]
        if len(matching)!=1 or matching[0].get('original_camera_id','missing') not in paths['camera_xml'].name:
            raise ValueError('camera/source must match the original capture')
        provided=intrinsics_hypotheses(read_rgb_calibration(paths['camera_xml']),(1280,720))
        expected=provided[winner['intrinsics_hypothesis']]
        if any(not np.allclose(expected[k],winner['camera'][k],atol=1e-9,rtol=0) for k in ('K','distortion')):
            raise ValueError('estimated camera does not retain declared sensor hypothesis')
        if obs.get('source_type')!='estimated_mediapipe_image_xy' or ann.get('annotation_source')!='assistant_image_annotation':
            raise ValueError('real evidence provenance must remain detector versus independent assistant annotations')
        for name,digest in report.get('input_hashes',{}).items():
            p=_path(root,name)
            if _hash_file(p)!=digest:raise ValueError('validation input changed')
            snapshot[p]=digest
        if report.get('code_sha256')!=_hash_file(Path(__file__).with_name('hum4d_calibration.py')):
            raise ValueError('geometry validator code changed since review')
    reasons=[]
    if not review['target_association_supported']:reasons.append('target_association_unresolved')
    if not review['temporal_alignment_supported']:reasons.append('temporal_alignment_unresolved')
    if (protocol.get('winner_frozen_before_new_pixels') is not True
            or protocol.get('camera_refit_or_candidate_selection_on_check') is not False
            or rank.get('heldout_check_used') is not False
            or report.get('camera_refitted_on_check') is not False
            or report.get('check_used_for_candidate_selection') is not False):reasons.append('candidate_not_fixed_before_check')
    records=obs['clips'][0]['records'];indices=[r['source_index'] for r in records]
    fits=winner['actual_fit_rgb_indices'];checks=protocol['globally_unseen_check_rgb_indices']
    all_candidate_pixels=[index for candidate in rank['candidates'] for index in candidate['actual_fit_rgb_indices']]
    if any(type(i) is not int for i in all_candidate_pixels+checks):raise ValueError('original RGB indices must be native integers')
    if (indices!=checks or report['check_rgb_indices']!=checks or len(set(checks))!=len(checks)
            or set(all_candidate_pixels)&set(checks) or any(i%4!=0 for i in all_candidate_pixels)
            or any(i%4!=2 for i in checks)):
        reasons.append('fit_check_pixel_overlap')
    if (obs.get('source_3d_used') is not False or ann.get('independent_of_3d_projection') is not True
            or ann.get('independent_of_detector_xy') is not True
            or ann.get('frozen_before_heldout_scores_or_projection_seen') is not True):reasons.append('independent_check_not_frozen')
    # Reuse the bounded numeric reader; it does not execute pickle objects or load models.
    from .public_rgb_data import _source
    points,valid,_,_=_source(paths['source_3d'])
    scale=float(winner['image_frames_per_label']);offset=float(winner['image_row_offset'])
    world,mask,timing=sample_pose_rows(points,valid,indices,rate=1/scale,offset_rows=-offset/scale)
    xy,positive=project_camera(world,winner['camera']);direct=list(DIRECT_JOINTS)
    observed=np.asarray([r['xy_px'] for r in records],float);observed_mask=np.asarray([r['observed'] for r in records])
    if observed.shape!=xy.shape or observed_mask.shape!=mask.shape or observed_mask.dtype!=np.bool_ or not np.isfinite(observed).all():
        raise ValueError('invalid held-out detector arrays')
    heights=[]
    for record in records:
        _asset(root,{'path':record['path'],'sha256':record['sha256']},snapshot)
        roi=record.get('detector_roi_xyxy',[0,0,*record['image_size']]);height=roi[3]-roi[1]
        raw=record.get('raw_image_landmarks') or []
        eligible=[p['y']*height for p in raw if min(p['visibility'],p['presence'])>=.5 and 0<=p['y']<=1]
        if len(eligible)>=12:heights.append(max(eligible)-min(eligible))
    if not heights or not np.isfinite(heights).all() or min(heights)<=0:raise ValueError('observed body height evidence required')
    height=float(np.median(heights));joint_mask=mask[:,direct]&positive[:,direct]&observed_mask[:,direct]
    detector=_metrics(np.linalg.norm(xy[:,direct]-observed[:,direct],axis=-1)[joint_mask],height)
    coverage=float(joint_mask.mean());eligible=int((joint_mask.sum(axis=1)>=8).sum());depth=float(positive[:,direct].mean())
    if not detector['passed']:reasons.append('detector_reprojection_failed')
    if eligible<6 or coverage<.75:reasons.append('heldout_joint_coverage_failed')
    if depth<.95 or timing['outside_source_frames']:reasons.append('source_depth_or_time_coverage_failed')
    by_index={index:i for i,index in enumerate(indices)};errors=[];upper=[]
    for frame in ann['frames']:
        i=frame['original_rgb_index']
        if i not in by_index:raise ValueError('independent annotation not in fixed check frames')
        _asset(root,{'path':frame['rgb_path'],'sha256':frame['rgb_sha256']},snapshot)
        row=by_index[i];j=frame['joint_indices'];m=np.asarray(frame['observed_mask'])
        if m.dtype!=np.bool_ or m.shape!=(len(j),) or any(type(x) is not int or x not in direct for x in j):
            raise ValueError('independent direct joint mask required')
        q=np.asarray(frame['xy_px'],float);uncertainty=frame['uncertainty_radius_px']
        if q.shape!=(len(j),2) or not np.isfinite(q).all() or type(uncertainty) not in (int,float) or not np.isfinite(uncertainty) or uncertainty<0:
            raise ValueError('finite independent points and uncertainty required')
        m=m&positive[row,j]&mask[row,j];e=np.linalg.norm(xy[row,j]-q,axis=-1)[m]
        errors.extend(e.tolist());upper.extend((e+uncertainty).tolist())
    independent=_metrics(errors,height);independent_upper=_metrics(upper,height)
    if not independent['passed']:reasons.append('independent_reprojection_failed')
    if len(ann['frames'])<4 or not independent_upper['passed']:reasons.append('independent_precision_insufficient')
    for p,digest in snapshot.items():
        if _hash_file(p)!=digest:raise ValueError('evidence changed while checking registration')
    return {'schema_version':'motion-lab-registration-retrain-decision-v1','eligible_for_retrain':not reasons,
            'status':'eligible' if not reasons else 'blocked','blocking_reasons':reasons,
            'purpose':purpose,'real_registration_verified':False,'absolute_3d_accuracy_verified':False,
            'fixed_candidate':{k:winner[k] for k in candidate_keys},'body_height_px':height,
            'recomputed_detector_check':detector,'check_joint_coverage':coverage,'eligible_check_frames':eligible,
            'positive_depth_fraction':depth,'recomputed_independent_check':independent,
            'independent_uncertainty_upper_bound':independent_upper,
            'review_sha256':review_digest,'evidence_hashes':{str(p):h for p,h in snapshot.items()},
            'guard_code_sha256':_hash_file(Path(__file__)),
            'scope':'Conditional retraining guard; no saved pass flag certifies physical synchronization.'}


def guarded_retrain(review_path, callback, *, root, allow_synthetic=False):
    decision=review_registration(review_path,root=root,allow_synthetic=allow_synthetic)
    if not decision['eligible_for_retrain']:raise RegistrationBlocked(decision)
    return callback()


def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('review')
    parser.add_argument('--root',default='.');parser.add_argument('--output',required=True)
    parser.add_argument('--allow-synthetic',action='store_true');args=parser.parse_args(argv)
    decision=review_registration(args.review,root=args.root,allow_synthetic=args.allow_synthetic)
    from .structured_fit import publish_json
    publish_json(decision,args.output)
    print(json.dumps({'status':decision['status'],'eligible_for_retrain':decision['eligible_for_retrain'],
                      'blocking_reasons':decision['blocking_reasons']},indent=2))
    return 0 if decision['eligible_for_retrain'] else 1


if __name__=='__main__':raise SystemExit(main())
