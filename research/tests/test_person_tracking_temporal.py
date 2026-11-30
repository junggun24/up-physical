"""Real source-clock semantics for the controlled temporal landmark backend."""
import unittest
import numpy as np

from research.motion_lab.person_tracking_temporal import RelativeSourceClock, LandmarkerBackend, open_landmarker_backend, PresencePersonTracker
from research.motion_lab.person_tracking import make_tracking_config
from research.tests import test_person_tracking as _tracking_fixtures
image_only_detector=_tracking_fixtures.image_only_detector


class _Engine:
    def __init__(self):self.calls=[]
    def detect(self,image):self.calls.append(('IMAGE',None));return 'image-result'
    def detect_for_video(self,image,timestamp_ms):self.calls.append(('VIDEO',timestamp_ms));return 'video-result'


class TemporalBackendTests(unittest.TestCase):
    def test_relative_source_clock_preserves_real_gaps_not_call_count(self):
        clock=RelativeSourceClock()
        self.assertEqual(clock.update(222880000),0)
        self.assertEqual(clock.update(222920000),40)
        self.assertEqual(clock.update(223040000),160)
        with self.assertRaises(ValueError):clock.update(223000000)
        with self.assertRaises(ValueError):clock.update(223040001) # Rounded duplicate ms is not invented.

    def test_video_backend_routes_only_real_local_timestamp(self):
        engine=_Engine();backend=LandmarkerBackend(engine,'VIDEO',make_tracking_config(),lambda x:x)
        rgb=np.zeros((64,96,3),np.uint8)
        with self.assertRaises(ValueError):backend(rgb)
        backend.set_source_timestamp_us(1000000);self.assertEqual(backend(rgb),'video-result')
        backend.set_source_timestamp_us(1020000) # A missing/white frame can advance clock without a detect call.
        backend.set_source_timestamp_us(1040000);backend(rgb)
        self.assertEqual(engine.calls,[('VIDEO',0),('VIDEO',40)])

    def test_image_control_and_new_segment_reset_are_explicit(self):
        engine=_Engine();config=make_tracking_config();rgb=np.zeros((240,322,3),np.uint8)
        image=LandmarkerBackend(engine,'IMAGE',config,lambda x:x)
        self.assertEqual(image(rgb),'image-result');self.assertEqual(engine.calls,[('IMAGE',None)])
        fresh=LandmarkerBackend(engine,'VIDEO',config,lambda x:x);fresh.set_source_timestamp_us(9000000);fresh(rgb)
        self.assertEqual(engine.calls[-1],('VIDEO',0))
        with self.assertRaises(ValueError):LandmarkerBackend(engine,'UNKNOWN',config,lambda x:x)

    def test_one_person_mode_is_explicit_and_other_pose_counts_rejected(self):
        with self.assertRaisesRegex(ValueError,'num_poses'):
            with open_landmarker_backend('unused.task',num_poses=3):pass

    def test_person_presence_does_not_require_occluded_joints_to_be_observable(self):
        def detector(rgb):
            result=image_only_detector(rgb)
            for points in result.pose_landmarks:
                for j in [11,12,13,14,15,16,23,24,25,26,27,28,29,30,31,32]:points[j].visibility=.1
                for j in [11,12,23,24]:points[j].visibility=.99
            return result
        rgb=_tracking_fixtures.TrackingTests().image();r=PresencePersonTracker(detector,make_tracking_config()).update(rgb)
        self.assertTrue(r['frame_valid'])
        for j in [13,14,15,16,25,26,27,28,29,30,31,32]:
            self.assertFalse(r['valid_mask'][j]);self.assertEqual(r['confidence'][j],0)
            self.assertTrue((r['image_joints_xy'][j]==0).all())

    def test_present_but_fully_occluded_joint_features_remain_zero(self):
        def detector(rgb):
            result=image_only_detector(rgb)
            for points in result.pose_landmarks:
                for p in points:p.visibility=.1
            return result
        r=PresencePersonTracker(detector,make_tracking_config()).update(_tracking_fixtures.TrackingTests().image())
        self.assertTrue(r['frame_valid'])
        self.assertFalse(r['valid_mask'].any());self.assertFalse(r['confidence'].any())
        self.assertFalse(r['image_joints_xy'].any())

    def test_high_visibility_without_body_presence_does_not_create_a_person(self):
        def weak(rgb):
            result=image_only_detector(rgb)
            for points in result.pose_landmarks:
                for p in points:p.presence=.1
            return result
        rgb=_tracking_fixtures.TrackingTests().image();tracker=PresencePersonTracker(weak,make_tracking_config())
        self.assertFalse(tracker.update(rgb)['frame_valid'])
        tracker=PresencePersonTracker(image_only_detector,make_tracking_config())
        self.assertTrue(tracker.update(rgb)['frame_valid'])
        self.assertFalse(tracker.update(np.zeros_like(rgb))['frame_valid'])



if __name__=='__main__':unittest.main()

class TemporalCacheTests(unittest.TestCase):
    def test_versioned_cache_freezes_mode_presence_preroll_and_real_clock(self):
        import contextlib,tempfile,json
        from pathlib import Path
        from research.motion_lab import person_tracking_temporal as temporal
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);video=_tracking_fixtures.TrackingTests().fixture_video(root);model=root/'fixture.task';model.write_bytes(b'test-only-asset')
            def factory(path,config):
                class Fake:
                    def set_source_timestamp_us(self,us):pass
                    def __call__(self,rgb):return image_only_detector(rgb)
                return contextlib.nullcontext(Fake())
            config=temporal.make_tracking_config(model_variant='Heavy')
            path=temporal.track_video_segment(video,list(range(4,9)),root/'cache',model_path=model,source_fps=25,config=config,detector_factory=factory)
            with self.assertRaisesRegex(ValueError,'test detector'):temporal.load_tracking_cache(path)
            arrays,wire=temporal.load_tracking_cache(path,allow_test_detector=True)
            self.assertEqual(wire['schema_version'],'motion-lab-image-person-tracking-cache-v2')
            self.assertEqual(wire['detector_name'],'MediaPipePoseLandmarkerHeavyVIDEO')
            self.assertEqual(wire['config']['running_mode'],'VIDEO');self.assertEqual(wire['config']['num_poses'],1)
            self.assertEqual(wire['warmup_source_frames'],[0,3]);self.assertEqual(wire['source_frame_indices'],list(range(4,9)))
            np.testing.assert_array_equal(arrays['source_timestamps_us'],np.arange(4,9)*40000)
            self.assertTrue(arrays['frame_valid'].all())
            from research.motion_lab.person_tracking import load_tracking_cache as old_loader
            with self.assertRaises(ValueError):old_loader(path,allow_test_detector=True)
