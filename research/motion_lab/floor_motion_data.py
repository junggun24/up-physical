"""Phase-aware floor-frontend data join; historical tracked modules stay intact.

All source intervals are committed before tracking. Only TRAIN/VAL feature
hashes exist at training time. S8 caches must be materialized under a separate
selection-bound registry after the checkpoint is frozen. GT remains confined
to separately returned labels, statistics and scoring.
"""
from __future__ import annotations
import copy,json
from pathlib import Path
import numpy as np
from .mpi_inf_3dhp import digest
from .tracked_motion_data import (TrackedPoseDataset,validate_registry,tracking_window_spans,
    _pose_table,_targets_from_camera_points)

DATA_SCHEMA='motion-lab-floor-supervised-manifest-v1'
TEST_REGISTRY_SCHEMA='motion-lab-floor-test-materialization-v1'
SELECTION_SCHEMA='motion-lab-floor-selection-lock-v1'
IDENTITY=('segment_id','subject_id','capture_id','split','source_video_sha256','annotation_sha256',
    'camera_id','fps','frame_start','frame_stop','source_video_frame_count')


def _cache_ref(path,sha):
    if (not isinstance(path,str) or not path or not isinstance(sha,str) or len(sha)!=64
            or any(c not in '0123456789abcdef' for c in sha)):
        raise ValueError('actual materialized cache path and SHA256 required')


def resolve_split_specs(wire,*,manifest_sha256,split,frozen_selection_path=None,test_registry_path=None):
    if wire.get('schema_version')!=DATA_SCHEMA:raise ValueError('floor source join schema mismatch')
    validate_registry(wire['segments'])
    for spec in wire['segments']:
        if spec['split']=='test':
            if (spec.get('feature_state')!='source_only_sealed'
                    or any('tracking_manifest' in k for k in spec)):
                raise ValueError('sealed final sources must not contain early or fabricated feature references')
        elif spec.get('feature_state')!='materialized':raise ValueError('TRAIN/VAL real features must be materialized')
        else:_cache_ref(spec.get('tracking_manifest_path'),spec.get('tracking_manifest_sha256'))
    if split not in ('train','validation','test'):raise ValueError('explicit floor dataset split required')
    selected=copy.deepcopy([s for s in wire['segments'] if s['split']==split])
    if not selected:raise ValueError('selected floor split has no segments')
    if split!='test':return selected
    if frozen_selection_path is None:raise ValueError('final source features require frozen validation-only selection')
    lock_path=Path(frozen_selection_path);lock=json.loads(lock_path.read_text())
    if (lock.get('schema_version')!=SELECTION_SCHEMA or lock.get('supervised_manifest_sha256')!=manifest_sha256
            or lock.get('selection_used_test') is not False
            or digest(lock['selected_checkpoint'])!=lock.get('selected_checkpoint_sha256')):
        raise ValueError('final selection lock binding changed')
    if test_registry_path is None:raise ValueError('post-selection test materialization registry required')
    registry=json.loads(Path(test_registry_path).read_text())
    if (registry.get('schema_version')!=TEST_REGISTRY_SCHEMA
            or registry.get('supervised_manifest_sha256')!=manifest_sha256
            or registry.get('selection_lock_sha256')!=digest(lock_path)
            or registry.get('frontend_freeze')!=wire['frontend_freeze'] or registry.get('baseline')!=wire['baseline']):
        raise ValueError('test materialization selection/frontend/baseline binding changed')
    rows=registry.get('segments',[])
    materialized={s['segment_id']:s for s in rows}
    if len(materialized)!=len(rows) or set(materialized)!={s['segment_id'] for s in selected}:
        raise ValueError('exact frozen final source interval identities required')
    for spec in selected:
        row=materialized[spec['segment_id']]
        if any(row.get(k)!=spec[k] for k in IDENTITY):raise ValueError('test source interval or identity changed')
        for prefix in ('new','old'):
            path=row.get(prefix+'_tracking_manifest_path');sha=row.get(prefix+'_tracking_manifest_sha256')
            _cache_ref(path,sha)
            if digest(path)!=sha:raise ValueError('actual paired test cache manifest changed')
        spec.update(tracking_manifest_path=row['new_tracking_manifest_path'],
            tracking_manifest_sha256=row['new_tracking_manifest_sha256'],feature_state='materialized_after_selection')
    return selected


def load_floor_feature_cache(path,*,verify_assets=True):
    from .person_tracking_floor import load_tracking_cache
    return load_tracking_cache(path,verify_assets=verify_assets)


def validate_source_cache(arrays,metadata,spec):
    """Apply to BOTH paired pipelines; a valid cache can still be the wrong clip."""
    ids=np.asarray(arrays['source_frame_indices']);times=np.asarray(arrays['source_timestamps_us'])
    expected=np.arange(spec['frame_start'],spec['frame_stop'],dtype=np.int64)
    clock=np.rint(expected*1e6/spec['fps']).astype(np.int64)
    if (metadata['source_video_sha256']!=spec['source_video_sha256'] or metadata['source_fps']!=spec['fps']
            or not np.array_equal(ids,expected) or not np.array_equal(times,clock)):
        raise ValueError('paired cache source, original interval or nominal clock differs from frozen specification')


def assert_frozen_frontend(metadata,freeze):
    if (metadata['schema_version']!=freeze['cache_schema'] or metadata['config']!=freeze['config']
            or metadata['frontend_code_sha256']!=freeze['frontend_code_sha256']
            or metadata['detector_asset_sha256']!=freeze['detector_asset_sha256']
            or metadata['tracking_core_code_sha256']!=freeze['tracking_core_code_sha256']
            or metadata['temporal_code_sha256']!=freeze['temporal_code_sha256']
            or metadata.get('global_person_tracking_code_sha256')!=freeze['global_person_tracking_code_sha256']
            or metadata.get('person_detection_yolox_code_sha256')!=freeze['person_detection_yolox_code_sha256']
            or metadata.get('auxiliary_assets',{})!=freeze.get('auxiliary_assets',{})):
        raise ValueError('floor cache differs from frozen RGB-only frontend/config/assets')


class FloorTrackedPoseDataset(TrackedPoseDataset):
    """New source-phase initializer; inherits unchanged six-input lazy batching."""
    def __init__(self,manifest_path,*,split,window_size=9,stride=4,allow_research_only=False,
                 frozen_selection_path=None,test_registry_path=None):
        if allow_research_only is not True:raise ValueError('explicit research-only license opt-in required')
        path=Path(manifest_path).resolve();wire=json.loads(path.read_text());sha=digest(path)
        selected=resolve_split_specs(wire,manifest_sha256=sha,split=split,
            frozen_selection_path=frozen_selection_path,test_registry_path=test_registry_path)
        self.registry=validate_registry(wire['segments']);self.manifest_path=path;self.manifest_sha256=sha
        self.frontend_freeze=copy.deepcopy(wire['frontend_freeze']);self.baseline=copy.deepcopy(wire['baseline'])
        if split=='test':
            self.frozen_selection_path=str(Path(frozen_selection_path).resolve())
            self.test_registry_path=str(Path(test_registry_path).resolve())
        self.segments=[];self.windows=[];tables={};rgb_bytes=0
        for spec in selected:
            cache_path=Path(spec['tracking_manifest_path'])
            if digest(cache_path)!=spec['tracking_manifest_sha256']:raise ValueError('floor cache manifest changed')
            arrays,metadata=load_floor_feature_cache(cache_path,verify_assets=True)
            assert_frozen_frontend(metadata,self.frontend_freeze)
            if metadata['source_video_sha256']!=spec['source_video_sha256'] or metadata['test_detector_injected']:
                raise ValueError('original source RGB or real frontend provenance mismatch')
            ids=arrays['source_frame_indices'];expected=np.arange(spec['frame_start'],spec['frame_stop'])
            validate_source_cache(arrays,metadata,spec)
            annotation=Path(spec['annotation_path'])
            if digest(annotation)!=spec['annotation_sha256']:raise ValueError('source annotations changed')
            if spec['annotation_sha256'] not in tables:tables[spec['annotation_sha256']]=_pose_table(annotation,spec['camera_id'])
            frames,table=tables[spec['annotation_sha256']];rows=np.searchsorted(frames,ids)
            if (rows>=len(frames)).any() or not np.array_equal(frames[rows],ids):raise ValueError('selected GT row missing')
            target,mask=_targets_from_camera_points(table[rows]);times=arrays['source_timestamps_us']
            spans=tracking_window_spans(ids,times,arrays['frame_valid'],arrays['tracking_state'],
                window_size,stride,1.5e6/spec['fps'])
            si=len(self.segments);rgb_bytes+=arrays['rgb_uint8'].nbytes
            if rgb_bytes>1024**3:raise ValueError('per-frame uint8 RGB cache exceeds1GiB')
            self.segments.append({**spec,'arrays':arrays,'target':target,'target_mask':mask,
                'source_frame_indices':ids,'times':times,'tracking_metadata':metadata})
            self.windows.extend((si,start,stop) for start,stop in spans)
        self.split=split;self.window_size=window_size;self.stride=stride;self.rgb_cache_bytes=rgb_bytes
        if split=='train' and not self.windows:raise ValueError('no image-only temporal TRAIN contexts')
