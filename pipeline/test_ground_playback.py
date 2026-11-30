import copy
import unittest

import numpy as np

from ground_playback import bounded_translation, ground, solve_leg, support_labels


def sample():
    frames, raw = [], []
    for i in range(35):
        pts = [dict(x=.5, y=.5, z=0., visibility=.98) for _ in range(33)]
        for j in [11, 12, 23, 24]:
            pts[j].update(y=.40 if j < 23 else .55)
        for j in [27, 29, 31]:
            pts[j].update(x=.49, y=.92)
        for j in [28, 30, 32]:
            pts[j].update(x=.53, y=.84)
        if 11 <= i <= 18:
            for j in range(27, 33):
                pts[j]["y"] -= .23
        if i == 25:
            for j in [11, 12]:
                pts[j]["y"] = .65
        raw.append(dict(timestamp_us=i * 33_333, image_landmarks=pts))
        rig = {}
        for name, offset in [("Hips", [0., 0., 0.]), ("LeftThigh", [.1, .0, .0]),
                             ("LeftShin", [.0, -.42, .09]), ("LeftFoot", [.0, -.38, -.09])]:
            transform = np.eye(4)
            transform[:3, 3] = offset
            if name == "LeftShin" and i == 25:
                transform[:3, :3] = [[1, 0, 0], [0, .5, -.8660254], [0, .8660254, .5]]
            rig[name] = transform.T.ravel().tolist()
        frames.append(dict(t=i * 33_333, inferred=i == 25, referenceUs=None, absent=False,
                           rig=rig, endpoints={"LeftFoot": [.1, -.80, .0]}))
    return frames, raw


class GroundPlaybackTest(unittest.TestCase):
    def test_two_link_solver_keeps_lengths_bend_side_and_reachability(self):
        hip = np.zeros(3)
        for target in ([0., -1.5, .0], [.1, -.6, .2], [0., -.01, .0]):
            for sign in (-1, 1):
                pole = np.array([sign, .0, .0])
                knee, ankle = solve_leg(hip, np.array(target), pole, .46, .40)
                self.assertAlmostEqual(np.linalg.norm(knee - hip), .46)
                self.assertAlmostEqual(np.linalg.norm(ankle - knee), .40)
                axis = ankle / np.linalg.norm(ankle)
                self.assertGreater((knee - axis * (knee @ axis)) @ pole, 0.)
                self.assertLess(np.linalg.norm(ankle), .86)

    def test_short_observation_failure_and_flight_remain_distinct(self):
        frames, raw = sample()
        ts = np.array([f["t"] for f in frames])
        labels, borrowed = support_labels(raw, ts)
        np.testing.assert_array_equal(labels[11:19], -1)
        self.assertEqual(labels[25], 0)
        self.assertTrue(borrowed[25, 0])

    def test_root_path_has_zero_edges_and_bounded_speed_despite_spike(self):
        ts = np.arange(20) * 33_333
        desired = np.zeros((20, 3))
        desired[4:-3] = [.11, -.07, .09]
        desired[10] += [.0, .0, -1.5]
        offset = bounded_translation(ts, desired)
        self.assertTrue(np.any(offset))
        np.testing.assert_array_equal(offset[[0, -1]], 0.)
        speed = np.linalg.norm(np.diff(offset, axis=0), axis=1) / (np.diff(ts) * 1e-6)
        self.assertLessEqual(speed.max(), 1.30 + 1e-9)

    def test_only_selected_stance_changes_and_inferred_pose_uses_neighboring_bend(self):
        frames, raw = sample()
        original = copy.deepcopy(frames)
        soles = {s + "Foot": np.array([[-.02, -.06, -.04, 1.], [.02, -.06, .06, 1.]])
                 for s in ("Left", "Right")}
        parents = {"LeftFoot": "LeftShin", "LeftShin": "LeftThigh", "LeftThigh": "Hips"}
        report = ground(frames, raw, soles, parents, "LeftFoot", 25 * 33_333)
        self.assertEqual(len(report["sections"]), 1)
        self.assertTrue(report["frames"][25]["neighbor_bend_rotation"])
        anchor = report["frames"][25]["anchor_xyz_m"]
        self.assertLess(np.linalg.norm(np.array(report["frames"][25]["sole_after_xyz_m"]) - anchor), .02)
        for a, b, status in zip(original, frames, report["frames"]):
            if status["support"] is None:
                self.assertEqual(a, b)
            else:
                for name in ("LeftThigh", "LeftShin", "LeftFoot"):
                    self.assertEqual(a["rig"][name][12:], b["rig"][name][12:])
        with self.assertRaisesRegex(ValueError, "No detected support"):
            ground(original, raw, soles, parents, "LeftFoot", 15 * 33_333)


if __name__ == "__main__":
    unittest.main()
