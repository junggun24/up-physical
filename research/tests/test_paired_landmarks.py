import unittest
import numpy as np

from research.motion_lab.paired_landmarks import align_arm_sides


class PairedLandmarkTest(unittest.TestCase):
    def sample(self):
        points = np.zeros((12, 17, 3))
        points[:, [5, 6, 7, 8, 9, 10, 11, 12], :2] = [
            [42, 35], [60, 35], [33, 54], [68, 53],
            [24, 64], [79, 62], [44, 77], [58, 77],
        ]
        points[:, [5, 6, 7, 8, 9, 10, 11, 12], 2] = .92
        return points

    def test_transient_side_swap_is_recovered_from_two_sided_motion(self):
        truth = self.sample()
        measurements = truth.copy()
        measurements[4:7,9:11] = measurements[4:7,9:11][:,::-1]
        aligned, states = align_arm_sides(measurements, np.empty((0,*truth.shape)),
                                         np.arange(12)*33_333)
        np.testing.assert_array_equal(states[4:7],2)
        np.testing.assert_allclose(aligned,truth)

    def test_missing_support_does_not_create_or_move_joints(self):
        points = self.sample()
        points[5:8,7:11] = 0
        aligned, states = align_arm_sides(points, np.empty((0,*points.shape)),
                                         np.arange(12)*33_333)
        np.testing.assert_array_equal(states[5:8],0)
        np.testing.assert_allclose(aligned,points)

    def test_already_measured_frames_are_not_rewritten(self):
        truth = self.sample()
        points = truth.copy()
        points[4:7,9:11] = points[4:7,9:11][:,::-1]
        editable = np.zeros(12,bool)
        editable[5] = True
        aligned, states = align_arm_sides(points,np.empty((0,*points.shape)),np.arange(12)*33_333,editable)
        np.testing.assert_allclose(aligned[~editable],points[~editable])
        np.testing.assert_allclose(aligned[editable],truth[editable])
        self.assertEqual(np.count_nonzero(states),1)


if __name__ == '__main__':
    unittest.main()
