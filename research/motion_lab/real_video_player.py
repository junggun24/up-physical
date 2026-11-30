"""Immutable held-out RGB/frozen-TCN review; no measured 3D accuracy claim.

Raw observations, model coordinates and timestamps are copied unchanged. The
extra projected overlay is a view under the explicitly assumed camera only.
"""
from __future__ import annotations

import copy
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import tempfile

import numpy as np

from .player import (THREE_FILES, MAX_VIDEO_BYTES, _check_glb, _diagnostic_summary,
                     _hash, _read_json, _validate)
from .reproduction import _display_rig
from .skeleton_v2 import canonicalize_xy

METHOD='canonical_tcn_v2'


def _geometry_summary(findings):
    """Describe the largest reported variation without creating a new gate."""
    if not findings:return None
    edge=findings.get('maximum_length_relative_std_edge')
    if not isinstance(edge,dict):return {'warning':False,'note':'No structural edge summary supplied'}
    minimum=edge.get('minimum_length_m');maximum=edge.get('maximum_length_m');cv=edge.get('length_relative_std')
    if (any(type(v) not in (int,float) or not math.isfinite(v) for v in (minimum,maximum,cv))
            or minimum<0 or maximum<minimum or cv<0):
        raise ValueError('invalid descriptive bone-length summary')
    ratio=maximum/minimum if minimum>1e-9 else None
    names={('right_hip','right_knee'):'오른쪽 허벅지',('left_hip','left_knee'):'왼쪽 허벅지',
           ('right_knee','right_ankle'):'오른쪽 종아리',('left_knee','left_ankle'):'왼쪽 종아리',
           ('left_elbow','left_wrist'):'왼쪽 아래팔',('right_elbow','right_wrist'):'오른쪽 아래팔',
           ('left_shoulder','left_elbow'):'왼쪽 위팔',('right_shoulder','right_elbow'):'오른쪽 위팔'}
    label=names.get(tuple(edge.get('joint_names',[])),'일부 관절 구간')
    change=f'{ratio:.2f}배' if ratio is not None else '0에 가까운 길이부터 크게'
    description=f'{label}의 추정 길이가 영상 중 {change} 변합니다(변동계수 {cv*100:.1f}%).'
    coverage=edge.get('source_endpoints_observed_fraction')
    if type(coverage) in (float,int) and math.isfinite(coverage):
        description+=f' 이 구간의 두 관절을 동시에 관측한 추론 표본은 {coverage*100:.1f}%입니다.'
    return {'warning':True,'kind':'descriptive_structural_observation_not_an_added_gate',
            'description':description,'segment_label':label,'maximum_to_minimum_ratio':ratio,
            'length_relative_std':cv,'minimum_length_m_assumed_scale':minimum,
            'maximum_length_m_assumed_scale':maximum,'source_endpoints_observed_fraction':coverage,
            'metric_scale_known':False,'accuracy_verified':False,
            'conditional_inference_coverage':findings.get('conditional_inference_coverage'),
            'original_observation_status_counts':findings.get('original_observation_status_counts',{})}


def _positive(value,name):
    if type(value) not in (int,float) or not math.isfinite(value) or value<=0:
        raise ValueError(name+' must be a finite positive number')
    return float(value)


def project_frame(frame,*,width,height,focal_px,reference_depth_m):
    """Normalized pixel overlay; root is the projected 2D HIP midpoint.

    Head/neck are display priors and never overlaid as model observations.
    Points behind the assumed camera are left unavailable, never clamped.
    """
    width=_positive(width,'width');height=_positive(height,'height')
    focal=_positive(focal_px,'focal_px');depth=_positive(reference_depth_m,'reference_depth_m')
    if frame.get('joints_3d') is None:return None
    points=np.asarray(frame['joints_3d'],dtype=float)
    if points.shape!=(17,3) or not np.isfinite(points).all():raise ValueError('invalid model XYZ')
    root=np.asarray(frame['observation_xy'][0],dtype=float)
    if root.shape!=(2,) or not np.isfinite(root).all():raise ValueError('invalid observed pelvis')
    z=points[:,2]+depth;positive=z>1e-6
    if not positive[1] or not positive[4]:return [None]*17
    uv=np.zeros((17,2));uv[positive]=points[positive,:2]/z[positive,None]
    uv,positive=canonicalize_xy(uv,positive)
    hip_mid=uv[0].copy()
    result=(uv-hip_mid)*[focal/width,-focal/height]+root
    return [p.tolist() if valid and j not in (9,10) else None
            for j,(p,valid) in enumerate(zip(result,positive))]


def _validate_v2(doc,observations,observations_hash,video_path):
    if doc.get('reconstruction_method')!=METHOD:
        raise ValueError('frozen canonical_tcn_v2 output is required')
    if doc.get('constraints') is not None:
        raise ValueError('posthoc constraints are not a frozen-model generalization result')
    checkpoint=doc.get('checkpoint',{})
    digest=checkpoint.get('sha256')
    if (not isinstance(digest,str) or len(digest)!=64 or
            any(c not in '0123456789abcdef' for c in digest)):
        raise ValueError('checkpoint SHA-256 is required')
    if type(checkpoint.get('step')) is not int or checkpoint['step']<=0:
        raise ValueError('trained checkpoint step is required')
    # Reuse the source/PTS/mask/hash contract, never change the real payload's
    # declared method to make an old player pretend it supports this model.
    adapter=copy.deepcopy(doc);adapter['reconstruction_method']='tcn_only'
    _validate(adapter,observations,observations_hash,video_path)
    normalization=doc.get('normalization')
    if not isinstance(normalization,dict):raise ValueError('explicit camera assumptions are required')
    _positive(normalization.get('focal_px'),'normalization.focal_px')
    _positive(normalization.get('reference_depth_m'),'normalization.reference_depth_m')


def build_real_video_player(reconstruction_path,observations_path,video_path,output_dir,*,
                            three_root,athlete_path,diagnostics_path=None,geometry_findings_path=None):
    """Build a new local package; use existing loopback serve-player command."""
    rec_path,obs_path,video_path=map(Path,(reconstruction_path,observations_path,video_path))
    output_dir,three_root,athlete_path=map(Path,(output_dir,three_root,athlete_path))
    if output_dir.exists() or output_dir.is_symlink():raise FileExistsError('player output already exists')
    if not video_path.is_file() or not 0<video_path.stat().st_size<=MAX_VIDEO_BYTES:
        raise ValueError('bounded local source video required')
    if not athlete_path.is_file() or not 0<athlete_path.stat().st_size<=32*1024*1024:
        raise ValueError('bounded local athlete GLB required')
    for name in THREE_FILES:
        p=three_root/name
        if not p.is_file() or p.stat().st_size>8*1024*1024:
            raise ValueError('missing or oversized three.js file: '+name)
    doc,rec_hash=_read_json(rec_path);observations,obs_hash=_read_json(obs_path)
    _validate_v2(doc,observations,obs_hash,video_path);_check_glb(athlete_path)
    diagnostic=None;diagnostic_hash=None
    if diagnostics_path is not None:
        diagnostic,diagnostic_hash=_read_json(diagnostics_path)
        if (diagnostic.get('schema_version')!='motion-lab-real-video-qa-v1'
                or diagnostic.get('observations_sha256')!=obs_hash
                or diagnostic.get('reconstruction_sha256')!=rec_hash):
            raise ValueError('diagnostic report does not match original observation/reconstruction hashes')
        if diagnostic.get('accuracy_verified') is not False:
            raise ValueError('an unlabelled real video cannot certify 3D accuracy')
    geometry=None;geometry_hash=None
    if geometry_findings_path is not None:
        geometry,geometry_hash=_read_json(geometry_findings_path)
        if (geometry.get('observations_sha256')!=obs_hash
                or geometry.get('reconstruction_sha256')!=rec_hash):
            raise ValueError('structural findings do not match original observation/reconstruction hashes')
        if geometry.get('accuracy_verified') is True:
            raise ValueError('descriptive geometry findings cannot certify actual 3D accuracy')
    view=copy.deepcopy(doc);view['real_video_diagnostics']=diagnostic
    view['real_video_geometry_findings']=geometry;view['viewer_geometry_summary']=_geometry_summary(geometry)
    n=doc['normalization'];source=doc['source']
    view['viewer_projection']=[project_frame(f,width=source['display_width'],height=source['display_height'],
        focal_px=n['focal_px'],reference_depth_m=n['reference_depth_m']) for f in doc['frames']]
    view['review_display']={'coordinate_mapping':'Native learned right-handed XYZ identity; determinant +1',
        'camera_view':'Virtual uncalibrated 3D inspection view, not a solved RGB camera',
        'raw_model_positions_changed':False,'accuracy_verified':False,
        'overlay':'Known assumed focal/depth; projected hip midpoint centered on observed pelvis; neck/head excluded'}
    payload=json.dumps(view,ensure_ascii=True,allow_nan=False,separators=(',',':'))
    if len(payload.encode())>64*1024*1024:raise ValueError('viewer payload exceeds 64MiB')
    safe=payload.replace('&',r'\u0026').replace('<',r'\u003c').replace('>',r'\u003e')
    template=Path(__file__).with_suffix('.html').read_text();rig=_display_rig()
    if template.count('__RECONSTRUCTION_JSON__')!=1 or template.count('__RIG_IMPLEMENTATION__')!=1:
        raise RuntimeError('real video player template changed')
    html=template.replace('__RECONSTRUCTION_JSON__',safe).replace('__RIG_IMPLEMENTATION__',rig)
    output_dir.parent.mkdir(parents=True,exist_ok=True)
    temporary=Path(tempfile.mkdtemp(prefix='.'+output_dir.name+'-',dir=output_dir.parent))
    try:
        for name in THREE_FILES:
            target=temporary/'vendor/three'/name;target.parent.mkdir(parents=True,exist_ok=True)
            shutil.copyfile(three_root/name,target)
        for source_path,name in ((rec_path,'reconstruction.json'),(obs_path,'observations.json'),
                                  (video_path,'video.mp4'),(athlete_path,'athlete.glb')):
            shutil.copyfile(source_path,temporary/name)
        if diagnostics_path is not None:shutil.copyfile(diagnostics_path,temporary/'diagnostics.json')
        if geometry_findings_path is not None:shutil.copyfile(geometry_findings_path,temporary/'geometry-findings.json')
        if (_hash(temporary/'reconstruction.json')!=rec_hash or _hash(temporary/'observations.json')!=obs_hash
                or _hash(temporary/'video.mp4')!=doc['source']['sha256']):
            raise ValueError('input changed during package copy')
        if diagnostic_hash and _hash(temporary/'diagnostics.json')!=diagnostic_hash:
            raise ValueError('diagnostic changed during package copy')
        if geometry_hash and _hash(temporary/'geometry-findings.json')!=geometry_hash:
            raise ValueError('structural findings changed during package copy')
        (temporary/'index.html').write_text(html)
        manifest={'schema_version':'motion-lab-player-v1','kind':'heldout-real-video-canonical-tcn-v2',
            'reconstruction_method':METHOD,'reconstruction_sha256':rec_hash,'observations_sha256':obs_hash,
            'video_sha256':doc['source']['sha256'],'athlete_sha256':_hash(temporary/'athlete.glb'),
            'checkpoint_sha256':doc['checkpoint']['sha256'],'checkpoint_step':doc['checkpoint']['step'],
            'accuracy_verified':False,'display_fit_changes_raw_reconstruction':False,
            'display_rig_sha256':hashlib.sha256(rig.encode()).hexdigest(),
            'implementation_sha256':_hash(Path(__file__)),
            'diagnostic_status':None if diagnostic is None else diagnostic.get('status'),
            'diagnostic_summary':_diagnostic_summary(diagnostic,('schema_version','status','passed',
                'consistency_passed','accuracy_verified','metrics','gates','thresholds')),
            'diagnostics_sha256':diagnostic_hash,'display':view['review_display'],
            'geometry_findings_sha256':geometry_hash,'geometry_summary':view['viewer_geometry_summary'],
            'network':'package files on literal loopback only; no upload',
            'files':{'index.html':_hash(temporary/'index.html')}}
        raw=json.dumps(manifest,ensure_ascii=False,indent=2)+'\n'
        if len(raw.encode())>64*1024:raise ValueError('bounded player manifest exceeded')
        (temporary/'manifest.json').write_text(raw)
        (temporary/'NOTICE.txt').write_text('three.js: MIT license in vendor/three/LICENSE.\n'
            'Court Athlete: MakeHuman CC0 base; authored display proportions, hands/feet/head conventions.\n'
            'Original source video rights remain with its owner. No 3D ground truth or upload is included.\n')
        if output_dir.exists() or output_dir.is_symlink():raise FileExistsError('output appeared during package build')
        os.rename(temporary,output_dir)
    finally:
        if temporary.exists():shutil.rmtree(temporary)
    return output_dir/'index.html'
