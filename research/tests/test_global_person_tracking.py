import unittest
from unittest.mock import patch
import cv2,numpy as np
from research.motion_lab.global_person_tracking import GlobalPersonTracker,make_global_tracking_config

def sprite(w=320,h=240,x=70,y=60):
 rgb=np.zeros((h,w,3),np.uint8);texture=np.random.default_rng(7).integers(70,250,(100,80,3),dtype=np.uint8);rgb[y:y+100,x:x+80]=texture;return rgb

def RGB_detector(rgb):
 yy,xx=np.where(rgb.sum(-1)>60)
 return [] if not len(xx) else [{'bbox_xyxy':[float(xx.min()),float(yy.min()),float(xx.max()+1),float(yy.max()+1)],'score':.9,'category':'person'}]

class FlowTests(unittest.TestCase):
 def test_fresh_pixels_track_translation_without_renewing_global_support(self):
  calls=[]
  def detector(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(detector)
  self.assertIsNotNone(t.update(sprite(),0)['target'])
  for i in range(1,11):
   r=t.update(sprite(x=70+3*i,y=60+2*i),i*40000);self.assertIsNotNone(r['target']);self.assertEqual(r['target']['source'],'flow_current_RGB')
   np.testing.assert_allclose(r['target']['bbox_xyxy'][:2],[70+3*i,60+2*i],atol=3)
  self.assertEqual(t.last_global_support_us,0)
  for i in range(11,51):self.assertIsNotNone(t.update(sprite(x=100,y=80),i*40000)['target'])
  expired=t.update(sprite(x=100,y=80),2040000);self.assertIsNone(expired['target']);self.assertTrue(expired['diagnostics']['global_support_expired'])

 def test_no_global_seed_exit_white_and_gap_never_copy_old_box(self):
  t=GlobalPersonTracker(lambda rgb:[])
  for i in range(3):self.assertIsNone(t.update(sprite(x=70+i),i*40000)['target'])
  calls=[]
  def first(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(first);self.assertIsNotNone(t.update(sprite(),0)['target']);self.assertIsNone(t.update(np.zeros((240,320,3),np.uint8),40000)['target'])
  t=GlobalPersonTracker(first);self.assertIsNone(t.update(sprite(),0)['target'])
  t=GlobalPersonTracker(RGB_detector);t.update(sprite(),0);before=t.detector_calls
  self.assertIsNone(t.update(np.full((240,320,3),255,np.uint8),40000)['target']);self.assertEqual(t.detector_calls,before)

 def test_bad_forward_backward_points_reject_and_force_global_refresh(self):
  calls=[]
  def first(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(first);t.update(sprite(),0)
  def bad(a,b,points,*args,**kw):return points+20,np.ones((len(points),1),np.uint8),np.zeros((len(points),1),np.float32)
  with patch.object(cv2,'calcOpticalFlowPyrLK',side_effect=bad):r=t.update(sprite(x=73),40000)
  self.assertIsNone(r['target']);self.assertGreaterEqual(len(calls),2)

 def test_non_square_native_inverse_and_body_mask_cannot_move_target(self):
  calls=[]
  def first(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(first);r=t.update(sprite(1024,576,x=200,y=160),0);old=r['target']['bbox_xyxy'].copy();t.set_validated_body_points(np.array([[210,170],[250,170],[270,200],[250,240],[210,240],[215,200]],float));np.testing.assert_array_equal(t.current_target['bbox_xyxy'],old)
  r=t.update(sprite(1024,576,x=208,y=164),40000);self.assertIsNotNone(r['target']);np.testing.assert_allclose(r['target']['bbox_xyxy'][:2],[208,164],atol=4)
  with self.assertRaises(ValueError):t.update(sprite(),40000)

class IdentityTests(unittest.TestCase):
 def test_flow_does_not_replenish_rectangle_background_features(self):
  calls=[]
  def first(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(first)
  with patch.object(t,'_seed_points',wraps=t._seed_points) as seed:
   t.update(sprite(),0);count=seed.call_count
   for i in range(1,5):self.assertIsNotNone(t.update(sprite(x=70+3*i),i*40000)['target'])
   self.assertEqual(seed.call_count,count)

 def test_source_gap_resets_and_far_detection_is_hard_reacquire(self):
  calls=[]
  def first(rgb):calls.append(1);return RGB_detector(rgb) if len(calls)==1 else []
  t=GlobalPersonTracker(first);t.update(sprite(),0);t.update(sprite(x=73),40000);r=t.update(sprite(x=76),200000)
  self.assertTrue(r['diagnostics']['source_gap_reset']);self.assertIsNone(r['target'])
  t=GlobalPersonTracker(RGB_detector);t.update(sprite(),0);r=t.update(sprite(x=210),40000)
  self.assertIsNotNone(r['target']);self.assertTrue(r['diagnostics']['hard_reacquired'])
