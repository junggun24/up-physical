import unittest

import numpy as np

from research.motion_lab.motion_preserving_pose import (
    bound_new_detections, bridge_short_gaps, stabilize_positions,
)


class MotionPreservingPoseTests(unittest.TestCase):
    def test_gap_bridges_require_matching_temporal_anchors(self):
        pose = np.zeros((6,17,3))
        pose[1:3] = np.nan
        pose[3] = .09
        pose[4] = np.nan
        pose[5] = .15
        ids = np.array([3,-1,-1,3,-1,7])
        t = np.arange(6)*40_000
        out = bridge_short_gaps(pose,ids,t,150_000,False)
        np.testing.assert_allclose(out[[1,2],0,0],[.03,.06])
        self.assertTrue(np.isnan(out[4]).all())
        np.testing.assert_array_equal(out[[0,3,5]],pose[[0,3,5]])

    def test_reorientation_preserves_joint_speed_and_time_gaps(self):
        rng = np.random.default_rng(72)
        original = np.cumsum(rng.normal(0,.08,(7,17,3)),axis=0)
        want = original+rng.normal(0,.02,original.shape)
        original[3] = np.nan
        want[3] = np.nan
        out = stabilize_positions(original,want,[0,20_000,40_000,60_000,80_000,100_000,120_000],.75)
        np.testing.assert_allclose(np.linalg.norm(np.diff(out,axis=0),axis=-1),
                                   np.linalg.norm(np.diff(original,axis=0),axis=-1),atol=1e-12)
        self.assertTrue(np.isnan(out[3]).all())
        self.assertGreater(np.linalg.norm(out[4:]-original[4:]),.001)

    def test_attachment_changes_only_actual_detections_near_reference(self):
        existing = np.zeros((5,17,3))
        existing[[1,2,4]] = np.nan
        novel = np.full_like(existing,np.nan)
        novel[1] = 1.
        out = bound_new_detections(existing,novel,np.arange(5)*30_000,1.,0.)
        np.testing.assert_array_equal(out[[0,3]],existing[[0,3]])
        np.testing.assert_array_equal(out[1],np.zeros((17,3)))
        self.assertTrue(np.isnan(out[[2,4]]).all())

    def test_nearby_track_edge_uses_observed_velocity(self):
        existing = np.zeros((4,17,3))
        existing[1] = .01
        existing[2:] = np.nan
        novel = np.full_like(existing,np.nan)
        novel[2] = .10
        out = bound_new_detections(existing,novel,np.arange(4)*20_000,1.,0.)
        np.testing.assert_allclose(out[2],.02)
        self.assertTrue(np.isnan(out[3]).all())
