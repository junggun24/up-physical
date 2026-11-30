import unittest

import numpy as np

from research.motion_lab.occluded_depth_geometry import ray_depth_options, choose_depth_trace


class OccludedDepthTest(unittest.TestCase):
    def test_ray_sphere_has_two_metric_solutions_and_rejects_impossible_rays(self):
        ray = np.array([[.02, 0.], [1., 0.]])
        parent = np.array([[0., 0., -5.], [0., 0., -5.]])
        choices = ray_depth_options(ray, parent, np.array([.3, .3]))
        self.assertTrue(np.all(choices[0] > 0.))
        points = choices[0, :, None] * np.array([.02, 0., -1.])
        np.testing.assert_allclose(np.linalg.norm(points-parent[0], axis=-1), .3)
        self.assertTrue(np.isnan(choices[1]).all())

    def test_depth_state_respects_prior_and_does_not_cross_missing_frames(self):
        root = np.array([[-.2, .2], [-.21, .21], [np.nan, np.nan], [-.2, .2]])
        prior = np.array([-.18, -.18, np.nan, .15])
        ticks = np.arange(len(root)) * 33_333
        inferred = choose_depth_trace(root, prior, prior, ticks)
        np.testing.assert_allclose(inferred, [-.2, -.21, np.nan, .2], equal_nan=True)


if __name__ == "__main__":
    unittest.main()
