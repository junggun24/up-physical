import unittest

import numpy as np

from research.motion_lab.depth_motion_calibration import (
    apply_depth_calibration, fit_depth_calibration, torso_depth_prior,
)
from research.motion_lab.pose_residual_replay import PoseClip, pose_counts


class DepthMotionCalibrationTest(unittest.TestCase):
    def test_torso_bias_can_be_learned_without_losing_motion_or_coverage(self):
        timestamps = np.arange(20) * 33_333
        pose = np.zeros((len(timestamps), 17, 3))
        pose[:, (11, 14), 1] = .46
        pose[:, 16, 0] = np.sin(np.arange(len(pose)) * .4) * .12
        pose[9] = np.nan
        target = pose.copy()
        target[:, (11, 14, 16), 2] += .19
        seen = np.isfinite(pose[:, 0, 0])
        clip = PoseClip("fit", "real", "clip", pose, target, np.ones((len(pose), 17), bool),
                        np.ones(len(pose), bool), seen, timestamps)
        weight = fit_depth_calibration([clip], ridge=.018)
        corrected = apply_depth_calibration(pose, timestamps, weight, 1.)
        before, after = (pose_counts(clip, value) for value in (pose, corrected))
        self.assertGreater(after[0, 0], before[0, 0])
        np.testing.assert_allclose(after[4], before[4], atol=1e-12)
        np.testing.assert_array_equal(np.isfinite(corrected), np.isfinite(pose))
        np.testing.assert_array_equal(corrected[:, (0, 1, 4)], pose[:, (0, 1, 4)])

    def test_torso_prior_resolves_depth_only_where_orientation_has_support(self):
        pose = np.zeros((2, 17, 3))
        pose[:, 8, 1] = .4
        pose[:, 14, 0] = .3
        directions = np.full((2, 17), np.nan)
        directions[0, [8, 11, 14]] = [.1, 0., .1]
        result = torso_depth_prior(pose, directions, .5, .5, 1.)
        np.testing.assert_allclose(result[0, [7, 8, 11, 14, 16]], [.15, .3, .1, .5, .5])
        self.assertTrue(np.isnan(result[1]).all())
        self.assertTrue(np.isnan(result[:, 3]).all())


if __name__ == "__main__":
    unittest.main()
