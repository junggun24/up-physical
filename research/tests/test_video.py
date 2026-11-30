from fractions import Fraction
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

from research.motion_lab.video import (
    FrameSampler, map_landmarks, pts_to_us, resolve_rotation,
    validate_observations, load_observations, save_observations, validate_requested_range,
)
from research.motion_lab.data import JOINT_NAMES


def raw_landmarks():
    return [{"x": .2 + i / 100, "y": .3 + i / 200,
             "visibility": .9, "presence": .8} for i in range(33)]


def observation_wire():
    raw = raw_landmarks()
    xy, confidence, observed = map_landmarks(raw, .5)
    return {
        "schema_version": "motion-lab-observations-v1",
        "joint_names": list(JOINT_NAMES),
        "coordinate_space": "image_normalized_x_right_y_down",
        "source": {"sha256": "a" * 64, "file_name": "diagnostic.mp4", "width": 640,
                   "height": 480, "display_width": 640, "display_height": 480,
                   "rotation_degrees": 0, "rotation_convention": "counterclockwise_applied_to_decoded_rgb",
                   "first_video_pts_us": 1_000_000, "sample_aspect_ratio": "1:1",
                   "color_transfer": "bt709", "display_metadata": {}},
        "model": {"sha256": "b" * 64, "file_name": "pose_landmarker_full.task",
                  "name": "MediaPipe PoseLandmarker", "mediapipe_version": "test",
                  "delegate": "CPU", "num_poses": 2},
        "decoder": {"name": "PyAV", "version": "test", "pts_policy": "frame.pts * frame.time_base"},
        "range": {"start_us": 0, "duration_us": 1_000_000, "origin_source_time_us": 0},
        "parameters": {"max_fps": 30, "max_side": 960, "min_confidence": .5},
        "mapping": {"name": "mediapipe33_to_motionlab17-v1"},
        "frames": [{"timestamp_us": 0, "source_time_us": 0, "source_pts": 30,
                    "time_base": [1, 30], "status": "observed", "detected_people": 1,
                    "xy": xy, "confidence": confidence, "observed": observed,
                    "raw_landmarks": raw}],
    }


class VideoObservationTest(unittest.TestCase):
    def test_pts_and_subsampling_preserve_irregular_presentation_times(self):
        self.assertEqual(pts_to_us(1001, Fraction(1, 30000)), 33367)
        sampler = FrameSampler(30)
        pts = [0, 16_000, 35_000, 50_000, 69_000, 105_000]
        self.assertEqual([t for t in pts if sampler.accept(t)], [0, 35_000, 69_000, 105_000])
        with self.assertRaises(ValueError):
            pts_to_us(None, Fraction(1, 30))
        with self.assertRaises(ValueError):
            FrameSampler(0)

    def test_integer_microsecond_rounding_does_not_halve_30fps(self):
        timestamps = [pts_to_us(i, Fraction(1, 30)) for i in range(30)]
        sampler = FrameSampler(30)
        self.assertEqual([t for t in timestamps if sampler.accept(t)], timestamps)

    def test_mapping_uses_xy_only_and_derived_midpoints(self):
        raw = raw_landmarks()
        xy, confidence, observed = map_landmarks(raw, .5)
        np.testing.assert_allclose(xy[0], np.mean([[raw[i]["x"], raw[i]["y"]] for i in [23, 24]], axis=0))
        np.testing.assert_allclose(xy[15], [raw[14]["x"], raw[14]["y"]])
        self.assertEqual(len(xy), 17)
        self.assertTrue(all(observed))
        np.testing.assert_allclose(confidence, .8)
        self.assertNotIn("z", str(raw))

    def test_low_confidence_and_out_of_image_are_not_clamped_observations(self):
        raw = raw_landmarks()
        raw[23]["x"] = 1.2
        raw[14]["visibility"] = .1
        xy, confidence, observed = map_landmarks(raw, .5)
        self.assertFalse(observed[0])
        self.assertFalse(observed[15])
        self.assertEqual(xy[0], [0., 0.])
        self.assertEqual(raw[23]["x"], 1.2)
        self.assertEqual(confidence[15], .1)

    def test_rotation_is_explicit_and_nonquarter_turns_are_rejected(self):
        self.assertEqual(resolve_rotation({"tags": {"rotate": "90"}}), -90)
        self.assertEqual(resolve_rotation({"side_data_list": [{"rotation": -90}]}), -90)
        with self.assertRaises(ValueError):
            resolve_rotation({"side_data_list": [{"rotation": 45}]})
        matrix = "\n00000000: 0 -65536 0\n00000001: 65536 0 0\n00000002: 0 0 1073741824\n"
        self.assertEqual(resolve_rotation({"side_data_list": [{"displaymatrix": matrix}]}), 90)
        with self.assertRaises(ValueError):
            resolve_rotation({"side_data_list": [{"displaymatrix": matrix, "rotation": -90}]})

    def test_requested_range_cannot_extend_beyond_source_or_unknown_duration(self):
        with self.assertRaisesRegex(ValueError, "exceeds"):
            validate_requested_range({"duration": "8.0"}, 0, 10)
        with self.assertRaisesRegex(ValueError, "exceeds"):
            validate_requested_range({"duration_ts": 300, "time_base": "1/30"}, 2, 9)
        self.assertEqual(validate_requested_range({"duration_ts": 300, "time_base": "1/30"}, 2, 8), 10_000_000)
        with self.assertRaisesRegex(ValueError, "duration"):
            validate_requested_range({}, 0, 10)

    def test_schema_round_trip_and_atomic_no_overwrite(self):
        wire = observation_wire()
        validate_observations(wire)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "observations.json"
            save_observations(wire, path)
            self.assertEqual(load_observations(path), wire)
            with self.assertRaises(FileExistsError):
                save_observations(wire, path)

    def test_loader_rejects_numeric_coercion_fake_observations_and_pts_relabeling(self):
        mutations = [
            lambda w: w["frames"][0]["xy"][0].__setitem__(0, True),
            lambda w: w["frames"][0]["observed"].__setitem__(0, 1),
            lambda w: w["frames"][0].__setitem__("source_pts", 60),
            lambda w: w["frames"][0].__setitem__("status", "missing"),
            lambda w: w["frames"][0]["xy"][0].__setitem__(0, .99),
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "bad.json"
            for mutate in mutations:
                wire = observation_wire()
                mutate(wire)
                path.write_text(json.dumps(wire))
                with self.assertRaises(ValueError):
                    load_observations(path)

    def test_duplicate_timestamp_and_file_limit_fail_closed(self):
        wire = observation_wire()
        wire["frames"].append(dict(wire["frames"][0]))
        with self.assertRaises(ValueError):
            validate_observations(wire)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "large.json"
            path.write_bytes(b" " * 1025)
            with patch("research.motion_lab.video.MAX_OBSERVATION_BYTES", 1024):
                with self.assertRaises(ValueError):
                    load_observations(path)


if __name__ == "__main__":
    unittest.main()
