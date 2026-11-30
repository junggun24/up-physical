from unittest import TestCase

import numpy as np

from research.motion_lab.floor_pose_reacquisition import add_unique_poses, eligible_landmarks
from research.motion_lab.person_tracking_floor import ImagePoint


class FloorPoseReacquisitionTests(TestCase):
    def test_keeps_original_identity_and_accepts_a_separate_person(self):
        def pose(x,y):
            return [ImagePoint(px+x,py+y,.9,.9) for px,py in zip(np.linspace(0,.18,33),np.sin(np.linspace(0,np.pi,33))*.25)]

        original=pose(.10,.10)
        nearby=pose(.105,.105)
        separate=pose(.60,.12)
        recovered=add_unique_poses([original],[nearby,separate],(600,800))
        self.assertIs(recovered[0],original)
        self.assertEqual(recovered,[original,separate])

    def test_weak_torso_does_not_become_a_pose_return(self):
        points=[ImagePoint(.2+.01*i,.4,.85,.95) for i in range(33)]
        for j in (11,12,23):
            points[j]=ImagePoint(.3,.4,.2,.95)
        self.assertFalse(eligible_landmarks(points))
