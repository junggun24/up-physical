import unittest
import numpy as np
import torch

from research.motion_lab.structured_body import default_offsets,PARENTS
from research.motion_lab.tracked_motion_evaluation import score_tracked_segment


class TrackedEvaluationTests(unittest.TestCase):
    def test_two_dimensional_copy_cannot_pass_depth_or_3d_planar_gate(self):
        n=20;target=np.zeros((n,17,3));target[:,1:,0]=np.linspace(0,.4,n)[:,None]
        target[:,1:,2]=.3;pred=target.copy();pred[:,:,2]=0
        mask=np.ones((n,17),bool);mask[:,9:11]=False;times=np.arange(n)*40000
        result=score_tracked_segment(pred,np.ones(n,bool),target,mask,times,
            np.zeros((17,3)),pred.copy(),default_offsets().numpy(),np.ones(n,bool))
        self.assertFalse(result['checks']['depth_better_than_zeroZ'])
        self.assertFalse(result['checks']['better_than_planar_3d'])
        self.assertFalse(result['feasible'])

    def test_missing_predictions_are_null_coverage_not_zero_pose_success(self):
        n=20;target=np.zeros((n,17,3));target[:,1:,0]=.2;target[:,1:,2]=.3
        pred=target.copy();emitted=np.ones(n,bool);emitted[:4]=False;pred[:4]=np.nan
        mask=np.ones((n,17),bool);mask[:,9:11]=False
        result=score_tracked_segment(pred,emitted,target,mask,np.arange(n)*40000,
            np.zeros((17,3)),np.zeros_like(target),default_offsets().numpy(),emitted)
        self.assertAlmostEqual(result['prediction_frame_coverage'],.8)
        self.assertEqual(result['scored_emitted_frames'],16)
        self.assertFalse(result['checks']['coverage_at_least_90percent'])
        self.assertFalse(result['feasible'])

    def test_all_native_baselines_include_hard_missing_frames_and_axis_scope_is_explicit(self):
        n=20;target=np.zeros((n,17,3));target[:,1:,0]=.2;target[:4,1:,0]=2.
        pred=target.copy();emitted=np.ones(n,bool);emitted[:4]=False;pred[:4]=np.nan
        mask=np.ones((n,17),bool);mask[:,9:11]=False
        result=score_tracked_segment(pred,emitted,target,mask,np.arange(n)*40000,
            np.zeros((17,3)),np.zeros_like(target),default_offsets().numpy(),emitted)
        self.assertAlmostEqual(result['training_mean_mpjpe_m'],.2)
        self.assertAlmostEqual(result['all_native_GT_training_mean_mpjpe_m'],.56)
        self.assertAlmostEqual(result['all_native_GT_planar_mpjpe_m'],.56)
        self.assertEqual(result['all_native_GT_core_joint_samples'],20*14)
        np.testing.assert_allclose(result['conditional_xyz_mae_m'],[0,0,0])
        self.assertEqual(result['emitted_root_max_norm_m'],0.)

    def test_scorer_rejects_bad_source_clock_and_tracking_shape(self):
        n=20;target=np.zeros((n,17,3));mask=np.ones((n,17),bool)
        args=(target,np.ones(n,bool),target,mask)
        for times,tracking in [(np.zeros(n,dtype=np.int64),np.ones(n,bool)),
                               (np.arange(n)*40000,np.ones((n,1),bool))]:
            with self.assertRaises(ValueError):
                score_tracked_segment(*args,times,np.zeros((17,3)),target,
                    default_offsets().numpy(),tracking)


if __name__=='__main__':unittest.main()
