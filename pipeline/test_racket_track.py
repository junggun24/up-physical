import unittest

from racket_track import make_track


def mark(n, hand='RightHand', head=(30, 10)):
    return dict(frame=n, hand=hand, gripPx=[10, 10], headPx=list(head), clarity='clear')


class RacketTrackTest(unittest.TestCase):
    def test_bounded_interpolation_at_real_timestamps(self):
        pts = [0, 20_000, 80_000, 140_000]
        frames = make_track(pts, [mark(0), mark(2, head=(10, 30))], 100, 100)
        self.assertEqual([f['status'] for f in frames], ['observed', 'interpolated', 'observed', 'unknown'])
        self.assertEqual(frames[1]['headPx'], [25, 15])
        self.assertLess(frames[1]['axis'][1], 0)
        self.assertIsNone(frames[1]['faceNormal'])

    def test_occlusion_hand_change_and_long_gap_are_unknown(self):
        for middle in [dict(frame=1, reason='hidden'), mark(2, hand='LeftHand'), mark(2, head=(0, 10))]:
            anchors = [mark(0), middle]
            if middle['frame'] == 1:
                anchors.append(mark(2))
            actual = make_track([0, 10_000, 20_000], anchors, 100, 100)
            self.assertIsNone(actual[1]['axis'])
        self.assertEqual(make_track([0, 200_000, 500_000], [mark(0), mark(2)], 100, 100)[1]['status'], 'unknown')

    def test_rejects_invalid_indices_coordinates_and_order(self):
        with self.assertRaises(ValueError):
            make_track([0], [mark(1)], 100, 100)
        with self.assertRaises(ValueError):
            make_track([0], [mark(0, head=(200, 10))], 100, 100)
        with self.assertRaises(ValueError):
            make_track([1, 0], [], 100, 100)


if __name__ == '__main__':
    unittest.main()
