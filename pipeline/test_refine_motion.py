import copy
import unittest

import numpy as np

from refine_motion import quiet_foot, refine


def fixture():
    frames = []
    for i in range(21):
        world = [dict(x=.0, y=.0, z=.0, visibility=.95) for _ in range(33)]
        for j in (11, 12, 23, 24):
            world[j].update(x=.15 if j % 2 else -.15, y=-.45 if j < 23 else .0)
        world[14].update(x=-.29 + i * .004, y=-.49, z=-.12)
        world[16].update(x=-.45 + i * .012, y=-.54, z=-.22)
        image = [p | dict(x=.5 + .2 * p["x"], y=.5 + .2 * p["y"]) for p in world]
        frames.append(dict(timestamp_us=i * 16_667, landmarks=world, image_landmarks=image))
    return frames


class MotionRefinementTest(unittest.TestCase):
    def test_held_out_wrist_moves_toward_projected_trajectory_only_with_consistent_evidence(self):
        for scenario in ("persistent", "weak", "single"):
            with self.subTest(scenario=scenario):
                frames = fixture()
                # Camera calibration uses the independently positioned torso/legs.
                for f in frames:
                    world = f["landmarks"]
                    for j in (25, 26, 27, 28):
                        world[j].update(x=.13 if j % 2 else -.13, y=.36 if j < 27 else .70)
                    world[14].update(x=-.21, y=-.42)
                    world[16].update(x=-.45, y=-.48)
                    f["image_landmarks"] = [pt | dict(x=.5 + .17 * pt["x"], y=.5 + .22 * pt["y"])
                                            for pt in world]
                ids = (10,) if scenario == "single" else range(8, 13)
                for i in ids:
                    frames[i]["landmarks"][16]["x"] += .12
                    if scenario == "weak":
                        frames[i]["image_landmarks"][16]["visibility"] = .55
                original = copy.deepcopy(frames)
                report = refine(frames)
                candidates = [e for e in report["events"] if e["reason"] == "held-out wrist projection"]
                if scenario == "persistent":
                    self.assertTrue(candidates)
                    self.assertLess(frames[10]["landmarks"][16]["x"], original[10]["landmarks"][16]["x"])
                    self.assertEqual(original[10]["image_landmarks"], frames[10]["image_landmarks"])
                    for joint in (18, 20, 22):
                        self.assertAlmostEqual(frames[10]["landmarks"][joint]["x"] - frames[10]["landmarks"][16]["x"],
                                               original[10]["landmarks"][joint]["x"] - original[10]["landmarks"][16]["x"])
                else:
                    self.assertFalse(candidates)

    def test_depth_excursion_repairs_both_arm_links_and_preserves_observations(self):
        frames = fixture()
        for i in (10, 11):
            frames[i]["landmarks"][14]["z"] = .10
            frames[i]["landmarks"][16]["z"] = .24
        raw = copy.deepcopy(frames)
        report = refine(frames)
        self.assertEqual(report["changed_frames"], 2)
        self.assertTrue(any(e["reason"] == "coupled arm depth reversal" for e in report["events"]))
        for i in (10, 11):
            self.assertAlmostEqual(frames[i]["landmarks"][14]["z"], -.12)
            self.assertAlmostEqual(frames[i]["landmarks"][16]["z"], -.22)
        for a, b in zip(raw, frames):
            self.assertEqual(a["timestamp_us"], b["timestamp_us"])
            self.assertEqual(a["image_landmarks"], b["image_landmarks"])
            for p, q in zip(a["landmarks"], b["landmarks"]):
                for k in ("x", "y", "visibility"):
                    self.assertEqual(p[k], q[k])

    def test_actual_screen_turn_missing_witness_or_sustained_depth_turn_is_preserved(self):
        for scenario in ("screen", "missing", "sustained"):
            with self.subTest(scenario=scenario):
                frames = fixture()
                ids = range(10, 18) if scenario == "sustained" else (10, 11)
                for i in ids:
                    frames[i]["landmarks"][14]["z"] = .12
                    if scenario == "screen":
                        frames[i]["image_landmarks"][14]["x"] += .13
                if scenario == "missing":
                    frames[9]["landmarks"] = None
                    frames[9]["image_landmarks"] = None
                raw = copy.deepcopy(frames)
                refine(frames)
                self.assertEqual(raw, frames)

    def test_projected_foot_does_not_lock_moving_or_airborne_foot(self):
        world = np.zeros((9, 33, 4))
        image = np.full((9, 33, 4), .5)
        world[:, :, 3] = image[:, :, 3] = .95
        world[:, 27, 1] = .35
        world[4, 27, 2] = .1
        for scenario in ("quiet", "lifted", "moving"):
            with self.subTest(scenario=scenario):
                screen = image.copy()
                if scenario == "lifted":
                    screen[:, 27, 1] -= .15
                if scenario == "moving":
                    screen[:, [27, 29, 31], 0] += np.arange(9)[:, None] * .012
                offset = np.zeros((9, 33))
                events = quiet_foot(np.arange(9) * 16_667, world, screen, 27,
                                    np.full(9, .1), np.ones(9, dtype=bool), offset)
                self.assertEqual(len(events), int(scenario == "quiet"))
                self.assertEqual(offset[4, 27], -.10 if scenario == "quiet" else .0)


if __name__ == "__main__":
    unittest.main()
