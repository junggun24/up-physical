"""Collapse diagnostics, not a monocular 3D accuracy benchmark."""
import copy
import json
from pathlib import Path
import unittest

import numpy as np

from research.motion_lab.quality import audit_reconstruction


def moving_example(count=30):
    p = np.zeros((count, 17, 3))
    p[:, 1] = [-.08, 0, 0]
    p[:, 4] = [.08, 0, 0]
    p[:, 11] = [.2, .5, 0]
    p[:, 14] = [-.2, .5, 0]
    # One wrist swings visibly while the torso preserves its width.
    p[:, 13, 0] = .35 + .1 * np.sin(np.arange(count) * 2*np.pi/count)
    p[:, 13, 1] = .3
    xy = p[..., :2] * 600 / (4 + p[..., 2:])
    xy = xy / np.array([1000, -600]) + [.5, .5]
    times = np.arange(count) * 33333
    observations = {'source': {'display_width': 1000, 'display_height': 600},
                    'frames': [{'timestamp_us': int(t), 'xy': x.tolist(), 'observed': [True]*17}
                               for t, x in zip(times, xy)]}
    reconstruction = {'normalization': {'focal_px': 600, 'reference_depth_m': 4.,
                                        'metric_scale_known': False},
                      'frames': [{'timestamp_us': int(t), 'joints_3d': x.tolist()}
                                 for t, x in zip(times, p)]}
    return observations, reconstruction


class QualityTests(unittest.TestCase):
    def test_matching_moving_projection_has_unit_retention_and_correlation(self):
        o, r = moving_example()
        result = audit_reconstruction(o, r)
        self.assertEqual(result['status'], 'no_diagnostic_failure_detected')
        self.assertFalse(result['accuracy_certified'])
        self.assertAlmostEqual(result['motion']['retention_ratio'], 1., places=10)
        self.assertAlmostEqual(result['motion']['temporal_correlation'], 1., places=10)
        self.assertLess(result['reprojection']['mean_error_pixels'], 1e-10)

    def test_nonzero_pixel_changes_do_not_pass_static_motion_regression(self):
        o, r = moving_example()
        # Tiny pose changes would pass the old image-hash inequality check.
        pose = np.asarray([f['joints_3d'] for f in r['frames']])
        pose = pose.mean(0) + .001*(pose-pose.mean(0))
        for f, p in zip(r['frames'], pose):
            f['joints_3d'] = p.tolist()
        result = audit_reconstruction(o, r)
        self.assertEqual(result['status'], 'diagnostic_failed')
        self.assertFalse(result['gates']['minimum_motion_retention']['ok'])
        self.assertAlmostEqual(result['motion']['retention_ratio'], .001, places=9)

    def test_explicit_hybrid_per_frame_weak_projection_is_used(self):
        o, r = moving_example()
        r['constraints'] = {'camera': {'model': 'weak_perspective_root_relative'}}
        for i, f in enumerate(r['frames']):
            scale = 160. if i < 15 else 170.
            points = np.asarray(f['joints_3d'])
            points[:, :2] *= 150./scale
            # Weak perspective deliberately ignores Z, unlike the raw camera.
            points[:, 2] = 1.
            f.update(joints_3d=points.tolist(), constraint_pixels_per_meter=scale)
        result = audit_reconstruction(o, r)
        self.assertLess(result['reprojection']['mean_error_pixels'], 1e-10)
        self.assertEqual(result['camera_assumptions']['model'], 'weak_perspective_root_relative')
        self.assertEqual(result['camera_assumptions']['per_frame_pixels_per_meter'][20], 170.)
        r['frames'][3]['constraint_pixels_per_meter'] = 0
        with self.assertRaisesRegex(ValueError, 'constraint_pixels_per_meter'):
            audit_reconstruction(o, r)

    def test_collapsed_shoulders_and_hips_are_flagged_per_frame(self):
        o, r = moving_example()
        for f in r['frames']:
            f['joints_3d'][11] = [.005, .5, 0]
            f['joints_3d'][14] = [-.005, .5, 0]
            f['joints_3d'][1] = [-.005, 0, 0]
            f['joints_3d'][4] = [.005, 0, 0]
        result = audit_reconstruction(o, r)
        self.assertFalse(result['gates']['collapsed_anatomy']['ok'])
        self.assertEqual(result['anatomy']['shoulder']['below_threshold_fraction'], 1.)
        self.assertEqual(len(result['anatomy']['per_frame']), 30)

    def test_missing_frames_mask_and_temporal_alignment_are_respected(self):
        o, r = moving_example()
        r['frames'][2]['joints_3d'] = None
        o['frames'][3]['observed'][13] = False
        result = audit_reconstruction(o, r)
        self.assertEqual(result['anatomy']['frames_with_3d'], 29)
        self.assertEqual(result['motion']['compared_joint_samples'], 29*16-1)
        changed = copy.deepcopy(r)
        changed['frames'][0]['timestamp_us'] += 1
        with self.assertRaisesRegex(ValueError, 'timestamps'):
            audit_reconstruction(o, changed)

    def test_static_source_is_inconclusive_for_motion_not_fake_pass(self):
        o, r = moving_example()
        for f in o['frames']:
            f['xy'] = o['frames'][0]['xy']
        result = audit_reconstruction(o, r)
        self.assertEqual(result['status'], 'inconclusive')
        self.assertIsNone(result['gates']['minimum_motion_retention']['ok'])

    def test_real_200_step_model_is_detected_as_collapsed(self):
        root = Path(__file__).resolve().parents[1] / 'runs/video-squat'
        if not (root/'reconstruction-final.json').exists():
            self.skipTest('Ignored local real-video diagnostic assets absent')
        o = json.loads((root/'observations.json').read_text())
        r = json.loads((root/'reconstruction-final.json').read_text())
        result = audit_reconstruction(o, r)
        self.assertEqual(result['status'], 'diagnostic_failed')
        self.assertLess(result['anatomy']['shoulder']['mean_m'], .02)
        self.assertLess(result['anatomy']['hip']['mean_m'], .06)
        self.assertLess(result['motion']['retention_ratio'], .2)
        self.assertFalse(result['gates']['collapsed_anatomy']['ok'])
        self.assertFalse(result['gates']['minimum_motion_retention']['ok'])
