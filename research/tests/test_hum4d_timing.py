"""Temporal mapping regressions use authored arrays, not claimed sync truth."""
import unittest
import numpy as np
from research.motion_lab.hum4d_timing import sample_pose_rows, source_range_diagnostics


class Hum4dTimingTests(unittest.TestCase):
    def test_explicit_row_offset_rate_and_interpolation(self):
        points = np.arange(5.)[:, None, None] * np.ones((5, 2, 3))
        mask = np.ones((5, 2), bool)
        sampled, valid, details = sample_pose_rows(points, mask, [0, 1, 2], offset_rows=.5, rate=1.5)
        np.testing.assert_allclose(sampled[:, 0, 0], [.5, 2., 3.5])
        self.assertTrue(valid.all())
        self.assertEqual(details['source_rows'], [.5, 2., 3.5])

    def test_outside_rows_are_masked_without_wrap_or_extrapolation(self):
        points = np.ones((4, 2, 3)); mask = np.ones((4, 2), bool)
        sampled, valid, details = sample_pose_rows(points, mask, [0, 1, 4], offset_rows=-1)
        self.assertFalse(valid[0].any()); self.assertTrue(valid[1:].all())
        self.assertTrue((sampled[0] == 0).all())
        self.assertEqual(details['outside_source_frames'], 1)

    def test_interpolation_requires_both_endpoints_valid(self):
        points = np.ones((3, 2, 3)); mask = np.ones((3, 2), bool); mask[1, 0] = False
        sampled, valid, _ = sample_pose_rows(points, mask, [0, .5, 2])
        self.assertTrue(valid[0, 0]); self.assertFalse(valid[1, 0]); self.assertTrue(valid[2, 0])
        self.assertTrue((sampled[1, 0] == 0).all())

    def test_bad_mapping_and_time_order_fail(self):
        points = np.ones((3, 2, 3)); mask = np.ones((3, 2), bool)
        for kwargs in ({'rate': 0}, {'rate': float('inf')}, {'offset_rows': True}):
            with self.assertRaises(ValueError): sample_pose_rows(points, mask, [0, 1], **kwargs)
        for rows in ([1, 0], [0, 0], [0, float('nan')]):
            with self.assertRaises(ValueError): sample_pose_rows(points, mask, rows)

    def test_source_ranges_are_evidence_not_automatic_rgb_offsets(self):
        result = source_range_diagnostics(frame_start=405, frame_end=600, label_frames=196,
                                          image_timestamps_us=np.arange(415, dtype=np.int64) * 66667,
                                          published_fps=15)
        self.assertTrue(result['declared_range_matches_label_count'])
        self.assertEqual(result['unassigned_rgb_frames'], 219)
        self.assertIsNone(result['verified_rgb_row_offset'])
        self.assertFalse(result['physical_sync_verified'])

    def test_source_range_count_disagreement_is_retained(self):
        result = source_range_diagnostics(frame_start=165, frame_end=477, label_frames=301,
                                          image_timestamps_us=np.arange(301, dtype=np.int64) * 66667,
                                          published_fps=15)
        self.assertFalse(result['declared_range_matches_label_count'])
        self.assertEqual(result['declared_range_frame_count'], 313)
