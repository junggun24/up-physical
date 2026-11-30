import unittest

import numpy as np

from research.motion_lab.floor_recovery_finetune import floor_gates, low_support_pose


class FloorRecoveryTests(unittest.TestCase):
    def test_low_support_labels_require_both_feet_and_the_torso(self):
        pose = np.zeros((4, 17, 3), np.float32)
        pose[:, [3, 6], 1] = [[-.88], [-.25], [-.48], [-.25]]
        pose[:, 8] = [[0, .5, 0], [0, .45, 0], [0, .2, .45], [0, .45, 0]]
        valid = np.ones((4, 17), bool)
        valid[3, 6] = False
        np.testing.assert_array_equal(low_support_pose(pose, valid), [False, True, True, False])

    def test_mean_floor_improvement_does_not_hide_threshold_or_depth_regression(self):
        previous = {'position': 240., 'pck': .36, 'speed': .7, 'depth': 160.}
        reference = {key: previous for key in ('S7', 'S8', 'S8-floor')}
        improved = dict(previous, position=215, pck=.35, depth=164)
        gate = floor_gates(dict(reference, **{'S8-floor': improved}), reference)
        self.assertFalse(gate['floor_pck'])
        self.assertFalse(gate['floor_depth'])
        self.assertTrue(gate['floor_position'])


class FloorDepthConsensusTests(unittest.TestCase):
    def test_older_depth_only_corrects_low_support_and_does_not_move_planar_coordinates(self):
        from research.motion_lab.floor_depth_consensus import fuse_depth

        base = np.zeros((2, 17, 3), np.float32)
        reflected = np.full_like(base, .12)
        older = np.full_like(base, 2.)
        trained = np.full_like(base, -.5)
        improved = fuse_depth(base, reflected, older, np.array([0., 1.]), .25, 0., 1., False,
                              trained=trained, trained_depth=.5)
        np.testing.assert_allclose(improved[..., :2], .03, atol=1e-6)
        np.testing.assert_allclose(improved[:, :, 2], np.broadcast_to([[-.1], [.22]], (2, 17)), atol=1e-6)
