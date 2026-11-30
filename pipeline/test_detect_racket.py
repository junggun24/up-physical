import unittest

from detect_racket import hand_region, choose_racket


class RacketDetectionTest(unittest.TestCase):
    def test_empty_or_unreliable_player_has_no_search_region(self):
        self.assertIsNone(hand_region(None, 640, 480))
        self.assertIsNone(hand_region([dict(x=.5, y=.5, visibility=.9)] * 33, 640, 480))

    def test_box_near_right_hand_wins_over_distant_high_score(self):
        wrists = {15: (20, 30), 16: (75, 48)}
        box = dict(box_px=[75, 45, 100, 76], score=.6)
        far = dict(box_px=[150, 130, 160, 145], score=.99)
        self.assertEqual(choose_racket([box, far], wrists, 32), (box, 16))
        self.assertEqual(choose_racket([far], wrists, 32), (None, None))
