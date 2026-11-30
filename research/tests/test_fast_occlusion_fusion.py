import unittest

import numpy as np

from research.motion_lab.fast_occlusion_fusion import anchored_plane_delta, fuse_positions


class FastOcclusionFusionTest(unittest.TestCase):
    def test_plane_anchors_stop_at_discontinuities(self):
        residual = np.zeros((7, 1, 2))
        residual[[0, 2, 4, 6], 0, 0] = [.10, .14, -.10, -.14]
        quality = np.array([.9, .1, .9, .1, .9, .1, .9])[:, None]
        times = np.array([0, 30_000, 60_000, 330_000, 500_000, 530_000, 560_000])
        output, strength = anchored_plane_delta(residual, quality, np.ones(7, bool), times, .6)
        self.assertAlmostEqual(output[1, 0, 0], .12)
        self.assertAlmostEqual(output[5, 0, 0], -.12)
        self.assertEqual(strength[3, 0], 0.)

    def test_fusion_keeps_missing_support_and_observed_step_lengths(self):
        rng = np.random.default_rng(9)
        prior = rng.normal(size=(7, 17, 3)) * .10
        prior[3] = np.nan
        proposal = rng.normal(size=prior.shape) * .10
        times = np.arange(7)*33_333
        prediction = fuse_positions(prior, prior + proposal, times, .85, .25)
        np.testing.assert_array_equal(np.isfinite(prior), np.isfinite(prediction))
        np.testing.assert_allclose(np.linalg.norm(np.diff(prior, axis=0), axis=-1),
                                   np.linalg.norm(np.diff(prediction, axis=0), axis=-1), atol=1e-12)


if __name__ == '__main__':
    unittest.main()
