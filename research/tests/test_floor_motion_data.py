"""Authored registry fixtures check sealing/identity, not benchmark accuracy."""
import json,tempfile,unittest
from pathlib import Path
from research.motion_lab.mpi_inf_3dhp import digest
from research.motion_lab.floor_motion_data import resolve_split_specs,validate_source_cache,DATA_SCHEMA,TEST_REGISTRY_SCHEMA,SELECTION_SCHEMA


class FloorPhaseContractTests(unittest.TestCase):
    def test_cache_binding_includes_global_person_and_RGB_flow_source(self):
        from research.motion_lab.floor_motion_data import assert_frozen_frontend
        freeze={'cache_schema':'motion-lab-image-person-tracking-cache-v3','config':{},
            'frontend_code_sha256':'a'*64,'temporal_code_sha256':'b'*64,'tracking_core_code_sha256':'c'*64,
            'detector_asset_sha256':'d'*64,'global_person_tracking_code_sha256':'e'*64,
            'person_detection_yolox_code_sha256':'9'*64}
        metadata={**freeze,'schema_version':freeze['cache_schema'],'global_person_tracking_code_sha256':'f'*64}
        with self.assertRaisesRegex(ValueError,'frozen|frontend'):
            assert_frozen_frontend(metadata,freeze)
        metadata['global_person_tracking_code_sha256']=freeze['global_person_tracking_code_sha256']
        metadata['person_detection_yolox_code_sha256']='8'*64
        with self.assertRaisesRegex(ValueError,'frozen|frontend'):
            assert_frozen_frontend(metadata,freeze)

    def test_actual_old_and_new_cache_must_match_exact_source_ids_fps_and_times(self):
        import numpy as np
        spec=self.wire()['segments'][-1]
        arrays={'source_frame_indices':np.arange(10,30),'source_timestamps_us':np.arange(10,30)*40000}
        metadata={'source_video_sha256':spec['source_video_sha256'],'source_fps':25}
        validate_source_cache(arrays,metadata,spec)
        for wrong in ['source','fps','ids','times']:
            a={k:v.copy() for k,v in arrays.items()};m=dict(metadata)
            if wrong=='source':m['source_video_sha256']='f'*64
            elif wrong=='fps':m['source_fps']=50
            elif wrong=='ids':a['source_frame_indices']+=1
            else:a['source_timestamps_us']+=40000
            with self.assertRaisesRegex(ValueError,'source|interval|clock'):
                validate_source_cache(a,m,spec)

    def wire(self):
        specs=[]
        for i,(subject,split) in enumerate([('S1','train'),('S7','validation'),('S8','test')]):
            spec={'segment_id':subject+'q1','subject_id':subject,'capture_id':subject+'Seq1','split':split,
                'source_video_sha256':str(i+1)*64,'annotation_sha256':str(i+4)*64,'camera_id':0,'fps':25,
                'frame_start':10,'frame_stop':30,'source_video_frame_count':100,
                'feature_state':'source_only_sealed' if split=='test' else 'materialized'}
            if split!='test':spec.update(tracking_manifest_path=subject+'.json',tracking_manifest_sha256='a'*64)
            specs.append(spec)
        return {'schema_version':DATA_SCHEMA,'segments':specs,'frontend_freeze':{'config':{'fixture':True},
            'frontend_code_sha256':'b'*64},'baseline':{'bundle_sha256':'c'*64,'weights_sha256':'d'*64}}

    def test_train_resolution_never_materializes_or_needs_a_test_cache(self):
        wire=self.wire();selected=resolve_split_specs(wire,manifest_sha256='e'*64,split='train')
        self.assertEqual([s['subject_id'] for s in selected],['S1'])
        self.assertNotIn('tracking_manifest_path',wire['segments'][-1])
        with self.assertRaisesRegex(ValueError,'selection'):
            resolve_split_specs(wire,manifest_sha256='e'*64,split='test')

    def test_test_materialization_is_bound_to_selection_raw_intervals_and_actual_cache_hashes(self):
        wire=self.wire()
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);weights=root/'weights';weights.write_bytes(b'authored no-model fixture')
            lock=root/'selection.json';lock.write_text(json.dumps({'schema_version':SELECTION_SCHEMA,
                'supervised_manifest_sha256':'e'*64,'selection_used_test':False,
                'selected_checkpoint':str(weights),'selected_checkpoint_sha256':digest(weights)}))
            cache=root/'new.json';cache.write_text('authored cache header fixture')
            old=root/'old.json';old.write_text('authored old cache header fixture')
            materialized={**wire['segments'][-1],'new_tracking_manifest_path':str(cache),
                'new_tracking_manifest_sha256':digest(cache),'old_tracking_manifest_path':str(old),
                'old_tracking_manifest_sha256':digest(old)}
            registry={'schema_version':TEST_REGISTRY_SCHEMA,'supervised_manifest_sha256':'e'*64,
                'selection_lock_sha256':digest(lock),'frontend_freeze':wire['frontend_freeze'],
                'baseline':wire['baseline'],'segments':[materialized]}
            path=root/'test.json';path.write_text(json.dumps(registry))
            resolved=resolve_split_specs(wire,manifest_sha256='e'*64,split='test',
                frozen_selection_path=lock,test_registry_path=path)
            self.assertEqual(resolved[0]['tracking_manifest_path'],str(cache))
            self.assertNotIn('tracking_manifest_path',wire['segments'][-1])
            registry['segments'][0]['frame_start']=11;path.write_text(json.dumps(registry))
            with self.assertRaisesRegex(ValueError,'interval|identity'):
                resolve_split_specs(wire,manifest_sha256='e'*64,split='test',
                    frozen_selection_path=lock,test_registry_path=path)
            registry['segments'][0]['frame_start']=10;registry['selection_lock_sha256']='f'*64
            path.write_text(json.dumps(registry))
            with self.assertRaisesRegex(ValueError,'selection|binding'):
                resolve_split_specs(wire,manifest_sha256='e'*64,split='test',
                    frozen_selection_path=lock,test_registry_path=path)

    def test_sealed_source_specs_cannot_smuggle_early_feature_hashes(self):
        wire=self.wire();wire['segments'][-1]['tracking_manifest_sha256']=None
        with self.assertRaisesRegex(ValueError,'sealed'):
            resolve_split_specs(wire,manifest_sha256='e'*64,split='train')

    def test_new_frontend_dispatch_cannot_enable_synthetic_training_cache(self):
        import contextlib
        from research.tests import test_person_tracking as fixtures
        from research.tests.test_person_tracking_floor import ClockDetector
        from research.motion_lab import person_tracking_floor as floor
        from research.motion_lab.floor_motion_data import load_floor_feature_cache
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);video=fixtures.TrackingTests().fixture_video(root)
            asset=root/'fixture.task';asset.write_bytes(b'authored fixture only')
            def factory(path,config):
                backend=floor.FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),
                    fixtures.image_only_detector,config,person_detector=lambda rgb:[
                        {'category':'person','score':1.,'bbox_xyxy':[0,0,rgb.shape[1],rgb.shape[0]]}])
                return contextlib.nullcontext(backend)
            manifest=floor.track_video_segment(video,list(range(9)),root/'cache',model_path=asset,
                source_fps=25,detector_factory=factory)
            with self.assertRaisesRegex(ValueError,'test detector'):
                load_floor_feature_cache(manifest)


if __name__=='__main__':unittest.main()
