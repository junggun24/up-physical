"""Authored fixtures test held-out separation; no real pose quality claims."""
from pathlib import Path
import tempfile
import unittest

import numpy as np
import torch
from scipy.io import loadmat,savemat

from research.tests import test_mpi_inf_3dhp as fixtures
from research.motion_lab.rgb_recovery import make_preprocessing
from research.motion_lab.rgb_unseen_evaluation import (
    validate_partition, infer_video_windows, score_against_training_mean, verify_frozen_files, projection_roi_coverage, load_selected_annotations,
)


class RGBSpy:
    preprocessing=make_preprocessing(native_size=(64,64),roi_xyxy=(8,8,56,56),image_size=(32,32))
    def __init__(self):self.calls=[]
    def predict_native_rgb_with_quality(self,frames):
        self.calls.append(frames.copy())
        p=torch.zeros(5,17,3);p[:,1:,0]=torch.from_numpy(frames.mean((1,2,3)).astype(np.float32))[:,None]/255
        return {'prediction_3d':p,'rgb_quality':{'bad_frames':[False]*5,'state':'unchanged'}}


class UnseenEvaluationTests(unittest.TestCase):
    def test_renamed_training_sources_or_overlapping_times_are_rejected(self):
        train={'video':'a'*64,'annotation':'b'*64}
        with self.assertRaises(ValueError):validate_partition('S1-Seq1','S1',[200,201],train,train,'same_capture_temporal_holdout')
        # Frame439 was observed for ROI/source review, even though not a trained window.
        with self.assertRaises(ValueError):validate_partition('S1-Seq1','S1',[439,440],train,train,'same_capture_temporal_holdout')
        with self.assertRaises(ValueError):validate_partition('S2-Seq1','S2',[200,201],train,train,'independent_subject_and_capture')
        accepted=validate_partition('S1-Seq1','S1',range(600,840),train,train,'same_capture_temporal_holdout')
        self.assertEqual(accepted['protocol'],'same_capture_temporal_holdout')
        self.assertFalse(accepted['person_independent'])

    def test_source_identity_and_subject_protocols_cannot_be_faked(self):
        train={'video':'a'*64,'annotation':'b'*64};other={'video':'c'*64,'annotation':'d'*64}
        with self.assertRaises(ValueError):validate_partition('S2-Seq1','S1',range(200,440),other,train,'independent_subject_and_capture')
        with self.assertRaises(ValueError):validate_partition('S1-Seq1','S1',range(600,840),other,train,'same_capture_temporal_holdout')
        accepted=validate_partition('S2-Seq1','S2',range(200,440),other,train,'independent_subject_and_capture')
        self.assertTrue(accepted['person_independent'])

    def test_native_rgb_is_the_only_predictor_argument_and_tail_is_explicit(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);fixtures.MPI3DHPTests().fixture(root);spy=RGBSpy()
            result=infer_video_windows(root/'video_0.avi',list(range(1,7)),spy,fps=25)
            self.assertEqual(result['source_frame_indices'].tolist(),[1,2,3,4,5])
            self.assertEqual(result['unpredicted_selected_frame_indices'],[6])
            self.assertEqual(len(spy.calls),1);self.assertEqual(spy.calls[0].shape,(5,64,64,3))
            self.assertEqual(spy.calls[0].dtype,np.uint8)
            self.assertEqual(result['nominal_timestamps_us'].tolist(),[40000,80000,120000,160000,200000])
            with self.assertRaises(ValueError):infer_video_windows(root/'video_0.avi',[0,1,3,4,5],spy,fps=25)

    def test_static_reference_is_frozen_training_mean_not_new_target_mean(self):
        target=np.zeros((9,17,3));target[:,1:,0]=1+np.arange(9)[:,None]*.01
        prediction=target.copy();prediction[:,1:,0]+=.1
        frozen_mean=np.zeros((17,3))
        result=score_against_training_mean(prediction,target,frozen_mean,fps=25)
        self.assertGreater(result['frozen_training_mean_mpjpe_m'],1.)
        self.assertLess(result['mpjpe_m'],.101)
        self.assertEqual(result['static_baseline_source'],'frozen_training_frames200_to438_only')
        np.testing.assert_array_equal(frozen_mean,np.zeros((17,3)))

    def test_checkpoint_and_preprocessing_bytes_must_remain_frozen(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);p=root/'checkpoint.pt';p.write_bytes(b'authored fixture')
            frozen=verify_frozen_files([p]);self.assertEqual(verify_frozen_files([p],frozen),frozen)
            p.write_bytes(b'changed checkpoint')
            with self.assertRaisesRegex(ValueError,'frozen'):verify_frozen_files([p],frozen)

    def test_near_static_target_is_not_reported_as_motion_recovery(self):
        target=np.zeros((9,17,3));target[:,1:,0]=1+np.arange(9)[:,None]*4e-9
        result=score_against_training_mean(target.copy(),target,np.zeros((17,3)),fps=25)
        self.assertIsNone(result['rms_speed_ratio'])
        self.assertFalse(result['acceptance_passed'])

    def test_unused_tail_clipping_is_separate_from_scored_frame_coverage(self):
        xy=np.full((6,12,2),10.);xy[-1]=100
        selected=projection_roi_coverage(xy,range(200,206),[0,0,50,50])
        scored=projection_roi_coverage(xy[:-1],range(200,205),[0,0,50,50])
        self.assertFalse(selected['all_direct_joints_inside'])
        self.assertEqual(selected['any_joint_outside_frame_indices'],[205])
        self.assertTrue(scored['all_direct_joints_inside'])

    def test_unselected_bad_depth_does_not_invalidate_fixed_valid_test_interval(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);fixtures.MPI3DHPTests().fixture(root)
            path=root/'annot.mat';wire=loadmat(path);wire={k:v for k,v in wire.items() if not k.startswith('__')}
            wire['annot3'][1,0][0,2]=0;savemat(path,wire)
            a=load_selected_annotations(path,0,[2,3,4,5,6])
            self.assertEqual(a['frame_indices'].tolist(),[2,3,4,5,6])
            with self.assertRaises(ValueError):load_selected_annotations(path,0,[0,1,2,3,4])


if __name__=='__main__':unittest.main()
