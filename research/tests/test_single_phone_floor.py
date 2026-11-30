import unittest

import numpy as np

from research.motion_lab.single_phone_floor import (
    clock_filtered_correction, floor_depth_blend, pelvis_from_camera_rays, selective_floor_correction,
)


class SinglePhoneFloorTests(unittest.TestCase):
    def test_supported_low_image_cues_correct_torso_and_preserve_tracking_gap(self):
        upright = np.zeros((3, 17, 3))
        upright[:, [11, 14], 1] = .45
        prone = np.zeros((3, 17, 3))
        prone[:, [11, 14], 2] = -.45
        world = np.stack([prone[0], prone[0], upright[0]])
        image = np.repeat(prone[:1], 3, axis=0)
        confidence = np.ones((3, 17))
        confidence[1] = 0
        corrected = floor_depth_blend(upright, world, image, confidence,
                                      [0, 40_000, 80_000], [1, 0, 2], [0, 1, 0])
        np.testing.assert_array_equal(corrected[0], prone[0])
        np.testing.assert_array_equal(corrected[1:], upright[1:])

    def test_blend_does_not_fabricate_depth_without_observed_shoulders_and_hips(self):
        baseline = np.zeros((1, 17, 3))
        world = baseline.copy()
        world[:, [11, 14], 2] = -.45
        confidence = np.ones((1, 17))
        confidence[:, [11, 14]] = 0
        predicted = floor_depth_blend(baseline, world, world, confidence, [0], [1], [0, 1, 0])
        np.testing.assert_array_equal(predicted, baseline)

    def test_clock_filter_uses_real_time_for_correction_and_preserves_base_motion(self):
        baseline = np.zeros((5, 17, 3))
        baseline[:, 1, 0] = [0, .2, -.1, .7, .4]
        candidate = baseline.copy()
        candidate[2, 1, 2] = 1
        regular = clock_filtered_correction(baseline, candidate, [0, 40_000, 80_000, 120_000, 160_000], [1] * 5)
        irregular = clock_filtered_correction(baseline, candidate, [0, 20_000, 80_000, 140_000, 160_000], [1] * 5)
        np.testing.assert_array_equal(regular[:, 1, 0], baseline[:, 1, 0])
        self.assertGreater(irregular[2, 1, 2], regular[2, 1, 2])

    def test_clock_filter_cuts_missing_tracking_and_reacquisition(self):
        baseline = np.zeros((6, 17, 3))
        candidate = baseline.copy()
        candidate[0:2] += 1
        candidate[3] += 1
        state = [1, 1, 0, 1, 2, 1]
        filtered = clock_filtered_correction(baseline, candidate, np.arange(6) * 40_000, state)
        np.testing.assert_array_equal(filtered, candidate)

    def test_clock_filter_retains_a_single_untracked_frame(self):
        baseline = np.zeros((1, 17, 3))
        corrected = clock_filtered_correction(baseline, baseline + 1, [0], [0])
        np.testing.assert_array_equal(corrected, baseline)

    def test_selective_floor_blend_prefers_agreed_prone_torso_and_keeps_gaps(self):
        baseline = np.zeros((3, 17, 3))
        previous = baseline.copy()
        baseline[:, [11, 14], 1] = .5
        previous[:, [11, 14], 2] = -.5
        confidence = np.ones((3, 17))
        confidence[2, [11, 14]] = 0
        result = selective_floor_correction(
            baseline, previous, previous, previous, np.full((3, 17, 2), np.nan),
            confidence, [0, 40_000, 80_000], [1, 0, 2],
        )
        np.testing.assert_allclose(result[0, 11], [0, .075, -.425])
        np.testing.assert_array_equal(result[1], baseline[1])
        np.testing.assert_allclose(result[2, 11], [0, .25, -.25])

    def test_selective_projection_keeps_depth_and_carries_hidden_wrist_with_elbow(self):
        pose = np.zeros((1, 17, 3))
        pose[0, [1, 4, 11, 14, 12, 13]] = [
            [-.2, 0, 0], [.2, 0, 0], [-.2, .45, 0], [.2, .45, 0],
            [-.4, .3, -.1], [-.5, .15, -.15],
        ]
        absolute = pose + [0, 0, -3.0]
        rays = -absolute[..., :2] / absolute[..., 2:3]
        rays[:, 12, 0] -= .1
        confidence = np.zeros((1, 17))
        confidence[:, [1, 4, 11, 14, 12]] = 1
        result = selective_floor_correction(pose, pose, pose, pose, rays, confidence, [0], [1])
        self.assertLess(result[0, 12, 0], pose[0, 12, 0])
        np.testing.assert_allclose(result[:, 13] - result[:, 12], pose[:, 13] - pose[:, 12])
        np.testing.assert_array_equal(result[..., 2], pose[..., 2])

    def test_fit_recovers_absolute_camera_pelvis_for_exact_rays(self):
        offsets = np.zeros((2, 17, 3))
        offsets[:, [1, 4, 11, 14]] = [[-.15, 0, 0], [.15, 0, 0], [-.18, .42, -.28], [.18, .42, -.30]]
        truth = np.array([.32, -.7, -4.2])
        absolute = offsets + truth
        rays = -absolute[..., :2] / absolute[..., 2:3]
        confidence = np.zeros((2, 17))
        confidence[0, [1, 4, 11, 14]] = 1
        confidence[1, 1] = 1
        fitted = pelvis_from_camera_rays(offsets, rays, confidence, [1, 1])
        np.testing.assert_allclose(fitted[0], truth, atol=1e-10)
        self.assertTrue(np.isnan(fitted[1]).all())

    def test_fit_does_not_pretend_collinear_camera_rays_determine_pelvis(self):
        pose = np.zeros((1, 17, 3))
        rays = np.full((1, 17, 2), .03)
        confidence = np.ones((1, 17))
        self.assertTrue(np.isnan(pelvis_from_camera_rays(pose, rays, confidence, [1])).all())


if __name__ == '__main__':
    unittest.main()
