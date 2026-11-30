"""Real-2D inference plumbing checks; no claim of measured 3D accuracy."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
from unittest.mock import patch
import unittest

import numpy as np
import torch

from research.motion_lab.inference import normalize_frame, infer_frames, reconstruct
from research.motion_lab.training import CHECKPOINT_VERSION
from research.motion_lab.data import JOINT_NAMES
from research.motion_lab.video import save_observations
from research.tests.test_video import observation_wire
from research.motion_lab.model import TemporalPoseModel


def observations(count=40):
    xy = np.zeros((17, 2), dtype=float)
    for j in range(17):
        xy[j] = [.5 + .01 * (j % 3), .6 - j * .01]
    return {
        "source": {"display_width": 1280, "display_height": 720},
        "frames": [{"timestamp_us": i * 33333 + 12000, "source_time_us": i * 33333 + 2012000,
                    "source_pts": i + 40, "time_base": [1, 30], "status": "observed",
                    "xy": (xy + [i*.0001, 0]).tolist(), "confidence": [.9]*17, "observed": [True]*17}
                   for i in range(count)],
    }


class InferenceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        torch.set_num_threads(1)

    def test_pixel_focal_and_y_flip_preserve_aspect(self):
        frame = observations(1)["frames"][0]
        frame["xy"][0] = [.5, .5]
        frame["xy"][1] = [.6, .4]
        x = normalize_frame(frame, width=1280, height=720, focal_px=720, delta_seconds=.033333)
        np.testing.assert_allclose(x[1, :2], [128/720, .1], atol=1e-6)
        self.assertAlmostEqual(float(x[1, 2]), .9, places=6)
        self.assertEqual(float(x[1, 3]), 1.)
        self.assertAlmostEqual(float(x[1, 4]), .033333, places=6)
        x2 = normalize_frame(frame, width=1280, height=720, focal_px=1440, delta_seconds=.033333)
        np.testing.assert_allclose(x2[1, :2], x[1, :2]/2, atol=1e-6)

    def test_missing_frame_stays_null_and_is_a_context_boundary(self):
        torch.manual_seed(5)
        model = TemporalPoseModel(channels=16, blocks=1)
        document = observations(12)
        document["frames"][5]["status"] = "missing"
        document["frames"][5]["observed"] = [False]*17
        a, _ = infer_frames(document, model, torch.device("cpu"), window=9, batch_size=4)
        changed = copy.deepcopy(document)
        for frame in changed["frames"][:5]:
            frame["xy"][3][0] += .4
        b, _ = infer_frames(changed, model, torch.device("cpu"), window=9, batch_size=4)
        self.assertIsNone(a[5]["joints_3d"])
        for i in range(6, 12):
            np.testing.assert_array_equal(a[i]["joints_3d"], b[i]["joints_3d"])

    def test_gap_and_insufficient_torso_break_context(self):
        model = TemporalPoseModel(channels=16, blocks=1)
        document = observations(8)
        document["frames"][2]["observed"][0] = False
        for frame in document["frames"][4:]:
            frame["timestamp_us"] += 500000
            frame["source_time_us"] += 500000
        out, _ = infer_frames(document, model, torch.device("cpu"), window=9)
        self.assertIsNone(out[2]["joints_3d"])
        self.assertEqual(out[2]["status"], "insufficient_observations")
        changed = copy.deepcopy(document)
        changed["frames"][3]["xy"][1][0] += .3
        out2, _ = infer_frames(changed, model, torch.device("cpu"), window=9)
        np.testing.assert_array_equal(out[4]["joints_3d"], out2[4]["joints_3d"])

    def test_batch_boundaries_do_not_change_context_or_pts(self):
        torch.manual_seed(3)
        model = TemporalPoseModel(channels=16, blocks=2)
        document = observations()
        a, meta = infer_frames(document, model, torch.device("cpu"), window=9, batch_size=1)
        b, _ = infer_frames(document, model, torch.device("cpu"), window=9, batch_size=7)
        self.assertEqual(meta["focal_origin"], "assumed_display_height")
        self.assertFalse(meta["metric_scale_known"])
        for source, left, right in zip(document["frames"], a, b):
            self.assertEqual(left["timestamp_us"], source["timestamp_us"])
            self.assertEqual(left["source_time_us"], source["source_time_us"])
            self.assertEqual(left["source_pts"], source["source_pts"])
            np.testing.assert_allclose(left["joints_3d"], right["joints_3d"], rtol=1e-5, atol=1e-6)
            self.assertEqual(left["observed"], source["observed"])

    def test_reconstruction_loads_real_schema_checkpoint_and_publishes_atomically(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            observations_path, checkpoint_path, output = root/"observations.json", root/"model.pt", root/"pose.json"
            wire = observation_wire()
            save_observations(wire, observations_path)
            model = TemporalPoseModel(channels=16, blocks=1)
            torch.save({"version": CHECKPOINT_VERSION, "joint_names": list(JOINT_NAMES), "step": 0,
                        "identity": {"model": model.config, "window": 9, "initialization": "random diagnostic"},
                        "model_state": model.state_dict()}, checkpoint_path)
            report = reconstruct(observations_path, checkpoint_path, output, device="cpu")
            saved = json.loads(output.read_text())
            self.assertEqual(saved, report)
            self.assertEqual(report["schema_version"], "motion-lab-reconstruction-v1")
            self.assertEqual(report["summary"]["inferred_frames"], 1)
            self.assertEqual(report["checkpoint"]["sha256"], hashlib.sha256(checkpoint_path.read_bytes()).hexdigest())
            self.assertEqual(report["source"], wire["source"])
            self.assertEqual(report["frames"][0]["source_pts"], wire["frames"][0]["source_pts"])
            with self.assertRaises(FileExistsError):
                reconstruct(observations_path, checkpoint_path, output, device="cpu")
            failed_output = root/"gpu-failure.json"
            with patch("torch.cuda.is_available", return_value=False):
                with self.assertRaisesRegex(RuntimeError, "CUDA"):
                    reconstruct(observations_path, checkpoint_path, failed_output, device="cuda")
            self.assertFalse(failed_output.exists())

    def test_replaced_input_during_inference_is_not_published_with_wrong_hash(self):
        for replaced in ("observations", "checkpoint"):
            with self.subTest(replaced=replaced), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                observations_path, checkpoint_path = root/"observations.json", root/"model.pt"
                output = root/"race.json"
                save_observations(observation_wire(), observations_path)
                model = TemporalPoseModel(channels=16, blocks=1)
                torch.save({"version": CHECKPOINT_VERSION, "joint_names": list(JOINT_NAMES), "step": 0,
                            "identity": {"model": model.config, "window": 9, "initialization": "random diagnostic"},
                            "model_state": model.state_dict()}, checkpoint_path)
                def replace_after_forward(*args, **kwargs):
                    result = infer_frames(*args, **kwargs)
                    path = observations_path if replaced == "observations" else checkpoint_path
                    path.write_bytes(b"replaced while model inference was running")
                    return result
                with patch("research.motion_lab.inference.infer_frames", side_effect=replace_after_forward):
                    with self.assertRaisesRegex(ValueError, "changed during reconstruction"):
                        reconstruct(observations_path, checkpoint_path, output, device="cpu")
                self.assertFalse(output.exists())

    def test_outputs_depend_on_own_weights_and_not_extra_world_coordinates(self):
        torch.manual_seed(5)
        model = TemporalPoseModel(channels=16, blocks=1)
        document = observations(5)
        a, _ = infer_frames(document, model, torch.device("cpu"), window=9)
        with_world = copy.deepcopy(document)
        for frame in with_world["frames"]:
            frame["world_landmarks"] = [[1000, 2000, 3000]] * 33
        b, _ = infer_frames(with_world, model, torch.device("cpu"), window=9)
        self.assertEqual(a, b)
        for parameter in model.parameters():
            parameter.data.zero_()
        c, _ = infer_frames(document, model, torch.device("cpu"), window=9)
        self.assertGreater(np.linalg.norm(np.array(a[0]["joints_3d"])), 0)
        np.testing.assert_array_equal(c[0]["joints_3d"], np.zeros((17, 3)))


if __name__ == "__main__":
    unittest.main()
