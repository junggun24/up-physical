import unittest

import numpy as np

from research.motion_lab.recovered_motion_fit import (
    RecoveryExample, align_recovery, apply_recovery, fit_recovery, recovery_experts,
)


class RecoveredMotionFitTest(unittest.TestCase):
    def test_training_reduces_distal_jitter_and_preserves_direct_rgb_frames(self):
        elapsed = np.arange(30) * 33_333
        truth = np.zeros((len(elapsed), 17, 3))
        truth[:, 13, 0] = .3 + elapsed * 2e-7
        raw = truth.copy()
        recovery = np.ones(len(raw), bool)
        recovery[[0, -1]] = False
        raw[recovery, 13, 0] += .06 * (-1.)**np.flatnonzero(recovery)
        shape = raw.copy()
        delta = recovery_experts(raw, elapsed, recovery, shape)
        row = RecoveryExample(raw, truth, np.ones(raw.shape[:2], bool), elapsed, delta)
        weights = fit_recovery([row], velocity_seconds=.06)
        output = apply_recovery(raw, delta, weights)
        np.testing.assert_array_equal(raw[~recovery], output[~recovery])
        self.assertLess(np.mean(abs(output[:, 13, 0] - truth[:, 13, 0])), .04)
        bare_speed = np.mean(abs(np.diff(raw[:, 13, 0]) - np.diff(truth[:, 13, 0])))
        new_speed = np.mean(abs(np.diff(output[:, 13, 0]) - np.diff(truth[:, 13, 0])))
        self.assertLess(new_speed, bare_speed)

    def test_correction_does_not_create_evidence_or_cross_an_unobserved_frame(self):
        pose = np.zeros((7, 17, 3))
        pose[3] = np.nan
        pose[4:, 13, 0] = .7
        time = np.arange(len(pose)) * 33_333
        deltas = recovery_experts(pose, time, np.ones(len(pose), bool), pose)
        output = apply_recovery(pose, deltas, np.ones(deltas.shape[1:]))
        np.testing.assert_allclose(output, pose, equal_nan=True, atol=1e-12)

    def test_image_blend_joins_existing_track_and_keeps_anchorless_motion(self):
        times = np.arange(15) * 33_333
        base = np.zeros((len(times), 17, 3))
        desired = base + .1 + np.arange(len(times))[:, None, None] * .01
        recovered = np.zeros(len(times), bool)
        recovered[2:13] = True
        result = align_recovery(base, desired, recovered, times)
        np.testing.assert_array_equal(result[~recovered], 0.)
        np.testing.assert_allclose(np.diff(result[recovered], axis=0),
                                   np.diff(desired[recovered], axis=0))
        self.assertLess(abs(result[2, 13, 0]), abs(desired[2, 13, 0]))
        np.testing.assert_allclose(align_recovery(base, desired, np.ones(len(times), bool), times), desired)


if __name__ == "__main__":
    unittest.main()
