import unittest

import numpy as np

from research.motion_lab.pose_reacquisition import (
    blend_correction, fit_joint_weights, local_linear_motion, stabilize_recovery,
)


class PoseReacquisitionTest(unittest.TestCase):
    def test_short_recovery_keeps_position_offset_and_reference_velocity(self):
        times = np.arange(8)*33_333
        reference = np.broadcast_to(times[:,None,None]*1e-6,(len(times),17,3)).copy()
        recovered = np.array([False,True,True,True,False,True,False,False])
        pose = reference.copy()
        pose[1:4,:,2] += np.array([.12,.03,.18])[:,None]
        pose[5,:,2] -= .22
        result = stabilize_recovery(pose,reference,recovered,times,max_us=100_000,strength=1.)
        np.testing.assert_allclose(result[1:4,:,2]-reference[1:4,:,2],.11)
        np.testing.assert_array_equal(result[~recovered],pose[~recovered])
        np.testing.assert_array_equal(result[5],pose[5])

    def test_local_fit_preserves_native_speed_and_missing_frames(self):
        clock = np.array([0, 16667, 34000, 51000, 67000, 84000, 104000, 120000])
        pose = np.broadcast_to(clock[:,None,None]*1e-6,(len(clock),17,3)).copy()
        pose[4] = np.nan
        np.testing.assert_allclose(local_linear_motion(pose, clock),pose,atol=1e-12)

    def test_joint_weights_learn_to_use_the_supported_expert(self):
        rng = np.random.default_rng(38)
        samples = rng.normal(0, .12, (120, 2, 3, 2))
        residual = .75 * samples[..., 1]
        valid = np.ones((120, 2), dtype=bool)
        weights = fit_joint_weights(samples, residual, valid)
        self.assertTrue(np.all(weights[:, 0] < .05))
        self.assertTrue(np.all(weights[:, 1] > .65))

    def test_recovery_keeps_coverage_and_stops_at_a_gap(self):
        base = np.zeros((5, 17, 3))
        base[2] = np.nan
        diff = np.zeros((5, 17, 3, 1))
        diff[:2, 3, 2, 0] = .4
        weights = np.ones((3, 1))
        time = np.array([0, 16_667, 33_333, 50_000, 66_667])
        pose = blend_correction(base, diff, weights, time, .20)
        self.assertTrue(np.isnan(pose[2]).all())
        np.testing.assert_allclose(pose[:2, 3, 2], .20)
        np.testing.assert_array_equal(pose[3:], base[3:])
