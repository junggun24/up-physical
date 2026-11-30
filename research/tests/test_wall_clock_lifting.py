import unittest

import numpy as np

from research.motion_lab.multiview_lifter import context_indices
from research.motion_lab.wall_clock_lifting import time_context_indices


class WallClockLiftingTests(unittest.TestCase):
    def test_matches_existing_windows_at_training_cadence(self):
        time = np.arange(14) * 40_000
        state = np.ones(14, dtype=int)
        np.testing.assert_array_equal(time_context_indices(time, state, 3, 40_000),
                                      context_indices(time, state, 3))

    def test_sixty_fps_context_keeps_elapsed_lookahead_and_center(self):
        time = np.rint(np.arange(49) * 1e6 / 60).astype(int)
        row = time_context_indices(time, np.ones(49), 7, 40_000)[24]
        self.assertEqual(row[7], 24)
        self.assertLessEqual(abs(time[row[-1]] - time[24] - 280_000), 8_334)

    def test_never_samples_across_missing_frame_or_reacquisition(self):
        time = np.arange(12) * 20_000
        state = np.ones(12, dtype=int)
        state[4] = 0
        state[7] = 2
        table = time_context_indices(time, state, 3, 40_000)
        self.assertLessEqual(table[3].max(), 3)
        self.assertEqual(table[4].tolist(), [4] * 7)
        self.assertEqual(table[5].min(), 5)
        self.assertEqual(table[6].max(), 6)
        self.assertEqual(table[7].min(), 7)
