"""Training-path checks; these are not real-video reconstruction benchmarks."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
import torch

from research.motion_lab.data import PoseSequence, save_sequence
from research.motion_lab.model import TemporalPoseModel
from research.motion_lab.runtime import select_device
from research.motion_lab.training import fit, evaluate_checkpoint, make_camera_sample


def sequence(source="sample", frames=9):
    t = np.arange(frames, dtype=np.int64) * 33333
    xyz = np.zeros((frames, 17, 3), dtype=np.float32)
    for j in range(1, 17):
        xyz[:, j, 0] = (j % 3 - 1) * .15
        xyz[:, j, 1] = j * .035
        xyz[:, j, 2] = np.sin(np.arange(frames) * .2 + j) * .05
    return PoseSequence(source, source, t, xyz, np.ones((frames, 17), dtype=bool),
                        {"source_type": "synthetic", "rights_basis": "self-authored diagnostic, not captured motion"})


class TrainingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        torch.set_num_threads(1)

    def test_model_has_real_gradient_and_root_relative_output(self):
        torch.manual_seed(4)
        model = TemporalPoseModel(channels=32, blocks=2)
        x = torch.randn(2, 9, 17, 5)
        target = torch.randn(2, 9, 17, 3)
        output = model(x)
        self.assertEqual(tuple(output.shape), (2, 9, 17, 3))
        torch.testing.assert_close(output[:, :, 0], torch.zeros(2, 9, 3))
        loss = ((output - target) ** 2).mean()
        loss.backward()
        self.assertTrue(any(p.grad is not None and p.grad.abs().sum() > 0 for p in model.parameters()))
        self.assertTrue(all(torch.isfinite(p.grad).all() for p in model.parameters() if p.grad is not None))

    def test_requested_gpu_never_silently_falls_back(self):
        with patch("torch.cuda.is_available", return_value=False):
            with self.assertRaisesRegex(RuntimeError, "CUDA"):
                select_device("cuda")
        with patch("torch.backends.mps.is_available", return_value=False):
            with self.assertRaisesRegex(RuntimeError, "MPS"):
                select_device("mps")
        self.assertEqual(str(select_device("cpu")), "cpu")

    def test_projection_target_uses_same_camera_and_masks(self):
        seq = sequence()
        rotation = np.array([[0, 0, 1], [0, 1, 0], [-1, 0, 0]], dtype=np.float32)
        x, y, mask = make_camera_sample(seq, rotation=rotation, dropout=0, rng=np.random.default_rng(0))
        expected = (seq.joints_3d - seq.joints_3d[:, :1]) @ rotation.T
        np.testing.assert_allclose(y, expected, atol=1e-6)
        self.assertTrue(mask[:, 1:].all())
        self.assertFalse(mask[:, 0].any())
        self.assertEqual(x.shape, (9, 17, 5))
        self.assertAlmostEqual(float(x[1, 0, 4]), .033333, places=6)

    def test_source_overlap_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            p = Path(directory) / "one.json"
            save_sequence(sequence(), p)
            with self.assertRaisesRegex(ValueError, "source"):
                fit([p], [p], Path(directory)/"run", steps=1, device="cpu", channels=16, blocks=1)

    def test_estimated_labels_and_renamed_raw_source_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            a, b = sequence("a"), sequence("renamed-a")
            for seq in (a, b):
                seq.provenance["amc_sha256"] = "a" * 64
            save_sequence(a, root/"a.json")
            save_sequence(b, root/"b.json")
            with self.assertRaisesRegex(ValueError, "raw source"):
                fit([root/"a.json"], [root/"b.json"], root/"bad", steps=1, device="cpu")
            estimated = sequence("estimated")
            estimated.provenance["source_type"] = "estimated"
            save_sequence(estimated, root/"estimated.json")
            with self.assertRaisesRegex(ValueError, "independent 3D"):
                fit([root/"estimated.json"], [root/"a.json"], root/"bad2", steps=1, device="cpu")

    def test_raw_validation_alias_is_marked_as_reused_selection_data(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            train, val, renamed = sequence("train"), sequence("validation"), sequence("renamed-validation")
            train.provenance["amc_sha256"] = "a" * 64
            val.provenance["amc_sha256"] = "b" * 64
            renamed.provenance["amc_sha256"] = "b" * 64
            for filename, seq in [("train", train), ("val", val), ("renamed", renamed)]:
                save_sequence(seq, root/f"{filename}.json")
            fit([root/"train.json"], [root/"val.json"], root/"run", steps=1,
                window=9, channels=16, blocks=1, device="cpu")
            report = evaluate_checkpoint(root/"run"/"checkpoint.pt", [root/"renamed.json"], device="cpu")
            self.assertTrue(report["validation_sources_reused"])

    def test_budget_can_expire_before_training_without_success_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            save_sequence(sequence("train"), root/"a.json")
            save_sequence(sequence("validation"), root/"b.json")
            with self.assertRaises(TimeoutError):
                fit([root/"a.json"], [root/"b.json"], root/"run", steps=1,
                    window=9, device="cpu", max_seconds=1e-12)
            self.assertFalse((root/"run"/"report.json").exists())

    def test_small_diagnostic_overfits_and_resumes_exactly(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            train = root / "train.json"
            val = root / "val.json"
            save_sequence(sequence("training"), train)
            save_sequence(sequence("validation"), val)
            options = dict(device="cpu", channels=32, blocks=1, window=9, seed=8,
                           learning_rate=.005, dropout=0, random_camera=False, max_seconds=30)
            full = fit([train], [val], root/"full", steps=30, **options)
            self.assertLess(full["training_loss_final_m2"], full["training_loss_initial_m2"] * .3)
            fit([train], [val], root/"part", steps=12, **options)
            resumed = fit([train], [val], root/"resumed", steps=30,
                          resume=root/"part"/"checkpoint.pt", **options)
            a = torch.load(root/"full"/"checkpoint.pt", weights_only=True, map_location="cpu")
            b = torch.load(root/"resumed"/"checkpoint.pt", weights_only=True, map_location="cpu")
            self.assertEqual(resumed["completed_steps"], 30)
            for key in a["model_state"]:
                torch.testing.assert_close(a["model_state"][key], b["model_state"][key], rtol=0, atol=0)
            result = evaluate_checkpoint(root/"resumed"/"checkpoint.pt", [val], device="cpu")
            self.assertTrue(np.isfinite(result["mpjpe_m"]))
            self.assertEqual(result["evaluation_scope"], "source-disjoint; subject independence not established")
            with self.assertRaisesRegex(ValueError, "training source"):
                evaluate_checkpoint(root/"full"/"checkpoint.pt", [train], device="cpu")
            changed = sequence("training")
            changed.joints_3d[:, 1, 0] += .01
            changed_path = root/"changed-train.json"
            save_sequence(changed, changed_path)
            with self.assertRaisesRegex(ValueError, "identity"):
                fit([changed_path], [val], root/"wrong", steps=31, resume=root/"part"/"checkpoint.pt", **options)


if __name__ == "__main__":
    unittest.main()
