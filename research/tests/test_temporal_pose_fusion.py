import unittest

import numpy as np
import torch

from research.motion_lab.temporal_pose_fusion import TemporalPoseFusion, fuse_pose_track


class TemporalPoseFusionTests(unittest.TestCase):
    def test_identical_experts_preserve_centered_pose(self):
        pose = torch.randn(2, 11, 17, 3) * .1
        pose -= pose[:, :, [1, 4]].mean(2, keepdim=True)
        pose[:, :, 8] = pose[:, :, [11, 14]].mean(2)
        pose[:, :, 7] = pose[:, :, 8] / 2
        pose[:, :, (0, 9, 10)] = 0
        model = TemporalPoseFusion(5)
        output = model(pose.unsqueeze(2).repeat(1, 1, 5, 1, 1), torch.zeros(2, 11, 55))
        torch.testing.assert_close(output, pose)

    def test_residual_is_bounded_and_hips_stay_centered(self):
        pose = torch.zeros(1, 11, 5, 17, 3)
        model = TemporalPoseFusion(5, residual_limit=.12)
        with torch.no_grad():
            model.residual.bias[2::3] = 20
        output = model(pose, torch.zeros(1, 11, 55))
        torch.testing.assert_close(output[:, :, [1, 4]].mean(2), torch.zeros_like(output[:, :, 0]))
        self.assertLessEqual(float(output.abs().max()), .24)

    def test_track_preserves_missing_frames_and_input_clock(self):
        experts = np.zeros((6, 5, 17, 3), dtype=np.float32)
        experts[2:4] = np.nan
        state = [1, 1, 0, 0, 2, 1]
        times = [0, 20_000, 40_000, 57_000, 90_000, 132_000]
        output = fuse_pose_track(TemporalPoseFusion(5), experts, np.zeros((6, 55)), times, state)
        np.testing.assert_array_equal(np.isfinite(output).all((1, 2)), np.array(state) > 0)

    def test_track_rejects_nonfinite_observed_expert(self):
        experts = np.zeros((1, 5, 17, 3), dtype=np.float32)
        experts[0, 1, 0, 0] = np.nan
        with self.assertRaises(ValueError):
            fuse_pose_track(TemporalPoseFusion(5), experts, np.zeros((1, 55)), [0], [1])


if __name__ == '__main__':
    unittest.main()
