import unittest
import numpy as np
from research.motion_lab.tracked_motion_pipeline import public_pose_array


class PublicTrackedPipelineTests(unittest.TestCase):
    def test_missing_or_insufficient_context_is_null_not_a_plausible_prior_pose(self):
        internal=np.ones((4,17,3),np.float32);emitted=np.array([True,False,False,True])
        public=public_pose_array(internal,emitted)
        self.assertTrue(np.isnan(public[1:3]).all())
        np.testing.assert_array_equal(public[[0,3]],internal[[0,3]])
        np.testing.assert_array_equal(internal,np.ones((4,17,3),np.float32))


if __name__=='__main__':unittest.main()
