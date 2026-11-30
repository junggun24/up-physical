import unittest

import numpy as np

from research.motion_lab.ray_pose_refinement import refine_from_image_rays


class RayPoseRefinementTests(unittest.TestCase):
    def setUp(self):
        self.pose = np.zeros((1, 17, 3))
        self.pose[0, [1, 2, 3, 4, 5, 6, 11, 12, 13, 14, 15, 16]] = [
            [-.14, 0, 0], [-.17, -.4, -.05], [-.19, -.8, -.1],
            [.14, 0, 0], [.16, -.38, .08], [.19, -.77, .15],
            [-.2, .45, 0], [-.45, .36, -.05], [-.66, .3, -.10],
            [.2, .45, 0], [.45, .38, .06], [.65, .32, .13],
        ]
        self.pose[:, 8] = self.pose[:, [11, 14]].mean(axis=1)
        self.pose[:, 7] = self.pose[:, 8] * .5

    def test_improves_displaced_observed_wrist_with_metric_prior(self):
        original = self.pose.copy()
        original[:, 13, :2] += [.13, .13]
        absolute = self.pose + [0, 0, -3.]
        rays = -absolute[..., :2] / absolute[..., 2:3]
        result = refine_from_image_rays(original, self.pose, self.pose, rays, np.ones((1,17)), [0], [1])
        self.assertLess(np.linalg.norm(result[:, 13] - self.pose[:, 13]),
                        np.linalg.norm(original[:, 13] - self.pose[:, 13]))
        np.testing.assert_allclose(result[:, [1, 4]].mean(axis=1), 0, atol=1e-12)

    def test_preserves_missing_frames_and_degenerate_camera_fit(self):
        pose = np.repeat(self.pose, 3, axis=0)
        rays = np.zeros((3,17,2))
        trust = np.ones((3,17))
        result = refine_from_image_rays(pose, pose, pose, rays, trust, [0, 40_000, 80_000], [1,0,2])
        np.testing.assert_array_equal(result, pose)

    def test_ignores_nonfinite_unobserved_rays(self):
        absolute = self.pose + [0, 0, -3.]
        rays = -absolute[..., :2] / absolute[..., 2:3]
        rays[:, 13] = np.nan
        result = refine_from_image_rays(self.pose, self.pose, self.pose, rays, np.ones((1,17)), [0], [1])
        self.assertTrue(np.isfinite(result).all())


if __name__ == '__main__':
    unittest.main()
