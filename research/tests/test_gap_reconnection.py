import unittest

import cv2
import numpy as np

from research.motion_lab.gap_reconnection import flow_points, endpoint_cost, is_unique


class GapReconnectionTests(unittest.TestCase):
    def test_supported_flow_tracks_rgb_translation_both_ways(self):
        rng=np.random.default_rng(955)
        noise=rng.integers(0,256,(360,480),dtype=np.uint8)
        picture=cv2.GaussianBlur(noise,(9,9),2.)
        points=np.zeros((17,3),np.float32)
        points[:6,:2]=[[125,140],[147,140],[151,161],[167,135],[172,171],[180,155]]
        points[:6,2]=1
        transform=np.array([[1,0,4],[0,1,2]],np.float32)
        moved=cv2.warpAffine(picture,transform,(480,360))
        xy,seen=flow_points([picture,moved],points)
        self.assertEqual(int(seen.sum()),6)
        np.testing.assert_allclose(xy[:6],points[:6,:2]+[4,2],atol=.10)

    def test_requires_distinct_association_and_enough_evidence(self):
        hint=np.zeros((17,3),np.float32)
        hint[:,2]=1
        hint[[5,6],1]=20
        error,count=endpoint_cost(hint,hint,hint[:,:2],np.arange(17)<3)
        self.assertEqual(count,3)
        self.assertTrue(np.isinf(error))
        self.assertFalse(is_unique(.18,[.21],limit=.38,margin=.10))
        self.assertTrue(is_unique(.18,[.32],limit=.38,margin=.10))
