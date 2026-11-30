"""Regression tests for RGB-only preprocessing and bound inference contracts."""
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
import torch

from research.motion_lab.mpi_inf_3dhp import MPI3DHPDataset
from research.motion_lab.rgb_training import TinyRGBMotionModel, CHECKPOINT_SCHEMA
from research.motion_lab.structured_body import RIG_SCHEMA, default_offsets
from research.tests import test_mpi_inf_3dhp as mpi_fixtures
from research.motion_lab.rgb_recovery import (
    FixedROIDataset, crop_native_rgb, make_preprocessing,
    write_recovery_bundle, load_recovery_bundle,
)


class RecoveryTests(unittest.TestCase):
    def config(self):
        return make_preprocessing(native_size=(64,64),roi_xyxy=(8,8,56,56),image_size=(32,32),window_size=3)

    def source(self,root):
        mpi_fixtures.MPI3DHPTests().fixture(root)
        return MPI3DHPDataset(root,frame_indices=[2,3,4,5,6],allow_research_only=True,
                              window_size=3,image_size=(32,32))

    def checkpoint(self,root):
        model=TinyRGBMotionModel()
        torch.save({'schema_version':CHECKPOINT_SCHEMA,'rig_schema':RIG_SCHEMA,'config':model.config,
            'state_dict':model.state_dict(),'fixed_offsets_m':default_offsets(),'metadata':{}},root/'checkpoint.pt')

    def test_crop_reads_native_pixels_before_resize_without_labels(self):
        rgb=np.zeros((64,64,3),np.uint8);rgb[8:56,8:56,0]=255
        result=crop_native_rgb(rgb,self.config())
        self.assertEqual(result.shape,(32,32,3));self.assertTrue((result[:,:,0]==255).all())
        self.assertFalse(result[:,:,1:].any())
        with self.assertRaises(ValueError):crop_native_rgb(rgb[::2,::2],self.config())
        with self.assertRaises(ValueError):make_preprocessing(native_size=(64,64),roi_xyxy=(0,0,65,64))

    def test_roi_wrapper_preserves_targets_clocks_ids_windows_and_hashes(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);base=self.source(root)
            wrapped=FixedROIDataset(base,root/'video_0.avi',self.config())
            self.assertEqual(len(base),len(wrapped));self.assertEqual(base.windows,wrapped.windows)
            for a,b in zip((base[i] for i in range(len(base))),(wrapped[i] for i in range(len(wrapped)))):
                for key in ('joints_3d_root_relative','root_relative_mask','video_timestamps_us','source_frame_indices','decoded_pts'):
                    self.assertTrue(torch.equal(a[key],b[key]),key)
                self.assertEqual(a['raw_source_hashes_json'],b['raw_source_hashes_json'])
            self.assertFalse(wrapped.audits[0]['paired_gate_passed'])
            self.assertFalse(wrapped.audits[0]['manual_landmark_gate_passed'])
            self.assertEqual(wrapped.preprocessing['roi_xyxy'],[8,8,56,56])
            full=make_preprocessing(native_size=(64,64),roi_xyxy=(0,0,64,64),image_size=(32,32),window_size=3)
            parity=FixedROIDataset(base,root/'video_0.avi',full)
            self.assertTrue(torch.equal(parity.rgb,base.rgb))

    def test_changed_original_rgb_file_rejected_before_new_crop_decode(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);base=self.source(root)
            with (root/'video_0.avi').open('ab') as f:f.write(b'changed')
            with self.assertRaisesRegex(ValueError,'source hash'):
                FixedROIDataset(base,root/'video_0.avi',self.config())

    def test_bound_loader_predicts_from_native_rgb_only_and_checks_dimensions(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.checkpoint(root);write_recovery_bundle(root,self.config())
            predictor=load_recovery_bundle(root,device='cpu')
            points=predictor.predict_native_rgb(np.zeros((3,64,64,3),np.uint8))
            self.assertEqual(tuple(points.shape),(3,17,3));self.assertTrue(torch.isfinite(points).all())
            with self.assertRaises(ValueError):predictor.predict_native_rgb(np.zeros((3,32,32,3),np.uint8))
            with self.assertRaises(ValueError):predictor.predict_native_rgb(np.zeros((2,64,64,3),np.uint8))
            with self.assertRaises(TypeError):predictor.predict_native_rgb(np.zeros((3,64,64,3),np.uint8),target=torch.zeros(3,17,3))
            changed=predictor.preprocessing;changed['native_size']=[32,32]
            self.assertEqual(predictor.preprocessing['native_size'],[64,64])

    def test_bundle_rejects_changed_checkpoint_or_changed_roi_manifest(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.checkpoint(root);write_recovery_bundle(root,self.config())
            path=root/'preprocessing.json';value=json.loads(path.read_text());value['roi_xyxy']=[0,0,48,48]
            path.write_text(json.dumps(value))
            with self.assertRaisesRegex(ValueError,'preprocessing hash'):load_recovery_bundle(root)
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.checkpoint(root);write_recovery_bundle(root,self.config())
            with (root/'checkpoint.pt').open('ab') as f:f.write(b'changed')
            with self.assertRaisesRegex(ValueError,'checkpoint hash'):load_recovery_bundle(root)


if __name__=='__main__':unittest.main()
