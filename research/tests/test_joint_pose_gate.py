from unittest import TestCase

import torch

from research.motion_lab.joint_pose_gate import JointPoseGate, EXPERT_COUNT, FEATURE_COUNT


class JointPoseGateTests(TestCase):
    def test_fixed_strength_zero_preserves_reference_and_weights_are_normalized(self):
        model = JointPoseGate(residual_limit=.12)
        rng = torch.Generator().manual_seed(7)
        attributes = torch.randn((2, 7, 17, FEATURE_COUNT), generator=rng)
        experts = torch.randn((2, 7, 17, EXPERT_COUNT, 3), generator=rng)
        experts[:, :, 0] = 0
        frozen, weights = model(attributes, experts, strength=0)
        torch.testing.assert_close(frozen, experts[..., 0, :])
        torch.testing.assert_close(weights.sum(dim=-1), torch.ones_like(weights[..., 0]))
        pose, _ = model(attributes, experts)
        torch.testing.assert_close(pose[..., 0, :], torch.zeros_like(pose[..., 0, :]))

    def test_incomplete_pose_keeps_the_tracking_gap(self):
        model = JointPoseGate()
        attributes = torch.zeros((2, 17, FEATURE_COUNT))
        experts = torch.zeros((2, 17, EXPERT_COUNT, 3))
        experts[0] = torch.nan
        pose, _ = model(attributes, experts)
        self.assertTrue(torch.isnan(pose[0]).all())
        torch.testing.assert_close(pose[1], torch.zeros_like(pose[1]))
