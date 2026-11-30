import tempfile
import unittest
from pathlib import Path
import numpy as np
import torch

from research.motion_lab.structured_body import default_offsets, identity_6d, forward_kinematics
from research.motion_lab.structured_fit import fit_positions, publish_json


class StructuredFitTest(unittest.TestCase):
    def test_gt_fitting_reduces_error_without_changing_bone_lengths(self):
        offsets = default_offsets()
        rotation = identity_6d((4, 17))
        rotation[:, 2] = torch.tensor([1., 0., 0., 0., .8, .6])
        root = torch.arange(4).float()[:, None].expand(4, 3) / 10
        target = forward_kinematics(rotation, root, offsets).numpy()
        mask = np.ones((4, 17), dtype=bool); mask[:, 9:11] = False
        result = fit_positions(target, mask, offsets.numpy(), device='cpu', steps=100, max_seconds=15)
        self.assertLess(result['report']['final_fitting_mpjpe_m'], result['report']['initial_fitting_mpjpe_m'] / 4)
        self.assertLess(result['report']['max_bone_length_error_m'], 1e-6)
        self.assertEqual(result['report']['experiment_kind'], 'known_3d_representation_fit_not_video_inference')
        np.testing.assert_allclose(np.array(result['joints_3d'])[:, 0], root.numpy())

    def test_fit_rejects_empty_masks_missing_roots_and_bad_limits(self):
        points = np.zeros((2, 17, 3), dtype=np.float32)
        mask = np.zeros((2, 17), dtype=bool)
        with self.assertRaises(ValueError): fit_positions(points, mask, default_offsets().numpy())
        mask[:] = True
        with self.assertRaises(ValueError): fit_positions(points, mask, default_offsets().numpy(), steps=0)
        with self.assertRaises(ValueError): fit_positions(points, mask, default_offsets().numpy(), max_seconds=float('nan'))

    def test_result_publication_never_overwrites_existing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'report.json'
            publish_json({'first': True}, path)
            with self.assertRaises(FileExistsError): publish_json({'second': True}, path)
            self.assertIn('first', path.read_text())


if __name__ == '__main__': unittest.main()
