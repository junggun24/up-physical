"""Versioned floor RGB-only pipeline; old pipeline/source remains runnable."""
from __future__ import annotations
import copy,json,shutil
from pathlib import Path
import av,numpy as np,torch
from .mpi_inf_3dhp import digest
from .tracked_motion_training import load_training_checkpoint
from .tracked_motion_pipeline import public_pose_array
from .tracked_motion_evaluation import infer_feature_segments
from .video_geometry import inspect_video_geometry
from .floor_motion_data import load_floor_feature_cache,assert_frozen_frontend,SELECTION_SCHEMA
from .floor_motion_training import experiment_code_hashes

BUNDLE_SCHEMA='motion-lab-floor-motion-pipeline-v1'


def frontend_assets(freeze):
    assets={freeze['detector_model_path']:freeze['detector_asset_sha256']}
    for value in freeze.get('auxiliary_assets',{}).values():
        if set(value)!={'path','sha256'}:raise ValueError('explicit auxiliary frontend asset path/SHA required')
        assets[value['path']]=value['sha256']
    return assets


def freeze_floor_selection_bundle(training_report_path,bundle_dir):
    report_path=Path(training_report_path).resolve();report=json.loads(report_path.read_text())
    if report['final_test_evaluated'] is not False:raise ValueError('test-contaminated checkpoint selection forbidden')
    selected=report['selected'];checkpoint=Path(selected['checkpoint']).resolve()
    wire=torch.load(checkpoint,map_location='cpu',weights_only=True);metadata=wire['metadata']
    if metadata['code_sha256']!=experiment_code_hashes():raise ValueError('trained floor source changed')
    manifest_path=Path(metadata['supervised_manifest_path']);manifest=json.loads(manifest_path.read_text())
    if digest(manifest_path)!=metadata['supervised_manifest_sha256']:raise ValueError('trained source registry changed')
    subjects={s:sorted({c['subject_id'] for c in manifest['segments'] if c['split']==s}) for s in ('train','validation','test')}
    actual_val={c['subject_id'] for r in report['validation_records'] for c in r['validation']['clips']}
    if actual_val!=set(subjects['validation']) or actual_val&set(subjects['test']):raise ValueError('selection must use VAL people only')
    freeze=metadata['frontend_freeze']
    if freeze!=manifest['frontend_freeze']:raise ValueError('trained preprocessing freeze changed')
    baseline=manifest['baseline'];old=Path(baseline['bundle_path'])
    if digest(old/'bundle.json')!=baseline['bundle_sha256'] or digest(old/'model.pt')!=baseline['weights_sha256']:
        raise ValueError('predeclared old full-pipeline baseline changed')
    assets=frontend_assets(freeze)
    for path,sha in assets.items():
        if digest(path)!=sha:raise ValueError('frozen frontend asset changed')
    out=Path(bundle_dir);out.mkdir(parents=True,exist_ok=False);shutil.copyfile(checkpoint,out/'model.pt')
    (out/'tracking-config.json').write_text(json.dumps(freeze['config'],indent=2,sort_keys=True)+'\n')
    modules=metadata['code_sha256'];snapshot=out/'source-snapshot';snapshot.mkdir()
    for name in modules:shutil.copyfile(Path(__file__).with_name(name),snapshot/name)
    lock={'schema_version':SELECTION_SCHEMA,'selected_checkpoint':str((out/'model.pt').resolve()),
        'selected_checkpoint_sha256':digest(out/'model.pt'),'supervised_manifest_path':str(manifest_path.resolve()),
        'supervised_manifest_sha256':digest(manifest_path),'selection_used_test':False,'subject_splits':subjects,
        'training_report_sha256':digest(report_path),'selected_step':selected['step'],
        'validation_feasible':selected['feasible'],'diagnostic_only':not selected['feasible'],
        'baseline':baseline,'test_materialization_state':'source_only_sealed_no_feature_hashes_yet'}
    (out/'selection-lock.json').write_text(json.dumps(lock,indent=2)+'\n')
    bundle={'schema_version':BUNDLE_SCHEMA,'checkpoint_sha256':digest(out/'model.pt'),
        'selection_lock_sha256':digest(out/'selection-lock.json'),'tracking_config_sha256':digest(out/'tracking-config.json'),
        'frontend_freeze':freeze,'assets_sha256':assets,'module_sha256':modules,
        'model_inputs':['rgb','image_xy','confidence','valid_mask','frame_valid','relative_dt'],
        'external_frontend_features':'IMAGE2D_only_no_z_world3D_or_GT','output':'root_relative17joint_positions_Yup_metres',
        'public_missing_output':'NaN_with_false_validity_not_a_model_bias_avatar',
        'video_geometry':'upright_square_pixel_native16..4096_no_automatic_rotation_SAR_conversion',
        'commercial_use_allowed':False,'scope':'bounded_research_not_motion_capture_quality_certification'}
    (out/'bundle.json').write_text(json.dumps(bundle,indent=2)+'\n');return lock


class FloorMotionPipeline:
    def __init__(self,model,wire,bundle,root,device):
        self.model=model;self.statistics=wire['statistics'];self._bundle=bundle;self._root=root;self.device=device
        self.frontend_freeze=copy.deepcopy(bundle['frontend_freeze'])
        self.tracking_config=json.loads((root/'tracking-config.json').read_text())

    def predict_cache(self,manifest_path,*,output_dir=None):
        arrays,metadata=load_floor_feature_cache(manifest_path,verify_assets=True)
        assert_frozen_frontend(metadata,self.frontend_freeze)
        record=infer_feature_segments(self.model,[{'arrays':arrays,'fps':metadata['source_fps']}],device=self.device)[0]
        public=public_pose_array(record['raw_prediction'],record['emitted_mask'])
        result={'prediction_3d':public,'prediction_valid_mask':record['emitted_mask'],
            'source_frame_indices':arrays['source_frame_indices'],'timestamps_us':arrays['source_timestamps_us'],
            'tracking_frame_valid':arrays['frame_valid'],'tracking_state':arrays['tracking_state'],
            'quality_flags':arrays['quality_flags'],'bbox_xyxy':arrays['bbox_xyxy'],
            'crop_transform':arrays['crop_transform'],'native_size':arrays['native_size'],
            'insufficient_context_mask':~record['context_available'],'GT_available':False,
            'GT_camera_or_body_fit_used':False}
        if output_dir is not None:
            out=Path(output_dir);out.mkdir(parents=True,exist_ok=False)
            np.savez_compressed(out/'predictions.npz',**{k:v for k,v in result.items() if isinstance(v,np.ndarray)})
            summary={'schema_version':'motion-lab-floor-public-video-result-v1','source_video':metadata['source_video'],
                'source_video_sha256':metadata['source_video_sha256'],'tracking_cache_sha256':digest(manifest_path),
                'native_frames':len(public),'prediction_frame_coverage':float(record['emitted_mask'].mean()),
                'tracking_frame_coverage':float(arrays['frame_valid'].mean()),'GT_available':False,
                '3D_accuracy_metric_available':False,'clock_basis':metadata['clock_basis'],
                'bundle_sha256':digest(self._root/'bundle.json'),'current_missing_output_is_null':True}
            (out/'report.json').write_text(json.dumps(summary,indent=2)+'\n')
        return result

    def predict_video(self,video_path,cache_dir,*,output_dir=None,source_frame_indices=None,source_fps=None):
        from .person_tracking_floor import track_video_segment
        geometry=inspect_video_geometry(video_path)
        if source_frame_indices is None:
            with av.open(str(video_path)) as video:count=int(video.streams.video[0].frames)
            if not 1<=count<=2048:raise ValueError('bounded API requires explicit1..2048 native source interval')
            source_frame_indices=np.arange(count,dtype=np.int64)
        manifest=track_video_segment(video_path,source_frame_indices,cache_dir,
            model_path=self.frontend_freeze['detector_model_path'],source_fps=source_fps,config=self.tracking_config)
        result=self.predict_cache(manifest,output_dir=output_dir);result['video_geometry']=geometry
        if output_dir is not None:(Path(output_dir)/'video-geometry.json').write_text(json.dumps(geometry,indent=2)+'\n')
        return result


def load_floor_motion_pipeline(bundle_dir,*,device='cpu'):
    root=Path(bundle_dir).resolve();bundle=json.loads((root/'bundle.json').read_text())
    if bundle.get('schema_version')!=BUNDLE_SCHEMA:raise ValueError('unsupported floor pipeline bundle')
    for name,key in [('model.pt','checkpoint_sha256'),('selection-lock.json','selection_lock_sha256'),('tracking-config.json','tracking_config_sha256')]:
        if digest(root/name)!=bundle[key]:raise ValueError('frozen pipeline file changed: '+name)
    for path,sha in bundle['assets_sha256'].items():
        if digest(path)!=sha:raise ValueError('frozen frontend asset changed: '+path)
    if set(bundle['module_sha256'])!=set(experiment_code_hashes()):raise ValueError('incomplete transitive floor source binding')
    for name,sha in bundle['module_sha256'].items():
        if digest(Path(__file__).with_name(name))!=sha:raise ValueError('frozen floor pipeline source changed: '+name)
    if frontend_assets(bundle['frontend_freeze'])!=bundle['assets_sha256']:raise ValueError('frontend asset manifest differs from trained preprocessing')
    model,_,_,wire=load_training_checkpoint(root/'model.pt',device=device,resume=False)
    metadata=wire['metadata']
    if (metadata.get('frontend_freeze')!=bundle['frontend_freeze']
            or metadata.get('code_sha256')!=bundle['module_sha256']):
        raise ValueError('bundle preprocessing/source differs from the frozen trained checkpoint')
    if json.loads((root/'tracking-config.json').read_text())!=bundle['frontend_freeze']['config']:
        raise ValueError('public preprocessing configuration differs from trained checkpoint')
    lock=json.loads((root/'selection-lock.json').read_text())
    if (lock.get('schema_version')!=SELECTION_SCHEMA or lock.get('selection_used_test') is not False
            or lock.get('supervised_manifest_sha256')!=metadata.get('supervised_manifest_sha256')
            or lock.get('selected_checkpoint_sha256')!=bundle['checkpoint_sha256']):
        raise ValueError('checkpoint selection/source registry binding differs from bundle')
    return FloorMotionPipeline(model,wire,bundle,root,next(model.parameters()).device)
