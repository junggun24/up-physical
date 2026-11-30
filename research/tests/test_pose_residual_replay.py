import unittest

import numpy as np

from research.motion_lab.pose_residual_replay import PoseClip, apply_residual, fit_residual, pose_counts


class PoseResidualReplayTest(unittest.TestCase):
    @staticmethod
    def clip():
        times = np.array([0, 20_000, 53_000, 80_000, 115_000, 400_000, 435_000])
        base = np.zeros((len(times), 17, 3))
        base[:, 8, 1] = .46
        base[:, 12, 0] = .24
        base[:, 13, 0] = .4 + np.arange(len(times)) * .013
        base[3] = np.nan
        truth = base.copy()
        truth[np.isfinite(base[:, 0, 0]), 13, 0] += .17
        truth[3] = truth[2]
        valid = np.ones(base.shape[:2], bool)
        return PoseClip("test", "fixture", "fixture", base, truth, valid, np.ones(len(times), bool),
                        np.isfinite(base[:, 0, 0]), times)

    def test_fitted_correction_improves_offset_and_keeps_speed_and_coverage(self):
        clip = self.clip()
        model = fit_residual([clip], threshold_weight=1.0, ridge=.1)
        corrected = apply_residual(clip.base, clip.times, model, .9)
        before, after = (pose_counts(clip, pose) for pose in (clip.base, corrected))
        self.assertGreater(after[0, 0], before[0, 0])
        np.testing.assert_array_equal(after[1], before[1])
        np.testing.assert_allclose(after[4], before[4], atol=1e-12)
        np.testing.assert_array_equal(np.isfinite(corrected), np.isfinite(clip.base))
        np.testing.assert_array_equal(corrected[:, (0, 1, 4)], clip.base[:, (0, 1, 4)])

    def test_estimated_frame_does_not_increase_actual_detection(self):
        clip = self.clip()
        estimated = clip.base.copy()
        estimated[3] = clip.target[3]
        result = pose_counts(clip, estimated)
        np.testing.assert_array_equal(result[1], (6, 7))
        np.testing.assert_array_equal(result[2], (7, 7))

    def test_disjoint_joint_corrections_have_additive_accuracy_and_depth(self):
        clip = self.clip()
        clip.target[:3, 16, 2] = .18
        parameters = fit_residual([clip], threshold_weight=1.0, ridge=.02)
        elbow_and_wrist = np.zeros((17, 3))
        other_wrist = np.zeros_like(elbow_and_wrist)
        elbow_and_wrist[(12, 13), 0] = .8
        other_wrist[16, 2] = .7
        policies = (elbow_and_wrist, other_wrist, elbow_and_wrist + other_wrist)
        baseline = pose_counts(clip, apply_residual(clip.base, clip.times, parameters, 0.))
        diffs = [pose_counts(clip, apply_residual(clip.base, clip.times, parameters, gain)) - baseline
                 for gain in policies]
        np.testing.assert_allclose(diffs[0] + diffs[1], diffs[2], atol=1e-12)


if __name__ == "__main__":
    unittest.main()
