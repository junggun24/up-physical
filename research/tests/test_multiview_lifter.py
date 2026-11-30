import unittest

import numpy as np
import torch

from research.motion_lab.multiview_lifter import (
    CameraLifter, camera_features, context_indices, paired_metrics, uncrop_landmarks,
)
from research.motion_lab.lifter_motion_review import smooth_motion


class MultiviewLifterTests(unittest.TestCase):
    def test_unwarp_uses_pixel_centers(self):
        transform = np.array([[[0.5, 0, -10], [0, 0.5, -20], [0, 0, 1]]])
        native = np.array([[[30., 60.], [80., 95.]]])
        crop = native * 0.5 + transform[:, None, :2, 2]
        normalized = (crop + 0.5) / 96 * 2 - 1
        np.testing.assert_allclose(uncrop_landmarks(normalized, transform, 96), native)

    def test_features_use_camera_rays_and_hide_missing_coordinates(self):
        xy = np.zeros((2, 17, 2))
        xy[:, 1] = [430, 375]
        xy[:, 4] = [450, 375]
        xy[:, 11] = [430, 275]
        xy[:, 14] = [450, 275]
        confidence = np.zeros((2, 17))
        confidence[:, [1, 4, 11, 14]] = 1
        xy[:, 12] = np.nan
        k = np.array([[1000, 0, 400], [0, 1000, 300], [0, 0, 1]])
        a = camera_features(xy, confidence, k, np.array([0, 40000]))
        affine = np.array([[2, 0, 10], [0, 2, 20], [0, 0, 1]])
        b = camera_features(xy * 2 + [10, 20], confidence, affine @ k, np.array([0, 40000]))
        np.testing.assert_allclose(a, b, atol=1e-6)
        self.assertTrue(np.isfinite(a).all())

    def test_windows_never_cross_a_reacquisition_or_long_gap(self):
        times = np.arange(12) * 40000
        state = np.array([1, 1, 0, 1, 2, 1, 0, 0, 0, 0, 1, 1])
        indices = context_indices(times, state, 2)
        np.testing.assert_array_equal(indices[1], [0, 0, 1, 2, 3])
        np.testing.assert_array_equal(indices[4], [4, 4, 4, 5, 5])
        np.testing.assert_array_equal(indices[10], [10, 10, 10, 11, 11])

    def test_model_outputs_pelvis_relative_and_learns(self):
        torch.manual_seed(1)
        model = CameraLifter(width=32)
        result = model(torch.randn(2, 17, 55))
        self.assertEqual(result.shape, (2, 17, 17, 3))
        self.assertEqual(torch.count_nonzero(result[..., 0, :]).item(), 0)
        result.square().mean().backward()
        self.assertTrue(all(p.grad is not None and torch.isfinite(p.grad).all() for p in model.parameters()))

    def test_common_errors_and_misses_use_distinct_denominators(self):
        reference = np.zeros((3, 17, 3))
        target_valid = np.ones((3, 17), dtype=bool)
        candidate = reference.copy()
        candidate[0, :, 2] = 0.14
        candidate[1] = np.nan
        baseline = reference + [0, 0, 0.2]
        baseline[2] = np.nan
        metrics = paired_metrics(candidate, baseline, reference, target_valid)
        self.assertEqual(metrics['common_joint_count'], 17)
        self.assertAlmostEqual(metrics['candidate_common_mpjpe_mm'], 140)
        self.assertAlmostEqual(metrics['candidate_all_pck150'], 2/3)
        self.assertEqual(metrics['baseline_all_pck150'], 0)

    def test_quadratic_smoother_preserves_acceleration(self):
        times = np.array([0, 41000, 81000, 119000, 157000, 200000, 240000])
        xyz = ((times / 1e6) ** 2)[:, None, None] * np.ones((1, 17, 3))
        smooth = smooth_motion(xyz, times, np.ones(7), 'quadratic', 2)
        np.testing.assert_allclose(smooth, xyz, atol=1e-10)

    def test_smoother_never_connects_missing_points_or_identity_reset(self):
        xyz = np.zeros((8, 17, 3))
        xyz[3] = np.nan
        xyz[4:] = 9
        state = np.array([1, 1, 1, 0, 2, 1, 1, 1])
        smooth = smooth_motion(xyz, np.arange(8) * 40000, state, 'gaussian', 2)
        np.testing.assert_array_equal(smooth, xyz)
