import unittest

import numpy as np

from research.motion_lab.shoe_contact import detect_shoe_contact


class ShoeContactTests(unittest.TestCase):
    def sequence(self, fps):
        t = np.rint(np.arange(fps + 1) * 1e6 / fps).astype(int)
        foot = np.zeros((len(t), 2, 2, 2), dtype=float)
        foot[:, :, :, 0] = 200
        gap = np.maximum(400_000 - t, 0) / 5000
        foot[:, 0, 0, 1] = 520 - gap - 10
        foot[:, 0, 1, 1] = 520 - gap
        foot[:, 1, :, 1] = 470
        confidence = np.ones(foot.shape[:-1])
        return t, foot, confidence

    def test_reports_first_shoe_near_ground_before_confirmation(self):
        for fps in (25, 60):
            with self.subTest(fps=fps):
                t, foot, conf = self.sequence(fps)
                found = detect_shoe_contact(t, foot, conf, 100., (180_000, 800_000))
                self.assertEqual(found.foot, 'left')
                self.assertLessEqual(abs(found.timestamp_us - 400_000), round(1e6 / fps))
                self.assertGreater(found.confirmed_through_us, found.timestamp_us)

    def test_already_planted_foot_and_hidden_toes_do_not_create_contact(self):
        t, foot, conf = self.sequence(25)
        foot[:, 0, :, 1] = [510, 520]
        self.assertIsNone(detect_shoe_contact(t, foot, conf, 100., (180_000, 800_000)))
        t, foot, conf = self.sequence(25)
        conf[:, 0, 1] = 0.1
        self.assertIsNone(detect_shoe_contact(t, foot, conf, 100., (180_000, 800_000)))

    def test_duplicate_clock_and_lost_foot_are_rejected(self):
        t, foot, conf = self.sequence(25)
        with self.assertRaises(ValueError):
            detect_shoe_contact(np.zeros_like(t), foot, conf, 100., (180_000, 800_000))
        conf[(t >= 360_000) & (t <= 640_000), 0, :] = 0
        self.assertIsNone(detect_shoe_contact(t, foot, conf, 100., (180_000, 800_000)))
