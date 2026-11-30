import unittest

import numpy as np

from research.motion_lab.observed_motion_refinement import refine_observed_motion


class ObservedMotionRefinementTests(unittest.TestCase):
    def setUp(self):
        self.clock = np.arange(15) * 16_667
        self.states = np.ones(15, dtype=np.int8)
        self.pose = np.zeros((15, 17, 3))
        self.pose[:, [1, 4, 11, 14], :2] = [[-.14, 0], [.14, 0], [.19, .50], [-.19, .50]]
        self.pose[:, 15, :2] = [-.25, .35]
        self.pose[:, 16, :2] = [-.35, .32]
        self.pose[:, 5, :2] = [.14, -.37]
        self.pose[:, 6, :2] = [.14, -.72]
        self.conf = np.ones((15, 17))

    def image(self, q=None):
        q = self.pose if q is None else q
        return q[..., :2] * [200, -200] + [350, 360]

    def test_fast_wrist_turn_is_not_averaged_with_its_neighbors(self):
        self.pose[6:9, 16, 1] += [.12, .28, .12]
        updated, info = refine_observed_motion(self.pose, self.image(), self.conf, self.clock, self.states)
        self.assertGreater(updated[7, 16, 1] - self.pose[6, 16, 1], .13)
        self.assertLess(info.temporal_weights[7, 16], .25)

    def test_stationary_ankle_rejects_a_confident_outlier(self):
        observed = self.image()
        observed[7, 6] += [-48, -90]
        self.pose[7, 6, 1] += .32
        updated, info = refine_observed_motion(self.pose, observed, self.conf, self.clock, self.states)
        self.assertTrue(info.rejected_observations[7, 6])
        self.assertLess(abs(updated[7, 6, 1] + .72), .12)

    def test_missing_samples_and_reacquisition_are_preserved(self):
        self.pose[7] = np.nan
        self.states[7:9] = (0, 2)
        self.pose[8:, 16, 0] = -.6
        observed = self.image()
        self.conf[7] = 0
        updated, _ = refine_observed_motion(self.pose, observed, self.conf, self.clock, self.states)
        self.assertTrue(np.isnan(updated[7]).all())
        np.testing.assert_allclose(updated[8, 16], self.pose[8, 16])
        np.testing.assert_array_equal(updated[8:, 0], self.pose[8:, 0])

    def test_current_invisible_wrist_has_no_screen_anchor(self):
        observed = self.image()
        observed[7, 16] += [100, 100]
        self.conf[7, 16] = 0
        _, info = refine_observed_motion(self.pose, observed, self.conf, self.clock, self.states)
        self.assertEqual(info.anchor_weights[7, 16], 0)
