"""RGB loader checks use authored synthetic video, never real footage labels."""
import copy
import hashlib
import json
import tempfile
from pathlib import Path
import unittest

import numpy as np
import torch

from research.motion_lab.rgb_dataset import RGBPoseDataset, resize_intrinsics, temporal_window_indices
from research.motion_lab.paired_demo import build_fixture


class RGBDatasetTests(unittest.TestCase):
    def update_manifest(self, descriptor, manifest):
        wire = json.loads(descriptor.read_text())
        path = descriptor.parent / wire['manifest']['path']
        path.write_text(json.dumps(manifest) + '\n')
        wire['manifest']['sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
        descriptor.write_text(json.dumps(wire) + '\n')

    def update_pose(self, descriptor, change):
        wire = json.loads(descriptor.read_text())
        manifest_path = descriptor.parent / wire['manifest']['path']
        manifest = json.loads(manifest_path.read_text())
        asset = next(a for a in manifest['clips'][0]['assets'] if a['role'] == 'pose_3d')
        path = manifest_path.parent / asset['path']
        pose = json.loads(path.read_text()); change(pose)
        path.write_text(json.dumps(pose) + '\n')
        asset['sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
        self.update_manifest(descriptor, manifest)

    def test_resize_preserves_pixel_centres_and_projection(self):
        matrix = np.array([[100., 0, 40], [0, 120, 30], [0, 0, 1]])
        changed = resize_intrinsics(matrix, (100, 80), (50, 20))
        np.testing.assert_allclose(changed, [[50, 0, 19.75], [0, 30, 7.125], [0, 0, 1]])
        point = np.array([.2, -.1, 2.])
        pixel = matrix @ point; pixel = pixel[:2] / pixel[2]
        resized = changed @ point; resized = resized[:2] / resized[2]
        np.testing.assert_allclose(resized, (pixel + .5) * [.5, .25] - .5)

    def test_windows_do_not_bridge_missing_video_time_or_missing_root(self):
        times = np.array([5000000, 5033000, 5067000, 5167000, 5200000, 5233000])
        windows = temporal_window_indices(times, np.ones(6, bool), 3, 1, 40000)
        self.assertEqual(windows, [(0, 3), (3, 6)])
        roots = np.ones(6, bool); roots[4] = False
        self.assertEqual(temporal_window_indices(times, roots, 3, 1, 40000), [(0, 3)])

    def test_unsigned_reversed_time_is_not_a_large_positive_interval(self):
        with self.assertRaises(ValueError):
            temporal_window_indices(np.array([10, 0], dtype=np.uint64), np.ones(2, bool), 2, 1, 1e20)
        self.assertEqual(temporal_window_indices(np.array([-30, -10], dtype=np.int64),
                                                 np.ones(2, bool), 2, 1, 25), [(0, 2)])

    def test_actual_decoding_tensor_batch_pts_and_resize(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            dataset = RGBPoseDataset([descriptor], split='train', window_size=3,
                                     image_size=(48, 48), allow_synthetic=True)
            sample = dataset[0]
            self.assertEqual(tuple(sample['rgb'].shape), (3, 3, 48, 48))
            self.assertEqual(sample['rgb'].dtype, torch.float32)
            self.assertGreater(sample['video_timestamps_us'][0].item(), 0)
            self.assertEqual(tuple(sample['joints_3d_world'].shape), (3, 17, 3))
            self.assertFalse(sample['supervision_mask'][:, 9:11].any())
            self.assertFalse(sample['annotations_supervision_mask'][:, 9:11].any())
            self.assertFalse(sample['projection_supervision_mask'][:, 9:11].any())
            self.assertTrue(sample['synthetic_fixture'])
            self.assertFalse(sample['measured_training_ready'])
            self.assertTrue(torch.all(sample['rgb'] >= 0) and torch.all(sample['rgb'] <= 1))
            batch = next(iter(torch.utils.data.DataLoader(dataset, batch_size=2)))
            self.assertEqual(tuple(batch['rgb'].shape), (2, 3, 3, 48, 48))
            torch.testing.assert_close(dataset[0]['rgb'], sample['rgb'])
            torch.testing.assert_close(sample['pose_timestamps_us'],
                                       sample['video_timestamps_us'].double() - 5_000_000)
            torch.testing.assert_close(sample['joints_3d_root_relative'][:, 0], torch.zeros(3, 3))
            torch.testing.assert_close(sample['projected_xy_px'], sample['annotations_xy_px'])

    def test_real_rgb_pixels_and_resized_intrinsics_match_label_projection(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            sample = RGBPoseDataset([descriptor], split='train', window_size=3,
                                    image_size=(48, 48), allow_synthetic=True)[0]
            for index in range(3):
                red = ((sample['rgb'][index, 0] > .7) & (sample['rgb'][index, 1] < .25)
                       & (sample['rgb'][index, 2] < .25))
                self.assertTrue(red.any())
                pixels = torch.nonzero(red).float().mean(dim=0).flip(0)
                self.assertLess((pixels - sample['projected_xy_px'][index, 16]).norm().item(), 1.)
            camera = (sample['joints_3d_world'] @ sample['camera_R_world_to_camera'].T
                      + sample['camera_t_world_to_camera_m'])
            homogeneous = camera @ sample['camera_K'].T
            torch.testing.assert_close(homogeneous[..., :2] / homogeneous[..., 2:],
                                       sample['projected_xy_px'], atol=1e-5, rtol=1e-5)

    def test_full_manifest_leakage_rejected_before_training_split_filter(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            manifest = json.loads((descriptor.parent / 'manifest.json').read_text())
            duplicate = copy.deepcopy(manifest['clips'][0])
            duplicate.update(clip_id='renamed-held-out', split='test')
            manifest['clips'].append(duplicate)
            self.update_manifest(descriptor, manifest)
            with self.assertRaisesRegex(ValueError, 'leaks across'):
                RGBPoseDataset([descriptor], split='train', allow_synthetic=True)

    def test_current_asset_hashes_not_saved_audit_control_new_dataset(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            existing = RGBPoseDataset([descriptor], split='train', allow_synthetic=True)
            pose = descriptor.parent / 'pose.json'
            pose.write_bytes(pose.read_bytes() + b' ')
            with self.assertRaisesRegex(ValueError, 'hash'):
                RGBPoseDataset([descriptor], split='train', allow_synthetic=True)
            self.assertGreater(len(existing), 0)  # Existing decoded snapshot stays usable.

    def test_missing_root_blocks_affected_windows_and_decoding_budget_is_real(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            with self.assertRaisesRegex(ValueError, 'memory budget'):
                RGBPoseDataset([descriptor], split='train', allow_synthetic=True, max_rgb_bytes=1)
            self.update_pose(descriptor, lambda pose: pose['valid_mask'][1].__setitem__(0, False))
            dataset = RGBPoseDataset([descriptor], split='train', window_size=3, allow_synthetic=True)
            self.assertEqual(len(dataset), 8)
            self.assertEqual(dataset[0]['video_timestamps_us'][0].item(), 5_067_000)

    def test_oversized_resized_float_sample_is_rejected_before_allocation(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            with self.assertRaisesRegex(ValueError, 'memory budget'):
                RGBPoseDataset([descriptor], split='train', window_size=3,
                               image_size=(8192, 8192), allow_synthetic=True)

    def test_synthetic_fixture_requires_explicit_opt_in(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            with self.assertRaises(ValueError):
                RGBPoseDataset([descriptor], split='train', window_size=3)

    def test_absent_split_or_oversized_window_does_not_fake_samples(self):
        with tempfile.TemporaryDirectory() as directory:
            descriptor = build_fixture(Path(directory) / 'fixture')
            for kwargs in ({'split': 'test', 'window_size': 3},
                           {'split': 'train', 'window_size': 100}):
                with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                    RGBPoseDataset([descriptor], allow_synthetic=True, **kwargs)


if __name__ == '__main__':
    unittest.main()
