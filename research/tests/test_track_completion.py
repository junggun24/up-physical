import unittest

import numpy as np

from research.motion_lab.track_completion import choose_bracketed_observations


class TrackCompletionTest(unittest.TestCase):
    def setUp(self):
        rng = np.random.default_rng(17)
        self.coco = np.ones((8, 17, 3))
        self.coco[..., :2] = rng.uniform(40., 85., size=(17, 2)) + np.arange(8)[:, None, None]
        self.coco[:, [5, 6], :2] = np.array([[40, 42], [58, 42]]) + np.arange(8)[:, None, None]
        self.coco[:, [11, 12], :2] = np.array([[42, 77], [58, 77]]) + np.arange(8)[:, None, None]
        self.times = np.arange(8)*33_333

    def test_two_brackets_rescue_same_person_and_preserve_existing_support(self):
        mask = np.array([True, True, False, False, True, True, False, True])
        sources = np.stack((self.coco+np.array([1., 0., 0.]), self.coco))
        rival = self.coco.copy()[None]
        rival[..., :2] += 140
        selected = choose_bracketed_observations(self.coco, mask, sources, self.times, rival)
        np.testing.assert_array_equal(selected, [-1, -1, 1, 1, -1, -1, 1, -1])

    def test_conflicting_person_and_unbounded_gaps_are_rejected(self):
        mask=np.array([False, True, False, False, True, True, True, False])
        proposals=np.stack((self.coco, self.coco+np.array([175., 0., 0.])))
        selected=choose_bracketed_observations(self.coco, mask, proposals, self.times, self.coco[None])
        np.testing.assert_array_equal(selected, np.full(8, -1))


if __name__ == '__main__':
    unittest.main()
