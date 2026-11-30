import unittest

import numpy as np

from research.motion_lab.crowd_pose_tracking import suppress_pose_duplicates, link_pose_proposals


def person(x, y=0, score=.9):
    pose = np.zeros((17, 3))
    pose[:, :2] = (x, y)
    pose[:, 2] = score
    pose[[5,7,9,11,13,15],0] -= 16
    pose[[6,8,10,12,14,16],0] += 16
    pose[[5,6],1] -= 32
    pose[[7,8],1] -= 20
    pose[[11,12],1] += 12
    pose[[13,14],1] += 40
    pose[[15,16],1] += 75
    return pose


class CrowdPoseTrackingTests(unittest.TestCase):
    def test_duplicate_is_suppressed_and_nearby_distinct_pose_survives(self):
        a=person(100)
        b=person(103,score=.65)
        c=person(130)
        indices=suppress_pose_duplicates(np.stack((b,c,a)),np.array([.55,.88,.93]))
        self.assertEqual(indices.tolist(),[2,1])

    def test_ids_hold_when_detector_reorders_people(self):
        frames=[np.stack([person(100),person(300)]),np.stack([person(292),person(110)])]
        tracks=link_pose_proposals(frames,np.array([0,40_000]))
        self.assertEqual(tracks[0].tolist(),[0,1])
        self.assertEqual(tracks[1].tolist(),[1,0])

    def test_short_detection_gap_keeps_track_without_inventing_observation(self):
        frames=[np.stack([person(100)]),np.empty((0,17,3)),np.stack([person(115)])]
        tracks=link_pose_proposals(frames,np.array([0,35_000,74_000]))
        self.assertEqual(tracks[0].tolist(),[0,-1,0])

    def test_long_gap_creates_new_identity(self):
        frames=[np.stack([person(100)]),np.stack([person(110)])]
        tracks=link_pose_proposals(frames,np.array([0,510_000]))
        self.assertEqual([v.tolist() for v in tracks],[[0,-1],[-1,0]])

    def test_rejects_invalid_time(self):
        with self.assertRaises(ValueError):
            link_pose_proposals([np.empty((0,17,3))]*2,[1,1])


if __name__ == '__main__':
    unittest.main()
