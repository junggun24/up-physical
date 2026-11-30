import unittest

import cv2
import numpy as np

from research.motion_lab.occluded_joint_2d import ScreenRecovery
from research.motion_lab.ray_motion_recovery import combine_tracks, flow_rays, shifted_pose


class RayMotionRecoveryTest(unittest.TestCase):
    def test_flow_requires_consistency_for_competing_anchors(self):
        prior = np.array([[[10., 10.], [15., 15.]]])
        forward = np.array([[[12., 10.], [4., 15.]]])
        backward = np.array([[[14., 10.], [27., 15.]]])
        confidence = np.full((1, 2), .8)
        result, strength = combine_tracks(prior, forward, backward, confidence, confidence, np.array([40.]))
        np.testing.assert_allclose(result[0, 0], [13., 10.])
        np.testing.assert_array_equal(result[0, 1], prior[0, 1])
        self.assertEqual(strength[0, 1], 0.)

    def test_image_motion_recovers_a_landmark_between_measured_anchors(self):
        rng = np.random.default_rng(86)
        source = rng.integers(0, 256, (80, 95), dtype=np.uint8)
        pictures = [
            cv2.warpAffine(source, np.float32([[1, 0, 2*i], [0, 1, 0]]), (95, 80))
            for i in range(5)
        ]
        raw = np.zeros((5, 1, 2))
        raw[-1, 0, 0] = .08
        quality = np.array([.9, .0, .0, .0, .9])[:, None]
        cues = ScreenRecovery(np.zeros_like(raw), raw, quality, np.full(5, .3),
                              np.zeros((5, 3)), np.empty((5, 1, 0)))
        matrix = np.array([[100., 0., 40.], [0., 100., 40.], [0., 0., 1.]])
        rays, confidence = flow_rays(pictures, cues, np.arange(5)*33_333, matrix, np.ones(5, bool))
        self.assertGreater(confidence[2, 0], .4)
        np.testing.assert_allclose(rays[2, 0], [.04, 0.], atol=.003)

    def test_shifted_depth_never_crosses_missing_or_discontinuous_frames(self):
        trajectory = np.arange(6., dtype=float)[:, None]
        trajectory[2] = np.nan
        clock = np.array([0, 30_000, 60_000, 90_000, 290_000, 320_000])
        shifted = shifted_pose(trajectory, clock, 1)
        np.testing.assert_equal(shifted[:, 0], [1., np.nan, np.nan, np.nan, 5., np.nan])


if __name__ == '__main__':
    unittest.main()
