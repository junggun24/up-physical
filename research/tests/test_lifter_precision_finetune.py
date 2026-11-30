import unittest

import torch

from research.motion_lab.lifter_precision_finetune import localization_loss, quality_gates


class LifterPrecisionTests(unittest.TestCase):
    def test_depth_and_threshold_losses_ignore_missing_targets(self):
        mask = torch.tensor([[[True, False]]])
        target = torch.zeros(1, 1, 2, 3)
        good = target.clone()
        good[0, 0, 1] = 2
        poor = good.clone()
        poor[0, 0, 0, 2] = .20
        good_loss = localization_loss(good, target, mask, 1., .1)
        torch.testing.assert_close(good_loss, localization_loss(target, target, mask, 1., .1))
        self.assertGreater(localization_loss(poor, target, mask, 1., .1).item(), good_loss.item())

    def test_depth_and_pck_must_beat_original_and_speed_must_match_previous(self):
        original = dict(depth=95, pck=.54, position=185, speed=.53, floor_position=281, floor_speed=.76)
        previous = dict(depth=98, pck=.53, position=184, speed=.49, floor_position=249, floor_speed=.71)
        candidate = dict(depth=92, pck=.55, position=180, speed=.48, floor_position=245, floor_speed=.70)
        self.assertTrue(all(quality_gates(candidate, original, previous).values()))
        candidate.update(depth=96,pck=.54,speed=.52,floor_position=265)
        flags = quality_gates(candidate, original, previous)
        self.assertFalse(any(flags[k] for k in ('depth','pck','speed','floor_position')))
