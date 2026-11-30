import unittest

import numpy as np

from research.motion_lab.occlusion_pose import refine_image_plane


class OcclusionPoseTest(unittest.TestCase):
    def test_reprojection_respects_depth_and_invisible_joints(self):
        pose = np.zeros((2,17,3),dtype=float)
        pose[:,[1,4,11,14],:2] = [[-.16,0],[.16,0],[-.18,.45],[.18,.45]]
        pose[:,13] = [.1,.22,-.04]
        pose[:,16] = [-.1,.22,.04]
        reference = pose.copy()
        reference[:,13,0] += .09
        reference[:,16,0] -= .09
        rays = reference[...,:2]/(3-reference[...,2:])
        confidence = np.zeros((2,17))
        confidence[:,[1,4,11,14,13]] = 1.
        output = refine_image_plane(pose,rays,confidence,[0,16_667],gain=1.)
        np.testing.assert_allclose(output[:,13,:2],reference[:,13,:2],atol=.015)
        np.testing.assert_array_equal(output[:,16],pose[:,16])
        np.testing.assert_array_equal(output[...,2],pose[...,2])

    def test_underspecified_torso_and_missing_frames_keep_the_input(self):
        pose = np.zeros((3,17,3))
        pose[1] = np.nan
        observed = np.ones((3,17)) * .3
        rays = np.random.default_rng(24).random((3,17,2))
        refined = refine_image_plane(pose,rays,observed,[0,30_000,60_000],gain=.75)
        np.testing.assert_array_equal(refined,pose)
