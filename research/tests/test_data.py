import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

from research.motion_lab.data import (
    JOINT_NAMES, PoseSequence, load_sequence, save_sequence, project_sequence,
    split_sources, validate_disjoint_splits,
)


def sequence(source_id="trial-a"):
    positions = np.zeros((3, 17, 3), dtype=np.float32)
    positions[:, :, 2] = 2.0
    positions[:, :, 0] = 0.5
    return PoseSequence(source_id, "person-a", np.array([0, 16667, 33333]),
                        positions, np.ones((3, 17), dtype=bool),
                        {"source_type": "synthetic", "rights_basis": "hand-authored test"})


class MotionDataTest(unittest.TestCase):
    def test_round_trip_preserves_missing_mask_time_and_provenance(self):
        sample = sequence()
        sample.valid_mask[1, 5] = False
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sequence.json"
            save_sequence(sample, path)
            restored = load_sequence(path)
            np.testing.assert_array_equal(restored.timestamps_us, sample.timestamps_us)
            np.testing.assert_array_equal(restored.joints_3d, sample.joints_3d)
            np.testing.assert_array_equal(restored.valid_mask, sample.valid_mask)
            self.assertEqual(restored.provenance, sample.provenance)
            wire = json.loads(path.read_text())
            self.assertEqual(wire["units"], "meters")
            self.assertEqual(tuple(wire["joint_names"]), JOINT_NAMES)

    def test_rejects_bad_times_masks_and_nonfinite_values(self):
        sample = sequence()
        sample.timestamps_us[1] = 0
        with self.assertRaises(ValueError):
            sample.validate()
        sample = sequence()
        sample.joints_3d[1, 0, 0] = np.nan
        with self.assertRaises(ValueError):
            sample.validate()
        sample = sequence()
        sample.valid_mask = np.ones((3, 17), dtype=float)
        with self.assertRaises(ValueError):
            sample.validate()

    def test_rejects_unrecognized_joint_layout_units_and_json_nan(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sequence.json"
            save_sequence(sequence(), path)
            original = json.loads(path.read_text())
            for key, value in [("units", "centimeters"), ("joint_names", ["a"] * 17),
                               ("schema_version", "future")]:
                wire = dict(original)
                wire[key] = value
                path.write_text(json.dumps(wire))
                with self.assertRaises(ValueError):
                    load_sequence(path)
            path.write_text(json.dumps(original).replace("0.5", "NaN", 1))
            with self.assertRaises(ValueError):
                load_sequence(path)

    def test_json_coordinates_do_not_coerce_booleans_or_numeric_strings(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sequence.json"
            save_sequence(sequence(), path)
            original = json.loads(path.read_text())
            for value in [True, "0.5", None]:
                original["joints_3d"][0][0][0] = value
                path.write_text(json.dumps(original))
                with self.assertRaises(ValueError):
                    load_sequence(path)

    def test_file_and_frame_limits_fail_before_training_allocation(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "large.json"
            path.write_text(" " * 1025)
            with patch("research.motion_lab.data.MAX_SEQUENCE_BYTES", 1024):
                with self.assertRaises(ValueError):
                    load_sequence(path)
        with patch("research.motion_lab.data.MAX_SEQUENCE_FRAMES", 2):
            with self.assertRaises(ValueError):
                sequence().validate()

    def test_publication_refuses_overwrite_and_leaves_no_temporary_files(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sequence.json"
            save_sequence(sequence(), path)
            original = path.read_bytes()
            with self.assertRaises(FileExistsError):
                save_sequence(sequence("other-trial"), path)
            self.assertEqual(path.read_bytes(), original)
            self.assertEqual([p.name for p in Path(directory).iterdir()], ["sequence.json"])

    def test_projection_uses_camera_geometry_and_masks_behind_camera(self):
        sample = sequence()
        sample.joints_3d[0, 0] = [1.0, 2.0, 4.0]
        sample.joints_3d[1, 0, 2] = -1.0
        sample.valid_mask[2, 0] = False
        xy, visible = project_sequence(sample, np.eye(3), np.zeros(3), focal_length=2.0)
        np.testing.assert_allclose(xy[0, 0], [.5, 1.0])
        self.assertTrue(visible[0, 0])
        self.assertFalse(visible[1, 0])
        self.assertFalse(visible[2, 0])
        np.testing.assert_array_equal(xy[1:, 0], 0)
        with self.assertRaises(ValueError):
            project_sequence(sample, np.ones((3, 3)), np.zeros(3))

    def test_splits_are_order_independent_and_views_cannot_leak(self):
        samples = [sequence(f"original-{i}") for i in range(20)]
        samples += [sequence("original-4"), sequence("original-4")]
        first = split_sources(samples, seed=18)
        second = split_sources(list(reversed(samples)), seed=18)
        for name in first:
            self.assertEqual({x.source_id for x in first[name]}, {x.source_id for x in second[name]})
        validate_disjoint_splits(first)
        self.assertEqual(sum(len(v) for v in first.values()), len(samples))
        with self.assertRaises(ValueError):
            validate_disjoint_splits({"train": [samples[0]], "test": [samples[0]]})

    def test_raw_amc_hash_groups_renamed_aliases(self):
        first, alias = sequence("original-trial"), sequence("renamed-trial")
        first.provenance["amc_sha256"] = "a" * 64
        alias.provenance["amc_sha256"] = "a" * 64
        with self.assertRaises(ValueError):
            validate_disjoint_splits({"train": [first], "test": [alias]})
        samples = [sequence(f"other-{i}") for i in range(20)] + [first, alias]
        splits = split_sources(samples)
        memberships = [name for name, group in splits.items() if first in group or alias in group]
        self.assertEqual(len(memberships), 1)


if __name__ == "__main__":
    unittest.main()
