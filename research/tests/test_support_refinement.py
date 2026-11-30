import unittest

import numpy as np

from research.motion_lab.shoe_contact import ShoeContact
from research.motion_lab.support_refinement import (first_equivalent_contact, reconcile_ankle_reach,
                                                    repair_supported_ankle)


class SupportRefinementTests(unittest.TestCase):
    def setUp(self):
        self.times = np.arange(12) * 40_000
        self.shoes = np.full((12, 2, 2, 2), 400.)
        self.shoes[:, :, 1, :] += [15,8]
        self.confidence = np.ones((12, 2, 2))
        self.contact = ShoeContact('left',120_000,240_000)
        self.ankles = np.full((12,17,2),400.)
        self.ankle_confidence = np.ones((12,17))
        self.state = np.ones(12,dtype=int)

    def test_recovers_one_visible_equivalent_frame(self):
        self.shoes[:2,0,:,1] -= 40
        earlier = first_equivalent_contact(self.contact,self.times,self.shoes,self.confidence,100.,0)
        self.assertEqual((earlier.timestamp_us,earlier.confirmed_through_us),(80_000,240_000))
        self.confidence[2,0,1]=.1
        self.assertEqual(first_equivalent_contact(self.contact,self.times,self.shoes,self.confidence,100.,0),self.contact)

    def test_does_not_rewind_an_obviously_descending_shoe(self):
        self.shoes[2,0,:,1] -= 10
        self.assertEqual(first_equivalent_contact(self.contact,self.times,self.shoes,self.confidence,100.,0),self.contact)

    def test_toe_brakes_before_heel_finishes_rolling_down(self):
        self.shoes[1, 0, 1] -= [-8, 33]
        self.shoes[2, 0] -= [[0, 18], [0, 9]]
        event = first_equivalent_contact(self.contact, self.times, self.shoes, self.confidence, 100., 0)
        self.assertEqual(event.timestamp_us, 80_000)
        self.shoes[2, 0, 1, 0] -= 10
        event = first_equivalent_contact(self.contact, self.times, self.shoes, self.confidence, 100., 0)
        self.assertEqual(event, self.contact)

    def test_ankle_uses_agreeing_backup_without_touching_other_joints(self):
        pose = np.zeros((1, 17, 3))
        pose[0, [1, 4, 11, 14], :2] = [[-.18, 0], [.18, 0], [-.2, .5], [.2, .5]]
        pose[0, 5, 1] = -.40
        pose[0, 6, 1] = -.90
        backup = pose.copy()
        backup[0, 6, 1] = -.66
        image = backup[..., :2] * [200, -200] + 400
        confidence = np.ones((1, 17))
        fixed, changed = reconcile_ankle_reach(pose, pose, backup, image, confidence)
        np.testing.assert_allclose(fixed, backup)
        self.assertTrue(changed[0, 1])
        confidence[0, 6] = .25
        fixed, changed = reconcile_ankle_reach(pose, pose, backup, image, confidence)
        np.testing.assert_array_equal(fixed, pose)
        self.assertFalse(changed.any())

    def test_repairs_supported_ankle_without_moving_wrist_or_other_foot(self):
        self.ankles[5,6] += [-12,-42]
        self.shoes[5,0] += [-12,-35]
        repaired,changed=repair_supported_ankle(self.contact,self.times,self.ankles,self.ankle_confidence,
                                               self.shoes,self.confidence,self.state,100.)
        self.assertEqual(np.flatnonzero(changed).tolist(),[5])
        np.testing.assert_allclose(repaired[5,6],self.ankles[4,6])
        np.testing.assert_array_equal(repaired[:,[3,16]],self.ankles[:,[3,16]])

    def test_does_not_bridge_tracking_reset_or_restore_hidden_point(self):
        self.ankles[5,6,1] -= 42
        self.shoes[5,0,:,1] -= 38
        self.state[6]=2
        _,changed=repair_supported_ankle(self.contact,self.times,self.ankles,self.ankle_confidence,
                                         self.shoes,self.confidence,self.state,100.)
        self.assertFalse(changed.any())
        self.state[6] = 1
        self.ankle_confidence[5, 6] = .1
        _, changed = repair_supported_ankle(self.contact, self.times, self.ankles, self.ankle_confidence,
                                            self.shoes, self.confidence, self.state, 100.)
        self.assertFalse(changed.any())

    def test_does_not_bridge_missing_source_timestamp(self):
        self.ankles[5, 6, 1] -= 42
        self.shoes[5, 0, :, 1] -= 38
        self.times[6:] += 40_000
        _, changed = repair_supported_ankle(self.contact, self.times, self.ankles, self.ankle_confidence,
                                            self.shoes, self.confidence, self.state, 100.)
        self.assertFalse(changed.any())
