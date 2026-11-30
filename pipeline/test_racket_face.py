import unittest

from racket_face import apparent_roll, make_face_track


class ApparentFaceTest(unittest.TestCase):
    def test_broad_face_and_edge_have_expected_limits(self):
        self.assertAlmostEqual(apparent_roll(27.6, 44.6), 0., places=4)
        self.assertAlmostEqual(apparent_roll(1.8, 44.6), 90.)
        with self.assertRaises(ValueError):
            apparent_roll(8, 0)

    def test_missing_racket_blocks_face_interpolation(self):
        rows = [dict(t=16_667*i, hand="RightHand", status="observed", gripPx=[20,45], headPx=[20,5]) for i in range(5)]
        rows[2].update(hand=None, status="unknown")
        result = make_face_track(dict(source_sha256="source", frames=rows),
            dict(source_sha256="source", marks={"0":20,"4":10}))["frames"]
        self.assertIsNone(result[2]["rollDeg"])
        self.assertEqual(result[1]["status"], "display-transition")
        self.assertEqual(result[3]["status"], "display-transition")
