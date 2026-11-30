"""Contract tests for a separate rotation-driven rig, not video accuracy tests."""
import unittest
import torch

from research.motion_lab.structured_body import (
    PARENTS, RIG_SCHEMA, default_offsets, identity_6d, rotation_6d_to_matrix,
    forward_kinematics,
)


class StructuredBodyTest(unittest.TestCase):
    def test_rotation_is_proper_and_does_not_reflect_front_back(self):
        six = torch.tensor([0., 0., -1., 0., 1., 0.], dtype=torch.float64)
        rotation = rotation_6d_to_matrix(six)
        torch.testing.assert_close(rotation @ rotation.T, torch.eye(3, dtype=torch.float64))
        self.assertAlmostEqual(torch.det(rotation).item(), 1.)
        torch.testing.assert_close(rotation @ torch.tensor([1., 0., 0.], dtype=torch.float64),
                                   torch.tensor([0., 0., -1.], dtype=torch.float64))

    def test_fixed_bones_and_root_trajectory_across_arbitrary_rotations(self):
        torch.manual_seed(7)
        rotations = identity_6d((2, 8, 17)) + torch.randn(2, 8, 17, 6) * .2
        roots = torch.randn(2, 8, 3)
        offsets = default_offsets()
        points = forward_kinematics(rotations, roots, offsets)
        torch.testing.assert_close(points[..., 0, :], roots)
        for j, parent in enumerate(PARENTS[1:], 1):
            lengths = torch.linalg.vector_norm(points[..., j, :] - points[..., parent, :], dim=-1)
            torch.testing.assert_close(lengths, offsets[j].norm().expand_as(lengths), atol=1e-6, rtol=1e-5)
        self.assertNotEqual(RIG_SCHEMA, 'motion-lab-canonical-body-v2')

    def test_rotations_receive_nonzero_finite_gradients(self):
        rotation = identity_6d((1, 17)).requires_grad_()
        points = forward_kinematics(rotation, torch.zeros(1, 3), default_offsets())
        (points[0, 3, 2] + points[0, 13, 1]).backward()
        self.assertTrue(torch.isfinite(rotation.grad).all())
        self.assertGreater(rotation.grad.abs().sum().item(), 0.)

    def test_child_rotation_changes_descendants_not_its_attachment(self):
        rotations = identity_6d((17,))
        original = forward_kinematics(rotations, torch.zeros(3), default_offsets())
        rotations[2] = torch.tensor([1., 0., 0., 0., 0., 1.])
        changed = forward_kinematics(rotations, torch.zeros(3), default_offsets())
        torch.testing.assert_close(changed[2], original[2])
        self.assertGreater((changed[3] - original[3]).norm().item(), .4)

    def test_invalid_rotations_offsets_and_shapes_are_rejected(self):
        for bad in (torch.zeros(6), torch.tensor([1., 0., 0., 2., 0., 0.]),
                    torch.full((6,), float('nan'))):
            with self.assertRaises(ValueError): rotation_6d_to_matrix(bad)
        with self.assertRaises(ValueError): rotation_6d_to_matrix(torch.ones(5))
        offsets = default_offsets(); offsets[2] = 0
        with self.assertRaises(ValueError):
            forward_kinematics(identity_6d((17,)), torch.zeros(3), offsets)
        with self.assertRaises(ValueError):
            forward_kinematics(identity_6d((17,)), torch.zeros(2, 3), default_offsets())

    def test_finite_but_overflowing_inputs_do_not_produce_invalid_success(self):
        with self.assertRaises(ValueError):
            rotation_6d_to_matrix(torch.tensor([1e30, 0., 0., 0., 1e30, 0.]))
        offsets = default_offsets(); offsets[2] = 1e30
        with self.assertRaises(ValueError):
            forward_kinematics(identity_6d((17,)), torch.zeros(3), offsets)


if __name__ == '__main__': unittest.main()
