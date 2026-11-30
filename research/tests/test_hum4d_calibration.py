import unittest
import numpy as np

from research.motion_lab.hum4d_calibration import (
    intrinsics_hypotheses, fit_camera, project_camera, evaluate_reprojection,
    crop_image_xy,
    fit_and_check_camera,
    rank_camera_time_hypotheses,
)


class HUM4DCalibrationTest(unittest.TestCase):
    def test_deserialized_camera_rotation_cannot_disagree_with_projection(self):
        camera={'K':np.eye(3),'distortion':np.zeros(5),'rvec':np.zeros(3),'tvec':np.array([0.,0,4.]),'R':np.diag([1.,-1.,-1.])}
        with self.assertRaises(ValueError):project_camera(np.ones((8,3)),camera)

    def test_candidate_selection_does_not_read_withheld_xy(self):
        rng=np.random.default_rng(8);points=rng.normal(0,.3,(196,17,3))
        k=np.array([[600.,0,320],[0,605,240],[0,0,1]])
        camera={'K':k,'distortion':np.zeros(5),'rvec':np.array([.15,-.1,.2]),'tvec':np.array([.2,-.1,4.])}
        xy,_=project_camera(points,camera)
        records=[{'source_index':i,'xy_px':xy[min(i,195)].tolist(),'observed':[True]*17} for i in range(228)]
        fit=[0,24,48,72,96,120,144,168]
        hypotheses={'known':{'K':k,'distortion':np.zeros(5)}}
        before=rank_camera_time_hypotheses(points,records,hypotheses,228,fit)
        self.assertTrue(all(i%4==0 for c in before for i in c['actual_fit_rgb_indices']))
        for i in range(2,228,4):records[i]['xy_px']=(np.asarray(records[i]['xy_px'])+100).tolist()
        after=rank_camera_time_hypotheses(points,records,hypotheses,228,fit)
        self.assertAlmostEqual(before[0]['fit_rms_px'],after[0]['fit_rms_px'])
        self.assertEqual(before[0]['image_row_offset'],0)

    def test_disjoint_camera_check_rejects_corruption_and_missing_coverage(self):
        rng=np.random.default_rng(19)
        world=rng.normal(0,.25,(16,17,3))
        k=np.array([[600.,0,320],[0,605,240],[0,0,1]])
        camera={'K':k,'distortion':np.zeros(5),'rvec':np.array([.15,-.1,.2]),'tvec':np.array([.2,-.1,4.])}
        xy,_=project_camera(world,camera);mask=np.ones((16,17),bool)
        fit=list(range(0,16,2));check=list(range(1,16,2))
        good=fit_and_check_camera(world,xy,mask,k,np.zeros(5),fit,check,200.)
        self.assertTrue(good['spatial_check_passed'])
        xy[check]+=30
        bad=fit_and_check_camera(world,xy,mask,k,np.zeros(5),fit,check,200.)
        self.assertFalse(bad['spatial_check_passed'])
        mask[check[:3]]=False
        missing=fit_and_check_camera(world,xy,mask,k,np.zeros(5),fit,check,200.)
        self.assertFalse(missing['spatial_check_passed'])
        with self.assertRaises(ValueError):fit_and_check_camera(world,xy,mask,k,np.zeros(5),fit,fit,200.)

    def test_crop_detector_coordinates_return_to_original_pixels(self):
        np.testing.assert_allclose(crop_image_xy([[0,0],[.5,.5],[1,1]], [740,140,1100,500]),
                                   [[740,140],[920,320],[1100,500]])
        with self.assertRaises(ValueError):crop_image_xy([[.5,.5]],[100,0,50,100])

    def test_size_hypotheses_are_declared_not_claimed_source_truth(self):
        values = {'ResolutionRGB':[1280,800], 'FocalLengthRGB':[640,640],
                  'PrincipalPointRGB':[640,400], 'DistortionRGB':[0,0,0,0,0]}
        hypotheses = intrinsics_hypotheses(values, (1280,720))
        np.testing.assert_allclose(hypotheses['center_crop']['K'], [[640,0,640],[0,640,360],[0,0,1]])
        np.testing.assert_allclose(hypotheses['vertical_resize']['K'], [[640,0,640],[0,576,359.95],[0,0,1]])
        self.assertFalse(hypotheses['center_crop']['source_verified'])

    def test_proper_pnp_recovers_nonplanar_known_camera(self):
        rng=np.random.default_rng(5)
        world=rng.normal(0,.3,(40,3))
        k=np.array([[600.,0,320],[0,605,240],[0,0,1]])
        truth={'K':k,'distortion':np.zeros(5),'rvec':np.array([.15,-.1,.2]),'tvec':np.array([.2,-.1,4.])}
        xy,depth=project_camera(world,truth)
        fitted=fit_camera(world,xy,k,np.zeros(5))
        predicted,positive=project_camera(world,fitted)
        np.testing.assert_allclose(predicted,xy,atol=1e-4)
        self.assertTrue(positive.all());self.assertAlmostEqual(np.linalg.det(fitted['R']),1.,places=6)

    def test_bad_shapes_and_degenerate_correspondence_fail(self):
        with self.assertRaises(ValueError):fit_camera(np.zeros((3,3)),np.zeros((3,2)),np.eye(3),np.zeros(5))
        with self.assertRaises(ValueError):fit_camera(np.zeros((10,3)),np.zeros((10,2)),np.eye(3),np.zeros(5))

    def test_normalized_heldout_error_gate_can_fail(self):
        expected=np.array([[0.,0.],[100,0],[0,100],[100,100]])
        good=evaluate_reprojection(expected,expected+1,np.ones(4,bool),100.)
        bad=evaluate_reprojection(expected,expected+20,np.ones(4,bool),100.)
        self.assertTrue(good['passed']);self.assertFalse(bad['passed'])


if __name__=='__main__':unittest.main()
