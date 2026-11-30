import unittest

import numpy as np

from research.motion_lab.hard_joint_calibration import (
    JointContext, apply_joint_calibration, build_joint_context, fit_joint_calibration,
)
from research.motion_lab.pose_residual_replay import PoseClip, pose_counts


class HardJointCalibrationTest(unittest.TestCase):
    def test_difficult_wrist_correction_preserves_speed_and_observation_mask(self):
        times = np.arange(20) * 33_333
        base = np.zeros((len(times), 17, 3))
        base[:, 8, 1] = .51
        base[:, 13, 0] = np.sin(np.arange(len(times)) * .4) * .1
        base[8] = np.nan
        target = base.copy()
        target[:, 13, 2] += .18
        valid = np.isfinite(base).all(-1)
        clip = PoseClip("case", "3DPW", "case", base, target, valid, np.ones(len(times), bool),
                        valid[:, 0], times)
        rich = build_joint_context(base, times, np.zeros(base.shape[:2]),
                                   np.zeros_like(base[..., :2]), target[..., 2])
        mask = np.ones(base.shape[:2], bool)
        weights = fit_joint_calibration([JointContext(clip, rich, mask)], .005, 2.)
        result = apply_joint_calibration(clip, rich, weights, 1., 1.)
        before, after = (pose_counts(clip, p) for p in (base, result))
        self.assertGreater(after[0, 0], before[0, 0])
        np.testing.assert_array_equal(np.isfinite(result), np.isfinite(base))
        np.testing.assert_allclose(after[4], before[4], atol=1e-12)


if __name__ == "__main__":
    unittest.main()
