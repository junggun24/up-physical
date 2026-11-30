"""Global human detector seeds identity; fresh RGB FB-LK tracks short misses.

Flow never renews semantic support and never creates an unseeded person.
YOLOX preprocessing follows OpenCV Zoo (Apache-2.0): RGB0..255,640 top-left
letterbox114, grids8/16/32, obj*80-class argmax,NMS.3/.5, personclass0.
"""
from pathlib import Path
import hashlib
import time
import cv2
import numpy as np
from .person_tracking import _white,make_tracking_config as pixel_config
from .person_tracking_temporal import RelativeSourceClock
from .person_detection_yolox import YoloXPersonDetector,MODEL_SHA256 as YOLOX_SHA

def make_global_tracking_config():
 return {'schema_version':'motion-lab-global-person-current-RGB-flow-v1','detector':'OpenCVZoo_YOLOX-S640_RGB_native_only','score_min':.3,'NMS_IoU':.5,'max_person_boxes':5,'refresh_seconds':.2,'global_support_max_age_seconds':2.,'source_gap_seconds':.12,'gray_max_side':640,'feature_max':80,'feature_quality':.01,'feature_min_distance_gray_px':5,'feature_mask':'central70percent_global_bbox_or_validatedBODYhull_clipped_to_bbox','LK_window_gray_px':21,'LK_levels':3,'FB_error_max_gray_px':1.5,'LK_error_max':30.,'minimum_tracks':12,'minimum_track_fraction':.6,'RANSAC_threshold_gray_px':2.5,'minimum_inlier_fraction':.65,'minimum_spread_fraction':.15,'scale_per_frame':[.8,1.25],'maximum_center_step_bbox_fraction':.25,'minimum_in_frame_area_fraction':.6,'pose_updates_target_or_semantic_TTL':False}

def _iou(a,b):
 lo=np.maximum(a[:2],b[:2]);hi=np.minimum(a[2:],b[2:]);inter=float(np.maximum(0,hi-lo).prod());union=float(np.prod(a[2:]-a[:2])+np.prod(b[2:]-b[:2])-inter);return inter/union if union>0 else 0.

class GlobalPersonTracker:
 def __init__(self,detector,config=None):
  self.config=make_global_tracking_config() if config is None else config
  if self.config!=make_global_tracking_config() or not callable(detector):raise ValueError('fixed global RGB tracker required')
  self.detector=detector;self.clock=RelativeSourceClock();self.last_frame_us=None;self.last_detector_us=None;self.last_global_support_us=None;self.prev_gray=None;self.points=None;self.polygon=None;self.native_size=None;self.current_target=None;self.detector_calls=0;self.ever_seen=False;self.was_lost=False
 def _clear(self):
  self.prev_gray=None;self.points=None;self.polygon=None;self.current_target=None;self.last_global_support_us=None;self.last_detector_us=None;self.was_lost=self.ever_seen
 def _gray(self,rgb):
  h,w=rgb.shape[:2];ratio=min(1.,640/max(h,w));gw,gh=max(16,round(w*ratio)),max(16,round(h*ratio));gray=cv2.cvtColor(cv2.resize(rgb,(gw,gh),interpolation=cv2.INTER_AREA),cv2.COLOR_RGB2GRAY);scale=np.array([gw/w,gh/h]);return gray,scale
 def _native_box(self,polygon,scale):
  p=(polygon+.5)/scale-.5;return np.r_[p.min(0),p.max(0)]
 def _seed_points(self,gray,scale,body=None):
  if self.polygon is None:return None
  lo=self.polygon.min(0);hi=self.polygon.max(0);center=(lo+hi)/2;half=(hi-lo)*.35;mask=np.zeros_like(gray);a=np.floor(center-half).astype(int);b=np.ceil(center+half).astype(int);cv2.rectangle(mask,tuple(a),tuple(b),255,-1)
  if body is not None and len(body)>=6:
   q=(np.asarray(body)+.5)*scale-.5;hull=cv2.convexHull(q.astype(np.float32));hm=np.zeros_like(gray);cv2.fillConvexPoly(hm,np.rint(hull[:,0]).astype(np.int32),255);hm=cv2.dilate(hm,np.ones((7,7),np.uint8));mask=cv2.bitwise_and(mask,hm)
  return cv2.goodFeaturesToTrack(gray,80,.01,5,mask=mask,blockSize=7)
 def set_validated_body_points(self,points):
  if self.current_target is None or self.prev_gray is None:return
  p=np.asarray(points,np.float64);box=np.asarray(self.current_target['bbox_xyxy']);p=p[np.isfinite(p).all(-1)&(p>=box[:2]).all(-1)&(p<=box[2:]).all(-1)] if p.ndim==2 and p.shape[1]==2 else np.empty((0,2))
  if len(p)<6:return
  scale=np.array([self.prev_gray.shape[1]/self.native_size[0],self.prev_gray.shape[0]/self.native_size[1]]);fresh=self._seed_points(self.prev_gray,scale,p)
  if fresh is not None and len(fresh)>=12:self.points=fresh
 def _flow(self,gray,scale,diag):
  if self.prev_gray is None or self.points is None or len(self.points)<12:return None
  p=self.points;kw={'winSize':(21,21),'maxLevel':3,'criteria':(cv2.TERM_CRITERIA_EPS|cv2.TERM_CRITERIA_COUNT,30,.01)};q,status,error=cv2.calcOpticalFlowPyrLK(self.prev_gray,gray,p,None,**kw)
  if q is None:return None
  back,bs,be=cv2.calcOpticalFlowPyrLK(gray,self.prev_gray,q,None,**kw)
  if back is None:return None
  fb=np.linalg.norm(back[:,0]-p[:,0],axis=1);valid=(status[:,0]>0)&(bs[:,0]>0)&np.isfinite(q[:,0]).all(1)&(fb<=1.5)&(error[:,0]<=30)&(q[:,0]>=0).all(1)&(q[:,0]<[gray.shape[1],gray.shape[0]]).all(1);n=int(valid.sum());diag.update(flow_tracks=n,flow_FB_median_gray_px=float(np.median(fb[valid])) if n else None)
  if n<12 or n/len(p)<.6:return None
  a=p[valid,0];b=q[valid,0];affine,inliers=cv2.estimateAffinePartial2D(a,b,method=cv2.RANSAC,ransacReprojThreshold=2.5,maxIters=1000,confidence=.99,refineIters=10)
  if affine is None or inliers is None or float(inliers.mean())<.65:return None
  good=b[inliers[:,0]>0];extent=np.maximum(1.,np.ptp(self.polygon,axis=0))
  if (np.ptp(good,axis=0)/extent<.15).any():return None
  size=float(np.sqrt(np.linalg.det(affine[:,:2]))) if np.linalg.det(affine[:,:2])>0 else 0
  polygon=np.c_[self.polygon,np.ones(4)]@affine.T;step=np.linalg.norm(polygon.mean(0)-self.polygon.mean(0))/max(extent)
  if not .8<=size<=1.25 or step>.25:return None
  box=self._native_box(polygon,scale);w,h=self.native_size;visible=np.maximum(0,np.minimum(box[2:],[w,h])-np.maximum(box[:2],[0,0])).prod()/max(1.,np.prod(box[2:]-box[:2]))
  if visible<.6:return None
  diag.update(flow_inlier_fraction=float(inliers.mean()),flow_scale=size,flow_center_step_bbox_fraction=float(step));return polygon,good.reshape(-1,1,2).astype(np.float32)
 def update(self,rgb,timestamp_us):
  if not isinstance(rgb,np.ndarray) or rgb.dtype!=np.uint8 or rgb.ndim!=3 or rgb.shape[-1]!=3 or not 16<=min(rgb.shape[:2]) or max(rgb.shape[:2])>4096:raise ValueError('bounded native uint8 RGB required')
  self.clock.update(timestamp_us);us=int(timestamp_us);gap=self.last_frame_us is not None and us-self.last_frame_us>120000;self.last_frame_us=us;h,w=rgb.shape[:2];diag={'timestamp_us':us,'source_gap_reset':gap,'global_detection_run':False,'hard_reacquired':False,'flow_tracks':0,'global_detection_seconds':0.}
  if gap or (self.native_size is not None and self.native_size!=(w,h)):self._clear()
  self.native_size=(w,h)
  if _white(rgb,pixel_config()):self._clear();diag['white_reset']=True;return {'target':None,'diagnostics':diag}
  gray,scale=self._gray(rgb);old=self.current_target;expired=self.last_global_support_us is not None and us-self.last_global_support_us>2000000
  if expired:self._clear();diag['global_support_expired']=True
  flow=self._flow(gray,scale,diag) if self.polygon is not None else None;polygon=flow[0] if flow is not None else None;tracked_points=flow[1] if flow is not None else None;due=self.last_detector_us is None or us-self.last_detector_us>=200000 or polygon is None;selected=None
  if due:
   started=time.perf_counter();boxes=self.detector(rgb);diag['global_detection_seconds']=time.perf_counter()-started;self.detector_calls+=1;self.last_detector_us=us;diag['global_detection_run']=True;diag['global_boxes']=boxes
   checked=[]
   for b in boxes[:5]:
    q=np.asarray(b['bbox_xyxy'],np.float64)
    if b.get('category')=='person' and .3<=b.get('score',0)<=1 and q.shape==(4,) and np.isfinite(q).all() and (q[2:]>q[:2]).all():checked.append(b)
   if checked:
    reference=self._native_box(polygon,scale) if polygon is not None else np.array(old['bbox_xyxy']) if old is not None and not expired else None
    selected=max(checked,key=lambda b:(_iou(np.array(b['bbox_xyxy']),reference),-np.linalg.norm((np.array(b['bbox_xyxy'][:2])+b['bbox_xyxy'][2:])/2-(reference[:2]+reference[2:])/2))) if reference is not None else max(checked,key=lambda b:float(np.prod(np.array(b['bbox_xyxy'][2:])-b['bbox_xyxy'][:2])))
    box=np.asarray(selected['bbox_xyxy'],np.float64);far=reference is not None and _iou(box,reference)<.1;diag['hard_reacquired']=bool(self.was_lost or far);self.last_global_support_us=us;self.ever_seen=True;self.was_lost=False;corners=np.array([[box[0],box[1]],[box[2],box[1]],[box[2],box[3]],[box[0],box[3]]]);polygon=(corners+.5)*scale-.5
  if polygon is None:self._clear();self.prev_gray=gray;return {'target':None,'diagnostics':diag}
  self.polygon=polygon;box=self._native_box(polygon,scale);source='global_detection' if selected is not None else 'flow_current_RGB';self.current_target={'bbox_xyxy':box.tolist(),'source':source,'current_global_class_score':float(selected['score']) if selected is not None else None,'global_support_age_seconds':(us-self.last_global_support_us)/1e6};self.prev_gray=gray;self.points=self._seed_points(gray,scale) if selected is not None else tracked_points;return {'target':dict(self.current_target),'diagnostics':diag}
