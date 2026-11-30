"""Hash-bound RGB-only public pipeline; unknown pose is null, never model bias.

Video geometry is explicitly guarded. Current support is upright square-pixel
RGB at native HWC16..4096, not automatic rotation/SAR conversion or identity reID.
The external frontend supplies IMAGE2D only; own3D weights are learned separately.
"""
from __future__ import annotations

import importlib
import json
from pathlib import Path
import shutil

import av
import numpy as np
import torch

from .mpi_inf_3dhp import digest
from .tracked_motion_training import load_training_checkpoint
from .tracked_motion_data import load_feature_cache
from .tracked_motion_evaluation import infer_feature_segments
from .video_geometry import inspect_video_geometry

BUNDLE_SCHEMA='motion-lab-tracked-motion-pipeline-v1'


def public_pose_array(internal,emitted):
    value=np.asarray(internal,dtype=np.float32).copy();mask=np.asarray(emitted,bool)
    if value.shape!=(len(mask),17,3) or not np.isfinite(value[mask]).all():
        raise ValueError('finite observed poses with explicit image-only emit mask required')
    value[~mask]=np.nan
    return value


def freeze_selection_bundle(training_report_path,bundle_dir):
    """Freeze VAL-only selection and every preprocessing component before S5."""
    report_path=Path(training_report_path).resolve();report=json.loads(report_path.read_text())
    if report['final_test_evaluated'] is not False:raise ValueError('final-test-contaminated selection is forbidden')
    selected=report['selected'];checkpoint=Path(selected['checkpoint']).resolve()
    wire=torch.load(checkpoint,map_location='cpu',weights_only=True)
    for name,sha in wire['metadata']['code_sha256'].items():
        if digest(Path(__file__).with_name(name))!=sha:raise ValueError('trained checkpoint code differs from current pipeline: '+name)
    manifest_path=Path(wire['metadata']['supervised_manifest_path'])
    if digest(manifest_path)!=wire['metadata']['supervised_manifest_sha256']:raise ValueError('supervised registry changed before selection freeze')
    manifest=json.loads(manifest_path.read_text());subjects={s:sorted({c['subject_id'] for c in manifest['segments'] if c['split']==s}) for s in ('train','validation','test')}
    validation_subjects={c['subject_id'] for r in report['validation_records'] for c in r['validation']['clips']}
    if validation_subjects!=set(subjects['validation']) or validation_subjects&set(subjects['test']):
        raise ValueError('selection must use validation people only')
    train_spec=next(c for c in manifest['segments'] if c['split']=='train')
    frontend=json.loads(Path(train_spec['tracking_manifest_path']).read_text())
    schema=frontend['schema_version']
    backend={'motion-lab-image-person-tracking-cache-v1':'person_tracking',
             'motion-lab-image-person-tracking-cache-v2':'person_tracking_temporal'}.get(schema)
    if backend is None:raise ValueError('unsupported frozen IMAGE2D frontend')
    out=Path(bundle_dir);out.mkdir(parents=True,exist_ok=False)
    shutil.copyfile(checkpoint,out/'model.pt')
    (out/'tracking-config.json').write_text(json.dumps(frontend['config'],indent=2,sort_keys=True)+'\n')
    source_names=['tracked_motion_model.py','tracked_motion_data.py','tracked_motion_training.py',
        'tracked_motion_evaluation.py','tracked_motion_pipeline.py','video_geometry.py','person_tracking.py',
        'structured_body.py','runtime.py','mpi_inf_3dhp.py','rgb_dataset.py']
    if backend=='person_tracking_temporal':source_names.append('person_tracking_temporal.py')
    modules={n:digest(Path(__file__).with_name(n)) for n in source_names}
    snapshot=out/'source-snapshot';snapshot.mkdir()
    for name in source_names:shutil.copyfile(Path(__file__).with_name(name),snapshot/name)
    lock={'schema_version':'motion-lab-tracked-selection-lock-v1','selected_checkpoint':str((out/'model.pt').resolve()),
        'selected_checkpoint_sha256':digest(out/'model.pt'),'supervised_manifest_path':str(manifest_path),
        'supervised_manifest_sha256':digest(manifest_path),'selection_used_test':False,
        'subject_splits':subjects,'training_report_sha256':digest(report_path),'selected_step':selected['step'],
        'validation_feasible':selected['feasible'],'diagnostic_only':not selected['feasible']}
    (out/'selection-lock.json').write_text(json.dumps(lock,indent=2)+'\n')
    bundle={'schema_version':BUNDLE_SCHEMA,'checkpoint_sha256':digest(out/'model.pt'),
        'selection_lock_sha256':digest(out/'selection-lock.json'),'tracking_config_sha256':digest(out/'tracking-config.json'),
        'frontend_backend':backend,'frontend_cache_schema':schema,'frontend_code_sha256':frontend['frontend_code_sha256'],
        'detector_model_path':frontend['detector_model_path'],'detector_asset_sha256':frontend['detector_asset_sha256'],
        'module_sha256':modules,'native_video_geometry':'upright_square_pixels16..4096_no_auto_rotation_or_SAR_correction',
        'model_inputs':['rgb','image_xy','confidence','valid_mask','frame_valid','relative_dt'],
        'external2D_not_3D_teacher':True,'MP_world3D_or_image_z_used':False,
        'output':'root_relative_camera_RH_Yup_metres_fixed_TRAIN_reference_body_missing_current_NULL',
        'window_size':9,'stride':4,'minimum_observed_context':5,'maximum_soft_missing':3,
        'commercial_use_allowed':False,'scope':'bounded_research_not_commercial_motion_capture_certification'}
    (out/'bundle.json').write_text(json.dumps(bundle,indent=2)+'\n')
    return lock


class TrackedMotionPipeline:
    def __init__(self,model,wire,bundle,root,device):
        self.model=model;self.statistics=wire['statistics'];self._bundle=bundle;self._root=root;self.device=device
        self.tracking_config=json.loads((root/'tracking-config.json').read_text())

    def predict_cache(self,manifest_path,*,output_dir=None):
        arrays,metadata=load_feature_cache(manifest_path,verify_assets=True)
        if (metadata['schema_version']!=self._bundle['frontend_cache_schema']
                or metadata['frontend_code_sha256']!=self._bundle['frontend_code_sha256']
                or metadata['detector_asset_sha256']!=self._bundle['detector_asset_sha256']
                or metadata['config']!=self.tracking_config):raise ValueError('tracking cache differs from frozen trained input pipeline')
        segment={'arrays':arrays,'fps':metadata['source_fps']}
        record=infer_feature_segments(self.model,[segment],device=self.device)[0]
        public=public_pose_array(record['raw_prediction'],record['emitted_mask'])
        result={'prediction_3d':public,'prediction_valid_mask':record['emitted_mask'],
            'source_frame_indices':arrays['source_frame_indices'],'timestamps_us':arrays['source_timestamps_us'],
            'tracking_frame_valid':arrays['frame_valid'],'tracking_state':arrays['tracking_state'],
            'quality_flags':arrays['quality_flags'],'bbox_xyxy':arrays['bbox_xyxy'],
            'crop_transform':arrays['crop_transform'],'native_size':arrays['native_size'],
            'insufficient_context_mask':~record['context_available'],'GT_available':False,
            'camera_or_body_or_GT_fit_used':False}
        if output_dir is not None:
            out=Path(output_dir);out.mkdir(parents=True,exist_ok=False)
            np.savez_compressed(out/'predictions.npz',**{k:v for k,v in result.items() if isinstance(v,np.ndarray)})
            summary={'schema_version':'motion-lab-tracked-public-video-result-v1','source_video':metadata['source_video'],
                'source_video_sha256':metadata['source_video_sha256'],'tracking_cache_manifest':str(Path(manifest_path).resolve()),
                'tracking_cache_sha256':digest(manifest_path),'native_frame_count':len(public),
                'prediction_frame_coverage':float(record['emitted_mask'].mean()),
                'tracking_frame_coverage':float(arrays['frame_valid'].mean()),'GT_available':False,
                '3D_accuracy_metric_available':False,'missing_output_is_null_not_model_bias_pose':True,
                'source_clock_policy':metadata['clock_basis'],'bundle_sha256':digest(self._root/'bundle.json')}
            (out/'report.json').write_text(json.dumps(summary,indent=2)+'\n')
        return result

    def predict_video(self,video_path,cache_dir,*,output_dir=None,source_frame_indices=None,source_fps=None):
        geometry=inspect_video_geometry(video_path)
        if source_frame_indices is None:
            with av.open(str(video_path)) as video:count=int(video.streams.video[0].frames)
            if not 1<=count<=2048:raise ValueError('bounded research API needs explicit1..2048 source-frame interval')
            source_frame_indices=np.arange(count,dtype=np.int64)
        backend=importlib.import_module('.'+self._bundle['frontend_backend'],__package__)
        manifest=backend.track_video_segment(video_path,source_frame_indices,cache_dir,
            model_path=self._bundle['detector_model_path'],source_fps=source_fps,config=self.tracking_config)
        result=self.predict_cache(manifest,output_dir=output_dir)
        if output_dir is not None:
            (Path(output_dir)/'video-geometry.json').write_text(json.dumps(geometry,indent=2)+'\n')
        result['video_geometry']=geometry
        return result


def load_tracked_motion_pipeline(bundle_dir,*,device='cpu'):
    root=Path(bundle_dir).resolve();bundle=json.loads((root/'bundle.json').read_text())
    if bundle.get('schema_version')!=BUNDLE_SCHEMA:raise ValueError('unsupported own tracked3D pipeline bundle')
    for name,key in [('model.pt','checkpoint_sha256'),('selection-lock.json','selection_lock_sha256'),
                     ('tracking-config.json','tracking_config_sha256')]:
        if digest(root/name)!=bundle[key]:raise ValueError('frozen tracked pipeline asset changed: '+name)
    for name,sha in bundle['module_sha256'].items():
        if digest(Path(__file__).with_name(name))!=sha:raise ValueError('frozen pipeline code changed; use source snapshot: '+name)
    if digest(bundle['detector_model_path'])!=bundle['detector_asset_sha256']:raise ValueError('external IMAGE2D detector asset changed')
    model,_,_,wire=load_training_checkpoint(root/'model.pt',device=device,resume=False)
    return TrackedMotionPipeline(model,wire,bundle,root,next(model.parameters()).device)
