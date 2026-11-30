import unittest

import numpy as np
import torch

from research.motion_lab.clock_occlusion_training import apply_chain_occlusion, weighted_motion_loss


class ClockOcclusionTrainingTests(unittest.TestCase):
    def test_occlusion_keeps_the_torso_and_clock_and_masks_a_contiguous_limb(self):
        features = np.ones((16, 15, 55), dtype=np.float32)
        speed = np.zeros((16, 17))
        speed[:, 16] = 3
        result, missing = apply_chain_occlusion(features, speed, np.random.default_rng(18), rate=1.)
        confidence = result[..., :51].reshape(16, 15, 17, 3)[..., 2]
        self.assertTrue(missing.any())
        np.testing.assert_array_equal(confidence == 0, missing)
        np.testing.assert_array_equal(result[..., 51:53], features[..., 51:53])
        np.testing.assert_array_equal(result[..., 54], features[..., 54])
        self.assertFalse(missing[..., [0, 1, 4, 7, 8, 11, 14]].any())
        for sample in missing:
            frames = np.flatnonzero(sample.any(axis=1))
            self.assertGreaterEqual(len(frames), 2)
            np.testing.assert_array_equal(frames, np.arange(frames[0], frames[-1] + 1))

    def test_velocity_loss_is_zero_for_a_repeated_source_frame(self):
        prediction = torch.zeros((1, 2, 17, 3))
        prediction[:, 1, 6, 0] = .12
        target = torch.zeros_like(prediction)
        valid = torch.ones((1, 2, 17), dtype=torch.bool)
        occluded = torch.zeros_like(valid)
        no_interval = weighted_motion_loss(prediction, target, valid, torch.zeros((1, 1)), occluded)
        interval = weighted_motion_loss(prediction, target, valid, torch.ones((1, 1)), occluded)
        self.assertGreater(interval.item(), no_interval.item())
