import unittest

import numpy as np

from research.motion_lab.floor_leg_correction import correct_floor_legs


class FloorLegCorrectionTests(unittest.TestCase):
    def setUp(self):
        self.pose = np.zeros((1, 17, 3))
        self.pose[:, [1, 4], 0] = [-.15, .15]
        self.pose[:, [2, 5], :] = [[-.17, -.43, 0], [.17, -.43, 0]]
        self.pose[:, [3, 6], :] = [[-.18, -.85, 0], [.18, -.85, 0]]
        self.low = self.pose.copy()
        self.low[:, [2, 5], 1:] = [[-.06, -.42], [-.06, -.42]]
        self.low[:, [3, 6], 1:] = [[-.16, -.82], [-.16, -.82]]

    def test_floor_correction_updates_connected_knee_and_ankle_only(self):
        self.low[:, [1, 4], 2] = .07
        self.low[:, [3, 6], 0] = [0.4, -.4]
        result = correct_floor_legs(self.pose, self.low, [0], [1])
        np.testing.assert_allclose(result[:, [2, 3, 5, 6], 1], self.low[:, [2, 3, 5, 6], 1])
        expected_z = self.low[:, [2, 3, 5, 6], 2] - .07
        np.testing.assert_allclose(result[:, [2, 3, 5, 6], 2], expected_z)
        np.testing.assert_array_equal(result[..., 0], self.pose[..., 0])
        unchanged = [0, 1, 4, *range(7, 17)]
        np.testing.assert_array_equal(result[:, unchanged], self.pose[:, unchanged])

    def test_one_upright_support_leg_preserves_existing_pose(self):
        self.low[:, [5, 6]] = self.pose[:, [5, 6]]
        result = correct_floor_legs(self.pose, self.low, [0], [1])
        np.testing.assert_array_equal(result, self.pose)

    def test_tracking_gap_and_reset_do_not_mix_corrections(self):
        pose = np.repeat(self.pose, 4, axis=0)
        prior = np.concatenate((self.low, self.low, self.pose, self.pose))
        output = correct_floor_legs(pose, prior, [0, 40_000, 80_000, 120_000], [1, 0, 2, 1])
        self.assertLess(output[0, 3, 2], -.5)
        np.testing.assert_array_equal(output[1:], pose[1:])


if __name__ == '__main__':
    unittest.main()
