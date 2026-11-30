"""Semantic RGB category corroboration must cover every fresh pose route."""
import unittest
import numpy as np
from research.tests import test_person_tracking as fixtures
from research.tests.test_person_tracking_floor import ClockDetector
from research.motion_lab.person_tracking_floor import FloorDetectionBackend,FloorPersonTracker,make_tracking_config

def person_boxes(rgb):
 yy,xx=np.where((rgb[:,:,0]>200)&(rgb[:,:,1]<50)&(rgb[:,:,2]<50))
 return [] if len(xx)<8 else [{'bbox_xyxy':[float(xx.min()),float(yy.min()),float(xx.max()+1),float(yy.max()+1)],'score':.99,'category':'person'}]

class SemanticGuardTests(unittest.TestCase):
 def test_primary_highconfidence_pose_cannot_bypass_no_person_guard(self):
  rgb=fixtures.TrackingTests().image(322,240,100)
  backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=lambda rgb:[])
  tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0);r=tracker.update(rgb)
  self.assertFalse(r['frame_valid']);self.assertFalse(r['valid_mask'].any());self.assertFalse(r['image_joints_xy'].any())

 def test_person_box_alone_is_never_pose_and_current_boxes_not_reused(self):
  rgb=fixtures.TrackingTests().image(322,240,100);empty=np.zeros_like(rgb)
  backend=FloorDetectionBackend(ClockDetector(lambda rgb:fixtures._Result([])),lambda rgb:fixtures._Result([]),make_tracking_config(),person_detector=person_boxes)
  tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0);self.assertFalse(tracker.update(rgb)['frame_valid'])
  backend.set_source_timestamp_us(40000);self.assertFalse(tracker.update(empty)['frame_valid']);self.assertIsNone(backend.latest_diagnostics['global_target'])

 def test_category_boxes_must_overlap_same_current_native_person(self):
  rgb=fixtures.TrackingTests().image(322,240,100)
  wrong=lambda image:[{'bbox_xyxy':[0.,0.,10.,10.],'score':.99,'category':'person'}]
  backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=wrong);tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0)
  self.assertFalse(tracker.update(rgb)['frame_valid'])
  backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=person_boxes);tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0)
  self.assertTrue(tracker.update(rgb)['frame_valid'])

 def test_guard_required_and_asset_config_is_explicit(self):
  with self.assertRaises(ValueError):FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config())
  c=make_tracking_config();self.assertIn('person_detector',c['auxiliary_assets']);self.assertEqual(c['global_person_tracking']['score_min'],.3)


class GuardContractTests(unittest.TestCase):
 def test_local_RGB_category_cannot_establish_global_presence(self):
  rgb=fixtures.TrackingTests().image(322,240,100)
  def local_only(image):return [] if image.shape==rgb.shape else person_boxes(image)
  backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=local_only);tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0)
  self.assertFalse(tracker.update(rgb)['frame_valid']);self.assertIsNone(backend.current_target)

 def test_white_superclass_skip_clears_global_RGB_seed(self):
  rgb=fixtures.TrackingTests().image(322,240,100);backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=person_boxes);tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0);self.assertTrue(tracker.update(rgb)['frame_valid']);calls=backend.global_tracker.detector_calls
  backend.set_source_timestamp_us(40000);self.assertFalse(tracker.update(np.full_like(rgb,255))['frame_valid']);self.assertIsNone(backend.global_tracker.current_target);self.assertIsNone(backend.global_tracker.points);self.assertEqual(backend.global_tracker.detector_calls,calls)

 def test_known_chair_pose_must_match_global_actor_not_any_local_class(self):
  rgb=fixtures.TrackingTests().image(322,240,200);chair=fixtures.TrackingTests().image(322,240,30)
  backend=FloorDetectionBackend(ClockDetector(lambda image:fixtures.image_only_detector(chair)),lambda image:fixtures._Result([]),make_tracking_config(),person_detector=person_boxes);tracker=FloorPersonTracker(backend);backend.set_source_timestamp_us(0)
  self.assertFalse(tracker.update(rgb)['frame_valid']);self.assertFalse(backend.latest_diagnostics['attempts'][0]['target_matching'][0]['matched'])

 def test_auxiliary_asset_hash_is_checked_before_real_backend_creation(self):
  import tempfile
  from pathlib import Path
  from research.motion_lab.person_tracking_floor import open_floor_backend
  with tempfile.TemporaryDirectory() as t:
   p=Path(t)/'bad.onnx';p.write_bytes(b'badasset');config=make_tracking_config(person_detector_model_path=p)
   with self.assertRaisesRegex(ValueError,'asset hash'):
    with open_floor_backend('unused.task',config):pass

 def test_rotated_person_box_inverse_uses_native_geometry(self):
  from research.motion_lab.person_tracking_floor import sample_native_roi,rotate_roi_image,inverse_person_boxes
  rgb=np.zeros((96,160,3),np.uint8);image,m=sample_native_roi(rgb,[-20,-10,180,190],side=256);target=np.array([[20,30,1],[120,30,1],[20,70,1],[120,70,1]],float)
  for angle in [0,90,-90]:
   _,mr=rotate_roi_image(image,m,angle);q=target@np.asarray(mr).T;box=np.r_[q[:,:2].min(0),q[:,:2].max(0)];mapped=inverse_person_boxes([{'bbox_xyxy':box,'score':.9,'category':'person'}],mr);np.testing.assert_allclose(mapped[0]['bbox_xyxy'],[20,30,120,70],atol=1e-9)

class HardReacquireTests(unittest.TestCase):
 def test_far_global_switch_uses_fresh_crop_without_old_EMA(self):
  a=fixtures.TrackingTests().image(322,240,30);b=fixtures.TrackingTests().image(322,240,220)
  def build():
   backend=FloorDetectionBackend(ClockDetector(fixtures.image_only_detector),fixtures.image_only_detector,make_tracking_config(),person_detector=person_boxes);return backend,FloorPersonTracker(backend)
  backend,tracker=build();backend.set_source_timestamp_us(0);tracker.update(a);backend.set_source_timestamp_us(40000);changed=tracker.update(b)
  fresh_backend,fresh=build();fresh_backend.set_source_timestamp_us(0);expected=fresh.update(b)
  self.assertEqual(changed['tracking_state'],2);np.testing.assert_allclose(changed['bbox_xyxy'],expected['bbox_xyxy']);np.testing.assert_array_equal(changed['rgb_uint8'],expected['rgb_uint8'])
