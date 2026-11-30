"""Fresh RGB crop redetection: transform correctness and no stale/world poses."""
import unittest
import numpy as np
from research.tests import test_person_tracking as fixtures
from research.motion_lab.person_tracking_floor import (
    sample_native_roi,map_roi_result,FloorDetectionBackend as _ProductionFloorBackend,FloorPersonTracker,make_tracking_config)

def RGB_person_boxes(rgb):
    yy,xx=np.where((rgb[:,:,0]>200)&(rgb[:,:,1]<50)&(rgb[:,:,2]<50))
    return [] if len(xx)<8 else [{'bbox_xyxy':[float(xx.min()),float(yy.min()),float(xx.max()+1),float(yy.max()+1)],'score':.99,'category':'person'}]

def FloorDetectionBackend(primary,image_detector,config=None):
    return _ProductionFloorBackend(primary,image_detector,config,person_detector=RGB_person_boxes)

class ClockDetector:
    def __init__(self,fn):self.fn=fn;self.times=[];self.calls=0
    def set_source_timestamp_us(self,us):self.times.append(us)
    def __call__(self,rgb):self.calls+=1;return self.fn(rgb)

class FloorTests(unittest.TestCase):
    def test_affine_backprojection_matches_native_points_without_depth(self):
        rgb=fixtures.TrackingTests().image(322,240,100)
        crop,matrix=sample_native_roi(rgb,[64,32,256,224],side=512)
        mapped=map_roi_result(fixtures.image_only_detector(crop),matrix,rgb.shape[:2])
        native=fixtures.image_only_detector(rgb)
        self.assertEqual(len(mapped.pose_landmarks),1)
        a=np.array([[p.x,p.y] for p in mapped.pose_landmarks[0]])
        b=np.array([[p.x,p.y] for p in native.pose_landmarks[0]])
        self.assertLess(float(np.abs(a-b).max()),.01)
        # Source and fake result raise if z/world are accessed.
        self.assertTrue(np.isfinite(a).all())

    def test_padding_is_not_clamped_into_fake_in_bounds_confidence(self):
        rgb=np.zeros((64,96,3),np.uint8);crop,matrix=sample_native_roi(rgb,[-80,-80,80,80],side=256)
        points=[fixtures._Point(0.,0.) for _ in range(33)]
        out=map_roi_result(fixtures._Result([points]),matrix,rgb.shape[:2])
        self.assertLess(out.pose_landmarks[0][0].x,0)
        self.assertLess(out.pose_landmarks[0][0].y,0)

    def test_fresh_roi_retry_coldstart_lost_and_reacquired(self):
        rgb=fixtures.TrackingTests().image(322,240,100);empty=np.zeros_like(rgb)
        primary=ClockDetector(lambda image:fixtures._Result([]))
        calls=[]
        def image_detector(image):calls.append(image.copy());return fixtures.image_only_detector(image)
        backend=FloorDetectionBackend(primary,image_detector,make_tracking_config());tracker=FloorPersonTracker(backend)
        backend.set_source_timestamp_us(0);r=tracker.update(rgb)
        self.assertTrue(r['frame_valid']);self.assertEqual(backend.latest_diagnostics['accepted_by'],'current_global_target_ROI_IMAGE')
        backend.set_source_timestamp_us(40000);self.assertTrue(tracker.update(rgb)['frame_valid'])
        self.assertEqual(backend.latest_diagnostics['accepted_by'],'current_global_target_ROI_IMAGE')
        for i in range(1,25):
            backend.set_source_timestamp_us(40000+i*40000);r=tracker.update(empty)
            self.assertFalse(r['frame_valid']);self.assertFalse(r['image_joints_xy'].any())
        self.assertIsNone(backend.global_tracker.current_target)
        backend.set_source_timestamp_us(1200000);r=tracker.update(rgb)
        self.assertTrue(r['frame_valid']);self.assertEqual(r['tracking_state'],2)
        with self.assertRaises(TypeError):tracker.update(rgb,target=np.zeros((17,3)))

    def test_empty_scene_never_returns_old_pose_or_world_coordinates(self):
        rgb=np.zeros((240,322,3),np.uint8);primary=ClockDetector(fixtures.image_only_detector)
        backend=FloorDetectionBackend(primary,fixtures.image_only_detector,make_tracking_config());tracker=FloorPersonTracker(backend);attempt_counts=[]
        for i in range(8):
            backend.set_source_timestamp_us(i*40000);r=tracker.update(rgb)
            self.assertFalse(r['frame_valid']);self.assertFalse(r['valid_mask'].any());self.assertFalse(r['confidence'].any())
            attempt_counts.append(sum(d['mode']=='tile_IMAGE' for d in backend.latest_diagnostics['attempts']))
        self.assertEqual(max(attempt_counts),0) # No global person seed: no pose search.
        self.assertTrue(all(n<=12 for n in attempt_counts))
        with self.assertRaises(ValueError):backend.set_source_timestamp_us(100000)

    def test_tracker_updates_once_per_real_native_timestamp(self):
        rgb=fixtures.TrackingTests().image();primary=ClockDetector(fixtures.image_only_detector)
        backend=FloorDetectionBackend(primary,fixtures.image_only_detector,make_tracking_config());tracker=FloorPersonTracker(backend)
        backend.set_source_timestamp_us(0);tracker.update(rgb)
        with self.assertRaisesRegex(ValueError,'one.*timestamp'):tracker.update(rgb)



class RotationTests(unittest.TestCase):
    def test_fixed_rotations_non_square_roundtrip_and_no_mirror(self):
        from research.motion_lab.person_tracking_floor import rotate_roi_image,_ROIMatrix
        rgb=np.zeros((96,160,3),np.uint8);rgb[0,0]=[255,0,0]
        native=np.array([[20.,30.],[120.,70.]])
        for angle in [0,90,-90]:
            rotated,m=rotate_roi_image(rgb,_ROIMatrix(np.eye(3),[160,96]),angle)
            self.assertGreater(np.linalg.det(np.asarray(m)[:2,:2]),0)
            q=np.c_[native,np.ones(2)]@np.asarray(m).T;q=q[:,:2]/[rotated.shape[1],rotated.shape[0]]
            points=[fixtures._Point(*q[j%2]) for j in range(33)]
            result=map_roi_result(fixtures._Result([points]),m,rgb.shape[:2]);back=np.array([[p.x,p.y] for p in result.pose_landmarks[0]])*[160,96]
            np.testing.assert_allclose(back[:2],native,atol=1e-10)
            if angle==90:np.testing.assert_array_equal(rotated[0,-1],rgb[0,0])
            if angle==-90:np.testing.assert_array_equal(rotated[-1,0],rgb[0,0])
        with self.assertRaises(ValueError):rotate_roi_image(rgb,_ROIMatrix(np.eye(3),[160,96]),45)

    def test_rotation_keeps_offscreen_coordinates_outside_native(self):
        from research.motion_lab.person_tracking_floor import rotate_roi_image
        rgb=np.zeros((64,96,3),np.uint8);crop,m=sample_native_roi(rgb,[-80,-80,80,80],side=256)
        native=np.array([-40.,-30.,1.])
        for angle in [90,-90]:
            image,mr=rotate_roi_image(crop,m,angle);q=(np.asarray(mr)@native)[:2]/256
            points=[fixtures._Point(*q) for _ in range(33)]
            p=map_roi_result(fixtures._Result([points]),mr,rgb.shape[:2]).pose_landmarks[0][0]
            self.assertLess(p.x,0);self.assertLess(p.y,0)

class FloorCacheTests(unittest.TestCase):
    def test_v3_cache_binds_floor_and_immutable_transitive_modules(self):
        import contextlib,tempfile
        from pathlib import Path
        from research.motion_lab import person_tracking_floor as floor
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);video=fixtures.TrackingTests().fixture_video(root);model=root/'fixture.task';model.write_bytes(b'fixture-only')
            def factory(path,config):
                primary=ClockDetector(fixtures.image_only_detector)
                return contextlib.nullcontext(FloorDetectionBackend(primary,fixtures.image_only_detector,config))
            path=floor.track_video_segment(video,list(range(9)),root/'cache',model_path=model,source_fps=25,config=make_tracking_config(),detector_factory=factory)
            with self.assertRaisesRegex(ValueError,'test detector'):floor.load_tracking_cache(path)
            arrays,wire=floor.load_tracking_cache(path,allow_test_detector=True,verify_assets=False)
            self.assertEqual(wire['schema_version'],'motion-lab-image-person-tracking-cache-v3')
            self.assertIn('temporal_code_sha256',wire);self.assertIn('tracking_core_code_sha256',wire)
            self.assertEqual(wire['config']['global_person_tracking']['global_support_max_age_seconds'],2.)
            np.testing.assert_array_equal(arrays['source_frame_indices'],np.arange(9))
            np.testing.assert_array_equal(arrays['source_timestamps_us'],np.arange(9)*40000)
            from research.motion_lab.person_tracking_temporal import load_tracking_cache
            with self.assertRaises(ValueError):load_tracking_cache(path,allow_test_detector=True,verify_assets=False)

class FloorBoundaryTests(unittest.TestCase):
    def test_unsigned_wrapped_indices_rejected_before_decoder_or_detector(self):
        import tempfile,contextlib
        from pathlib import Path
        from unittest.mock import patch
        from research.motion_lab import person_tracking_floor as floor
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);video=root/'source';video.write_bytes(b'notvideo');model=root/'model';model.write_bytes(b'fixture')
            factory=lambda *a:contextlib.nullcontext(None)
            for ids in [np.array([255,0],np.uint8),np.array([2**64-1,0],np.uint64)]:
                with patch.object(floor.av,'open',side_effect=AssertionError('must reject before decode')) as opened:
                    with self.assertRaisesRegex(ValueError,'indices'):
                        floor.track_video_segments(video,{'bad':ids},root/'cache',model_path=model,source_fps=25,detector_factory=factory)
                    opened.assert_not_called()

    def test_manifest_count_and_numeric_geometry_clock_contract(self):
        import tempfile,contextlib,json
        from pathlib import Path
        from unittest.mock import patch
        from research.motion_lab import person_tracking_floor as floor
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);video=fixtures.TrackingTests().fixture_video(root);model=root/'fixture.task';model.write_bytes(b'fixture')
            def factory(path,config):return contextlib.nullcontext(FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,config))
            path=floor.track_video_segment(video,list(range(9)),root/'cache',model_path=model,source_fps=25,detector_factory=factory);wire=json.loads(path.read_text());original=json.loads(path.read_text())
            for count in [True,0,2049,'9']:
                wire['selected_frame_count']=count;path.write_text(json.dumps(wire))
                with patch.object(floor.np,'load',side_effect=AssertionError('must reject count before np.load')) as loaded:
                    with self.assertRaisesRegex(ValueError,'count'):floor.load_tracking_cache(path,allow_test_detector=True,verify_assets=False)
                    loaded.assert_not_called()
            path.write_text(json.dumps(original));arrays,_=floor.load_tracking_cache(path,allow_test_detector=True,verify_assets=False)
            for name,value in [('native_size',np.tile([0,4097],(9,1)).astype(np.int32)),('source_timestamps_us',arrays['source_timestamps_us'].astype(np.float64))]:
                changed={k:v.copy() for k,v in arrays.items()};changed[name]=value;np.savez_compressed(path.parent/'arrays.npz',**changed);wire=dict(original);wire['arrays_sha256']=floor._hash(path.parent/'arrays.npz');path.write_text(json.dumps(wire))
                with self.assertRaisesRegex(ValueError,'geometry|clock'):floor.load_tracking_cache(path,allow_test_detector=True,verify_assets=False)
