"""Independent adversarial checks for gate completeness and original clocks."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from research.motion_lab.paired_capture import (
    audit_capture, audit_correspondences, decode_video_frames, load_capture,
)
from research.motion_lab.paired_demo import build_fixture
from research.tests.test_paired_capture import calibration, sequence, policy, annotations, frames, sync


class IndependentPairingReviewTests(unittest.TestCase):
    def test_cached_rgb_subset_cannot_approve_incomplete_full_video(self):
        # This reproduced a gate bypass during review: the full video failed
        # coverage, while cached first-two frames falsely reported 100%.
        with tempfile.TemporaryDirectory() as temporary:
            descriptor_path = build_fixture(Path(temporary) / 'fixture')
            descriptor = json.loads(descriptor_path.read_text())
            annotation_path = descriptor_path.parent / descriptor['annotations_2d']['path']
            annotation = json.loads(annotation_path.read_text())
            annotation['frames'] = annotation['frames'][:2]
            annotation_path.write_text(json.dumps(annotation))
            descriptor['annotations_2d']['sha256'] = hashlib.sha256(annotation_path.read_bytes()).hexdigest()
            descriptor['policy'].update(min_annotated_frames=2, min_frame_coverage=1., min_joint_coverage=1.)
            descriptor_path.write_text(json.dumps(descriptor))
            capture = load_capture(descriptor_path, allow_synthetic=True)
            decoded = list(decode_video_frames(capture))
            full = audit_capture(capture)
            self.assertFalse(full['paired_gate_passed'])
            self.assertAlmostEqual(full['frame_coverage'], 2 / 12)
            with self.assertRaises(ValueError):
                audit_capture(capture, frames=decoded[:2])

    def test_negative_original_pts_are_not_rebased_to_zero(self):
        records, labels, clock = frames(), annotations(), sync()
        for record in records:
            record['pts'] -= 2000
            record['video_timestamp_us'] -= 2000000
        for frame in labels['frames']:
            frame['video_timestamp_us'] -= 2000000
        for anchor in clock['anchors']:
            anchor['video_timestamp_us'] -= 2000000
        clock['offset_us'] = 1000000
        result = audit_correspondences(sequence=sequence(), calibration=calibration(),
            synchronization=clock, annotations=labels, frames=records, policy=policy())
        self.assertTrue(result['paired_gate_passed'])
        self.assertEqual(records[0]['video_timestamp_us'], -1000000)
        self.assertEqual(result['reprojection_px']['p95'], 0.)


if __name__ == '__main__':
    unittest.main()
