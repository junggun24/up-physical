import unittest

import numpy as np
import torch

from research.motion_lab.general_lifter_finetune import mirror_samples, movement_loss


class GeneralLifterFinetuneTests(unittest.TestCase):
    def test_flip_preserves_joint_identity_confidence_and_clock(self):
        features = np.arange(55, dtype=np.float32).reshape(1, 1, 55)
        target = np.arange(51, dtype=np.float32).reshape(1, 1, 17, 3)
        mask = np.arange(17)[None, None] % 2 == 0
        mirrored = mirror_samples(features, target, mask)
        np.testing.assert_array_equal(mirrored[0][0, 0, 3:6], [-12, 13, 14])
        np.testing.assert_array_equal(mirrored[0][0, 0, 51:], [-51, 52, 53, 54])
        np.testing.assert_array_equal(mirrored[1][0, 0, 1], [-12, 13, 14])
        for source, round_trip in zip((features, target, mask), mirror_samples(*mirrored), strict=True):
            np.testing.assert_array_equal(source, round_trip)

    def test_movement_loss_uses_elapsed_time_and_masks_unlabelled_joints(self):
        target = torch.zeros(1, 3, 17, 3)
        prediction = target.clone()
        prediction[:, 1:, 1, 0] = .08
        prediction[:, :, 16, :] = 10
        mask = torch.zeros(1, 3, 17, dtype=torch.bool)
        mask[:, :, 1] = True
        self.assertEqual(movement_loss(target, target, mask, torch.ones(1, 3), 1).item(), 0)
        slow = movement_loss(prediction, target, mask, torch.ones(1, 3), 1)
        fast = movement_loss(prediction, target, mask, torch.full((1, 3), .5), 1)
        self.assertGreater(fast.item(), slow.item())
        mask[:, 1, 1] = False
        actual = movement_loss(prediction, target, mask, torch.full((1, 3), .5), 1)
        no_velocity = movement_loss(prediction, target, mask, torch.ones(1, 3), 0)
        torch.testing.assert_close(actual, no_velocity)
