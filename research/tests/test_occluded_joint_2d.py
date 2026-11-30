import unittest

import numpy as np

from research.motion_lab.occluded_joint_2d import build_recovery, estimate_missing, fit_recovery, update_pose


class OccludedJointTest(unittest.TestCase):
    def test_learned_screen_fill_keeps_raw_detection_and_native_speed(self):
        frames = 24
        times = np.arange(frames) * 33_333
        pose = np.zeros((frames, 17, 3))
        pose[:, [1, 4], 0] = [-.15, .15]
        pose[:, [11, 14], 0] = [-.22, .22]
        pose[:, [8, 11, 14], 1] = .49
        pose[:, 13, 0] = -.35 + .08 * np.sin(np.arange(frames) * .4)
        pose[:, 13, 1] = .38
        q = np.ones((frames, 17))
        rays = pose[..., :2] / 5
        targets = rays.copy()
        targets[:, 13, 0] += .030
        q[6:18, 13] = 0
        given = rays.copy()
        given[6:18, 13] = 0.
        obs = build_recovery(pose, times, given, q)
        weights = fit_recovery([(obs, targets, np.ones(q.shape, bool), np.zeros(q.shape, bool))], .03)
        predicted, filled = estimate_missing(obs, weights, .50, .9)
        self.assertTrue(filled[6:18, 13].all())
        self.assertFalse(filled[:6, 13].any())
        np.testing.assert_array_equal(q[6:18, 13], 0.)
        self.assertLess(np.linalg.norm(predicted[6:18, 13] - targets[6:18, 13]),
                        np.linalg.norm(obs.prior[6:18, 13] - targets[6:18, 13]))
        adjusted = update_pose(pose, pose, obs, predicted, filled, times, .6, 0.)
        np.testing.assert_allclose(np.linalg.norm(np.diff(adjusted, axis=0), axis=-1),
                                   np.linalg.norm(np.diff(pose, axis=0), axis=-1), atol=1.e-12)
        mismatched = pose.copy()
        mismatched[:, 13, 0] *= .8
        guarded = update_pose(pose, mismatched, obs, predicted, filled, times, 0., 0., wrist_anchor=True)
        np.testing.assert_allclose(guarded[:, 13], pose[:, 13], atol=1.e-12)


if __name__ == "__main__":
    unittest.main()
