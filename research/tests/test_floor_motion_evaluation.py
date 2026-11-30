"""Missing-as-failure PCK and same-point comparison, not model accuracy fixtures."""
import unittest
import numpy as np
from research.motion_lab.floor_motion_evaluation import all_native_pck150,paired_pose_comparison,motion_metrics


class FloorComparisonTests(unittest.TestCase):
    def test_hard_reacquire_does_not_create_velocity_edge_even_when_both_frames_emit(self):
        target=np.zeros((4,17,3));target[2:,:,0]=10.;pred=target.copy()
        emit=np.ones(4,bool);mask=np.ones((4,17),bool);states=np.array([1,1,2,1])
        motion=motion_metrics(pred,emit,target,mask,np.arange(4)*40000,states)
        self.assertEqual(motion['velocity_joint_pair_samples'],2*14)
        self.assertEqual(motion['eligible_adjacent_joint_pairs_before_hard_reset'],3*14)
        self.assertEqual(motion['hard_reset_excluded_joint_pairs'],14)
        self.assertEqual(motion['hard_reset_excluded_frame_edges'],1)
        self.assertEqual(motion['target_rms_velocity_m_per_s'],0.)
        paired=paired_pose_comparison(pred,emit,pred,emit,target,mask,times=np.arange(4)*40000,
            old_tracking_state=np.ones(4,np.int8),new_tracking_state=states)
        self.assertEqual(paired['common_velocity_joint_pairs'],2*14)
        self.assertEqual(paired['common_hard_reset_excluded_frame_edges'],1)

    def test_missing_predictions_fail_all_native_PCK_instead_of_shrinking_denominator(self):
        target=np.zeros((10,17,3));mask=np.ones((10,17),bool);mask[:,9:11]=False
        emitted=np.ones(10,bool);emitted[:4]=False;pred=target.copy();pred[:4]=np.nan
        score=all_native_pck150(pred,emitted,target,mask)
        self.assertEqual(score['all_native_GT_joint_samples'],140)
        self.assertEqual(score['correct_joint_samples'],84)
        self.assertAlmostEqual(score['PCK150_missing_predictions_fail'],.6)

    def test_comparison_uses_exact_same_emitted_GT_points_and_reports_union(self):
        target=np.zeros((10,17,3));mask=np.ones((10,17),bool)
        old=target.copy();new=target.copy();old_emit=np.ones(10,bool);new_emit=old_emit.copy()
        old_emit[:2]=False;new_emit[-3:]=False;old[:2]=np.nan;new[-3:]=np.nan
        old[2:,1:,0]=.2;new[:-3,1:,0]=.1
        score=paired_pose_comparison(old,old_emit,new,new_emit,target,mask,times=np.arange(10)*40000)
        self.assertEqual(score['common_emitted_frames'],5)
        self.assertEqual(score['union_emitted_frames'],10)
        self.assertEqual(score['common_GT_joint_samples'],70)
        self.assertAlmostEqual(score['old_common_MPJPE_m'],.2)
        self.assertAlmostEqual(score['new_common_MPJPE_m'],.1)
        self.assertEqual(score['GT_or_similarity_fitting_used'],False)
        self.assertEqual(score['old_only_emitted_frames'],3)
        self.assertEqual(score['new_only_emitted_frames'],2)
        self.assertEqual(score['neither_emitted_frames'],0)
        self.assertAlmostEqual(score['new_only_MPJPE_m'],.1)
        np.testing.assert_allclose(score['common_xyz_MAE_m']['old'],[.2,0,0])
        self.assertEqual(score['common_velocity_joint_pairs'],4*14)
        self.assertAlmostEqual(score['common_velocity_error_m_per_s']['old'],0.)
        self.assertAlmostEqual(score['common_limbs']['arms']['new_MPJPE_m'],.1)


if __name__=='__main__':unittest.main()
