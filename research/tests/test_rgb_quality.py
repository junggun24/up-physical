"""RGB-only white-flash repair and immutable native-inference binding."""
import copy
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import numpy as np
import torch

from research.motion_lab.rgb_quality import (
    RGBQualityDataset, make_quality_config, repair_rgb_window,
    write_rgb_quality_bundle, load_rgb_quality_bundle,
)
from research.motion_lab.rgb_recovery import FixedROIDataset, make_preprocessing, load_recovery_bundle
from research.motion_lab.rgb_training import TinyRGBMotionModel, CHECKPOINT_SCHEMA
from research.motion_lab.structured_body import RIG_SCHEMA, default_offsets


class _Labels:
    def __init__(self,offset=0):self.offset=offset
    def __len__(self):return 2
    def __getitem__(self,index):
        return {'rgb':torch.zeros(5,3,16,16),'joints_3d_root_relative':torch.full((5,17,3),float(index+self.offset)),
            'root_relative_mask':torch.ones(5,17,dtype=torch.bool),'video_timestamps_us':torch.arange(index,index+5)*40000,
            'source_frame_indices':torch.arange(index,index+5)+200+self.offset,'decoded_pts':torch.arange(index,index+5),
            'raw_source_hashes_json':json.dumps(['a'*64]),'capture_id':'same-capture','subject_group_id':'same-person',
            'joint_definition':'fixture','split':'train','synthetic_fixture':True}


class RGBQualityTests(unittest.TestCase):
    def preprocessing(self):
        return make_preprocessing(native_size=(64,64),roi_xyxy=(8,8,56,56),image_size=(16,16),window_size=5)

    def window(self,values):
        return np.stack([np.full((8,8,3),v,np.uint8) for v in values])

    def roi_dataset(self,offset=0):
        # An E1 fixture with audited-style unchanged fields, no target-driven crop.
        result=object.__new__(FixedROIDataset);result.base=_Labels(offset);result.windows=[(0,5),(1,6)]
        rgb=np.stack([np.full((16,16,3),v,np.uint8) for v in [0,40,255,120,160,200]])
        result.rgb=torch.from_numpy(rgb).permute(0,3,1,2).float()/255
        result.preprocessing=self.preprocessing();result.audits=[{'paired_gate_passed':False,'published_temporal_pair_passed':True}]
        result.identity_checks={'targets_unchanged':True}
        return result

    def checkpoint(self,root):
        model=TinyRGBMotionModel()
        torch.save({'schema_version':CHECKPOINT_SCHEMA,'rig_schema':RIG_SCHEMA,'config':model.config,
            'state_dict':model.state_dict(),'fixed_offsets_m':default_offsets(),'metadata':{}},root/'checkpoint.pt')

    def test_unchanged_valid_window_is_exact_copy_and_cannot_modify_source(self):
        source=self.window([0,40,80,120,160]);before=source.copy()
        actual,flags=repair_rgb_window(source)
        np.testing.assert_array_equal(source,before);np.testing.assert_array_equal(actual,source)
        self.assertFalse(any(flags['bad_frames']));self.assertEqual(flags['state'],'unchanged')
        actual[0]=255;np.testing.assert_array_equal(source,before)

    def test_middle_flash_is_interpolated_only_from_neighboring_rgb(self):
        source=self.window([0,40,255,120,160]);actual,flags=repair_rgb_window(source)
        self.assertTrue((actual[2]==80).all());self.assertEqual(flags['bad_frames'],[False,False,True,False,False])
        self.assertEqual(flags['repair_neighbors'][0]['left_valid_frame'],1)
        self.assertEqual(flags['repair_neighbors'][0]['right_valid_frame'],3)
        self.assertFalse(flags['target_input_used']);self.assertFalse(flags['frame_index_input_used'])
        with self.assertRaises(TypeError):repair_rgb_window(source,target=np.ones((5,17,3)))
        with self.assertRaises(TypeError):repair_rgb_window(source,source_frame_indices=[1,2,3,4,5])

    def test_multiple_flashes_use_linear_distance_and_endpoints_nearest_valid(self):
        actual,_=repair_rgb_window(self.window([0,255,255,90,120]))
        self.assertTrue((actual[1]==30).all());self.assertTrue((actual[2]==60).all())
        actual,_=repair_rgb_window(self.window([255,40,80,120,255]))
        self.assertTrue((actual[0]==40).all());self.assertTrue((actual[4]==120).all())
        actual,_=repair_rgb_window(self.window([0,255,1,4,8]))
        self.assertTrue((actual[1]==1).all()) # Explicit uint8 half-up rounding.

    def test_predicate_requires_all_three_frozen_conditions(self):
        source=self.window([0,249,250,255,20]);source[3,:,:,2]=249
        actual,flags=repair_rgb_window(source)
        self.assertEqual(flags['bad_frames'],[False,False,True,False,False])
        # A high mean and >=99% white pixels still fails low-variance condition.
        source=np.full((5,100,100,3),255,np.uint8);source[:,:1,:]=0
        _,flags=repair_rgb_window(source)
        self.assertFalse(any(flags['bad_frames']))
        self.assertTrue(all(x['white_pixel_fraction']>=.99 for x in flags['frame_statistics']))

    def test_all_bad_window_and_invalid_inputs_fail(self):
        with self.assertRaisesRegex(ValueError,'all.*bad'):repair_rgb_window(self.window([255]*5))
        with self.assertRaises(ValueError):repair_rgb_window(np.zeros((4,8,8,3),np.uint8))
        with self.assertRaises(ValueError):repair_rgb_window(np.zeros((5,8,8,3),np.float32))
        config=make_quality_config();config['normalized_mean_min']=.5
        with self.assertRaises(ValueError):repair_rgb_window(self.window([0]*5),config)

    def test_wrapper_preserves_every_non_rgb_field_and_labels_cannot_affect_repair(self):
        base=self.roi_dataset();before=base.rgb.clone();wrapped=RGBQualityDataset(base)
        other=RGBQualityDataset(self.roi_dataset(offset=1000))
        self.assertEqual(wrapped.windows,base.windows);self.assertEqual(len(wrapped),len(base))
        for i in range(len(base)):
            a,b=base[i],wrapped[i]
            for key,value in a.items():
                if key=='rgb':continue
                if torch.is_tensor(value):self.assertTrue(torch.equal(value,b[key]),key)
                else:self.assertEqual(value,b[key],key)
            self.assertTrue(torch.equal(b['rgb'],other[i]['rgb']))
            self.assertIn('rgb_quality',b);self.assertEqual(b['rgb_quality']['state'],'repaired')
        self.assertTrue(torch.equal(base.rgb,before));self.assertTrue(all(wrapped.identity_checks.values()))
        self.assertEqual(wrapped.source_rgb_cache_hashes['before'],wrapped.source_rgb_cache_hashes['after'])
        changed=wrapped.quality_config;changed['normalized_mean_min']=0
        self.assertEqual(wrapped.quality_config['normalized_mean_min'],.98)
        with self.assertRaises(ValueError):RGBQualityDataset(_Labels())

    def test_wrapper_detects_source_rgb_cache_mutation_during_preprocessing(self):
        base=self.roi_dataset();original=repair_rgb_window
        def mutating_repair(frames,quality=None):
            base.rgb[0]=base.rgb[1].clone()
            return original(frames,quality)
        with mock.patch('research.motion_lab.rgb_quality.repair_rgb_window',side_effect=mutating_repair):
            with self.assertRaisesRegex(ValueError,'source RGB cache'):
                RGBQualityDataset(base)

    def test_quality_bundle_native_prediction_has_flags_and_rejects_old_loader(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.checkpoint(root);write_rgb_quality_bundle(root,self.preprocessing())
            self.assertFalse((root/'recovery-bundle.json').exists())
            with self.assertRaises((FileNotFoundError,ValueError)):load_recovery_bundle(root)
            predictor=load_rgb_quality_bundle(root)
            frames=np.zeros((5,64,64,3),np.uint8);frames[2]=255
            result=predictor.predict_native_rgb_with_quality(frames)
            self.assertEqual(tuple(result['prediction_3d'].shape),(5,17,3));self.assertTrue(torch.isfinite(result['prediction_3d']).all())
            self.assertEqual(result['rgb_quality']['bad_frames'],[False,False,True,False,False])
            self.assertTrue(torch.equal(result['prediction_3d'],predictor.predict_native_rgb(frames)))
            for invalid in [np.zeros((5,16,16,3),np.uint8),np.zeros((4,64,64,3),np.uint8),np.zeros((5,64,64,3),np.float32)]:
                with self.assertRaises(ValueError):predictor.predict_native_rgb(invalid)
            with self.assertRaises(TypeError):predictor.predict_native_rgb(frames,target=torch.zeros(5,17,3))
            with self.assertRaisesRegex(ValueError,'all.*bad'):predictor.predict_native_rgb(np.full_like(frames,255))
            c=predictor.preprocessing;c['native_size']=[16,16]
            q=predictor.quality_config;q['normalized_mean_min']=0
            self.assertEqual(predictor.preprocessing['native_size'],[64,64]);self.assertEqual(predictor.quality_config['normalized_mean_min'],.98)
            with self.assertRaises(FileExistsError):write_rgb_quality_bundle(root,self.preprocessing())

    def test_bundle_rejects_config_checkpoint_schema_and_module_hash_tampering(self):
        for case in ['quality','crop','checkpoint','schema','module']:
            with self.subTest(case=case),tempfile.TemporaryDirectory() as t:
                root=Path(t);self.checkpoint(root);write_rgb_quality_bundle(root,self.preprocessing())
                if case in ['quality','crop','checkpoint']:
                    file={'quality':'rgb-quality.json','crop':'native-crop.json','checkpoint':'checkpoint.pt'}[case]
                    with (root/file).open('ab') as f:f.write(b'changed')
                else:
                    p=root/'quality-bundle.json';wire=json.loads(p.read_text())
                    if case=='schema':wire['schema_version']='motion-lab-rgb-recovery-bundle-v1'
                    else:wire['module_sha256']['rgb_quality.py']='0'*64
                    p.write_text(json.dumps(wire))
                with self.assertRaisesRegex(ValueError,'hash|bundle'):load_rgb_quality_bundle(root)


if __name__=='__main__':unittest.main()
