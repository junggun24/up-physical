"""Version3 RGB-only floor-pose redetection; historical frontends stay immutable.

Fresh landmarks are mandatory. Previous RGB crops guide search for <=.75s but
never stand in for a new detection. Occluded point xy/conf remain masked by the
immutable v2 observability policy. No world/z/GT/identity inputs are read.
"""
from __future__ import annotations
import copy
import contextlib
import json
import math
import re
from pathlib import Path
import av
from dataclasses import dataclass
import cv2
import numpy as np
from . import person_tracking_temporal as v2
from . import global_person_tracking as global_person
from .person_tracking import BODY,_hash,_json_hash,ARRAY_FIELDS,repair_white_flash_rgb

CACHE_SCHEMA='motion-lab-image-person-tracking-cache-v3'
CONFIG_SCHEMA='motion-lab-floor-person-tracker-v3'
QUALITY_PREVIOUS_ROI_RETRY=64
QUALITY_FIXED_TILE_RETRY=128
QUALITY_FIXED_ROTATION_RETRY=256


PERSON_ASSET_SHA256=global_person.YOLOX_SHA

def make_tracking_config(*,person_detector_model_path=None):
    path=Path(person_detector_model_path) if person_detector_model_path is not None else Path(__file__).resolve().parents[1]/'data/models/object_detection_yolox_2022nov.onnx'
    if not path.is_absolute():path=path.resolve()
    return {'schema_version':CONFIG_SCHEMA,'revision':'global-YOLOX-current-RGB-flow-v1','base_temporal':v2.make_tracking_config(model_variant='Heavy'),
        'retry_mode':'current_global_target_ROI_IMAGE_only_after_full_VIDEO_reject','retry_image_side':512,
        'target_ROI_expansion':1.5,'rotation_search':'fixed_0_then_plus90_minus90_on_CURRENTtargetROI',
        'global_person_tracking':global_person.make_global_tracking_config(),
        'target_pose_gate':{'bbox_IoU_min':.1,'pose_center_inside_current_target':True,'BODY_fraction_inside_expanded_target_min':.7,'torso_inside_min':3,'target_expansion':1.15},
        'maximum_pose_IMAGE_calls_per_frame':3,'category_box_alone_is_pose':False,'crop_category_establishes_presence':False,
        'auxiliary_assets':{'person_detector':{'path':str(path),'sha256':PERSON_ASSET_SHA256}},
        'coordinates':'inverse_pixel_center_affine_no_clamping_out_of_native_bounds','GT_or_identity_input_used':False,'estimated_z_used':False,'world_3d_used':False}


def _config(value=None):
    if value is None:return make_tracking_config()
    try:expected=make_tracking_config(person_detector_model_path=value['auxiliary_assets']['person_detector']['path'])
    except (KeyError,TypeError,ValueError) as exc:raise ValueError('unsupported global floor configuration') from exc
    if not isinstance(value,dict) or value!=expected:raise ValueError('unsupported global floor configuration')
    return copy.deepcopy(value)


@dataclass(frozen=True)
class ImagePoint:
    x:float;y:float;visibility:float;presence:float
    @property
    def z(self):raise AssertionError('depth must not enter RGB frontend')


@dataclass
class ImageResult:
    pose_landmarks:list
    @property
    def pose_world_landmarks(self):raise AssertionError('world3D must not enter RGB frontend')


def sample_native_roi(rgb,bbox,*,side=512):
    if not isinstance(rgb,np.ndarray) or rgb.dtype!=np.uint8 or rgb.ndim!=3 or rgb.shape[-1]!=3:
        raise ValueError('native uint8 RGB required')
    box=np.asarray(bbox,np.float64)
    if box.shape!=(4,) or not np.isfinite(box).all() or (box[2:]<=box[:2]).any() or type(side) is not int or not 32<=side<=1024:
        raise ValueError('finite positive RGB ROI and bounded output side required')
    center=(box[:2]+box[2:])/2;extent=float(max(box[2:]-box[:2]));lo=center-extent/2;scale=side/extent
    native_to_crop=np.array([[scale,0,(-lo[0]+.5)*scale-.5],[0,scale,(-lo[1]+.5)*scale-.5],[0,0,1]],np.float64)
    crop=cv2.warpAffine(rgb,native_to_crop[:2],(side,side),flags=cv2.INTER_LINEAR,borderMode=cv2.BORDER_CONSTANT,borderValue=(0,0,0))
    return crop,_ROIMatrix(native_to_crop,side)


def map_roi_result(result,native_to_crop,native_shape):
    h,w=native_shape;matrix=np.asarray(native_to_crop,np.float64);inverse=np.linalg.inv(matrix)
    # Affine inverse and explicit crop-side scale. The matrix scale encodes native
    # spacing, while the detector image width is supplied on the mapped matrix.
    size=getattr(native_to_crop,'crop_size_wh',None)
    if size is None:
        # sample_native_roi stores size in a tiny ndarray subclass, no labels.
        raise ValueError('ROI matrix must retain actual crop pixel dimensions')
    poses=[]
    for points in result.pose_landmarks:
        if len(points)!=33:continue
        xy=np.array([[float(p.x),float(p.y)] for p in points],np.float64)*size
        native=np.c_[xy,np.ones(len(xy))]@inverse.T
        native=native[:,:2]/np.array([w,h])
        poses.append([ImagePoint(float(q[0]),float(q[1]),float(p.visibility or 0),float(p.presence or 0)) for p,q in zip(points,native)])
    return ImageResult(poses)


class _ROIMatrix(np.ndarray):
    def __new__(cls,value,side):
        obj=np.asarray(value,np.float64).view(cls);obj.crop_size_wh=np.array([side,side] if np.isscalar(side) else side,dtype=np.float64);return obj




def rotate_roi_image(rgb,native_to_crop,angle):
    if angle not in (0,90,-90):raise ValueError('only fixed0,+90,-90 rotations, no mirror')
    h,w=rgb.shape[:2]
    if not np.array_equal(getattr(native_to_crop,'crop_size_wh',None),[w,h]):raise ValueError('actual ROI dimensions required')
    if angle==0:return rgb,native_to_crop
    if angle==90:
        rotation=np.array([[0,-1,h-1],[1,0,0],[0,0,1]],np.float64);image=cv2.rotate(rgb,cv2.ROTATE_90_CLOCKWISE)
    else:
        rotation=np.array([[0,1,0],[-1,0,w-1],[0,0,1]],np.float64);image=cv2.rotate(rgb,cv2.ROTATE_90_COUNTERCLOCKWISE)
    return image,_ROIMatrix(rotation@np.asarray(native_to_crop),[image.shape[1],image.shape[0]])


def _eligible(result,native_shape):
    h,w=native_shape;accepted=[];details=[]
    for points in result.pose_landmarks:
        if len(points)!=33:details.append({'points':len(points),'eligible':False});continue
        xy=np.array([[float(p.x),float(p.y)] for p in points]);presence=np.array([float(p.presence or 0) for p in points]);visibility=np.array([float(p.visibility or 0) for p in points])
        inside=np.isfinite(xy).all(-1)&(xy>=0).all(-1)&(xy<=1).all(-1)
        present=inside&np.isfinite(presence)&(presence>=.5);observable=present&np.isfinite(visibility)&(visibility>=.5)
        extent=float(np.ptp(xy[present]*np.array([w,h]),axis=0).max()) if present.any() else 0.
        ok=bool(present[BODY].sum()>=8 and present[[11,12,23,24]].sum()>=3 and extent>=12)
        details.append({'eligible':ok,'body_presence_inbounds':int(present[BODY].sum()),'torso_presence_inbounds':int(present[[11,12,23,24]].sum()),'body_observable':int(observable[BODY].sum()),'native_extent_pixels':extent})
        if ok:accepted.append(points)
    return ImageResult(accepted),{'raw_pose_count':len(result.pose_landmarks),'poses':details}




def _pose_box(result,native_shape,margin=0.):
    h,w=native_shape;points=result.pose_landmarks[0];xy=np.array([[float(p.x),float(p.y)] for p in points]);presence=np.array([float(p.presence or 0) for p in points])
    mask=np.isfinite(xy).all(-1)&np.isfinite(presence)&(presence>=.5)&(xy>=0).all(-1)&(xy<=1).all(-1);mask&=np.isin(np.arange(33),BODY)
    native=xy[mask]*[w,h];lo=native.min(0);hi=native.max(0)
    if margin:
        center=(lo+hi)/2;side=max(32.,float(max(hi-lo))*(1+2*margin));return np.r_[center-side/2,center+side/2]
    return np.r_[lo,hi]


def _bbox_iou(a,b):
    lo=np.maximum(a[:2],b[:2]);hi=np.minimum(a[2:],b[2:]);intersection=float(np.maximum(0.,hi-lo).prod());union=float(np.prod(a[2:]-a[:2])+np.prod(b[2:]-b[:2])-intersection)
    return intersection/union if union>0 else 0.


def _validated_person_boxes(boxes):
    if not isinstance(boxes,list) or len(boxes)>5:raise ValueError('bounded current person detections required')
    result=[]
    for b in boxes:
        q=np.asarray(b.get('bbox_xyxy'),np.float64);score=b.get('score')
        if q.shape!=(4,) or not np.isfinite(q).all() or (q[2:]<=q[:2]).any() or type(score) not in (int,float) or not np.isfinite(score):continue
        if b.get('category')=='person' and .3<=score<=1:result.append({'bbox_xyxy':q.tolist(),'score':float(score),'category':'person'})
    return result


def inverse_person_boxes(boxes,matrix):
    inverse=np.linalg.inv(np.asarray(matrix));mapped=[]
    for b in _validated_person_boxes(boxes):
        x0,y0,x1,y1=b['bbox_xyxy'];q=np.array([[x0,y0,1],[x1,y0,1],[x0,y1,1],[x1,y1,1]])@inverse.T
        mapped.append({'bbox_xyxy':np.r_[q[:,:2].min(0),q[:,:2].max(0)].tolist(),'score':b['score'],'category':'person'})
    return mapped


class FloorDetectionBackend:
    def __init__(self,primary,image_detector,config=None,*,person_detector=None):
        if not callable(person_detector):raise ValueError('global RGB person detector required')
        self.primary=primary;self.image_detector=image_detector;self.config=_config(config);self.clock=v2.RelativeSourceClock();self.timestamp_us=None
        self.global_tracker=global_person.GlobalPersonTracker(person_detector,self.config['global_person_tracking']);self.current_target=None;self.prepared_us=None;self.latest_diagnostics={};self.accepted_body_points=None
    def set_source_timestamp_us(self,us):
        self.clock.update(us);self.timestamp_us=int(us);self.primary.set_source_timestamp_us(us);self.prepared_us=None;self.current_target=None;self.accepted_body_points=None
        self.latest_diagnostics={'source_timestamp_us':int(us),'attempts':[],'accepted_by':'none','pose_IMAGE_calls':0,'global_target':None}
    def prepare(self,rgb):
        if self.prepared_us==self.timestamp_us:return
        if self.timestamp_us is None:raise ValueError('real source clock required')
        global_result=self.global_tracker.update(rgb,self.timestamp_us);self.prepared_us=self.timestamp_us;self.current_target=global_result['target'];self.latest_diagnostics['global_target']=global_result['target'];self.latest_diagnostics['global_tracking']=global_result['diagnostics']
    def observe(self,record):
        if record['frame_valid'] and self.accepted_body_points is not None:self.global_tracker.set_validated_body_points(self.accepted_body_points)
    def _gate(self,raw,rgb):
        result,stats=_eligible(raw,rgb.shape[:2]);stats['target_matching']=[]
        if self.current_target is None:return ImageResult([]),stats
        target=np.array(self.current_target['bbox_xyxy']);center=(target[:2]+target[2:])/2;half=(target[2:]-target[:2])*self.config['target_pose_gate']['target_expansion']/2;expanded=np.r_[center-half,center+half];h,w=rgb.shape[:2];g=self.config['target_pose_gate']
        for points in result.pose_landmarks[:1]:
            current=ImageResult([points]);box=_pose_box(current,(h,w));pc=(box[:2]+box[2:])/2;xy=np.array([[float(p.x),float(p.y)] for p in points])*[w,h];presence=np.array([float(p.presence or 0) for p in points]);visible=np.array([float(p.visibility or 0) for p in points]);present=np.isfinite(xy).all(-1)&np.isfinite(presence)&(presence>=.5)&(xy>=0).all(-1)&(xy<=[w,h]).all(-1);inside=(xy>=expanded[:2]).all(-1)&(xy<=expanded[2:]).all(-1);body=present[BODY];fraction=float(inside[BODY][body].mean()) if body.any() else 0.;torso=int((present[[11,12,23,24]]&inside[[11,12,23,24]]).sum());iou=_bbox_iou(box,target);center_inside=bool((pc>=target[:2]).all() and (pc<=target[2:]).all());ok=bool(iou>=.1 and center_inside and fraction>=.7 and torso>=3)
            stats['target_matching'].append({'pose_bbox_native':box.tolist(),'target_bbox_native':target.tolist(),'IoU':iou,'center_inside':center_inside,'body_fraction_inside_expanded_target':fraction,'torso_inside':torso,'matched':ok})
            if ok:
                observable=present&np.isfinite(visible)&(visible>=.5)&inside;self.accepted_body_points=xy[BODY][observable[BODY]];return current,stats
        return ImageResult([]),stats
    def __call__(self,rgb):
        self.prepare(rgb);d=self.latest_diagnostics
        if self.current_target is None:d['primary_not_run_no_global_or_current_RGB_target']=True;return ImageResult([])
        result,stats=self._gate(self.primary(rgb),rgb);d['attempts'].append({'mode':'full_VIDEO',**stats})
        if result.pose_landmarks:d['accepted_by']='full_VIDEO';return result
        box=np.array(self.current_target['bbox_xyxy']);center=(box[:2]+box[2:])/2;side=max(box[2:]-box[:2])*1.5;crop,matrix=sample_native_roi(rgb,np.r_[center-side/2,center+side/2],side=512)
        for angle in [0,90,-90]:
            image,transformed=rotate_roi_image(crop,matrix,angle);raw=self.image_detector(image);d['pose_IMAGE_calls']+=1;result,stats=self._gate(map_roi_result(raw,transformed,rgb.shape[:2]),rgb);d['attempts'].append({'mode':'current_global_target_ROI_IMAGE','rotation_degrees':angle,**stats})
            if result.pose_landmarks:d['accepted_by']='current_global_target_ROI_IMAGE';d['accepted_rotation_degrees']=angle;return result
        return ImageResult([])


class FloorPersonTracker(v2.PresencePersonTracker):
    def __init__(self,backend,config=None):
        self.floor_config=_config(config);self.backend=backend;self.last_update_us=None
        super().__init__(backend,self.floor_config['base_temporal']['image_tracking'])
    def update(self,rgb):
        us=self.backend.timestamp_us
        if us is None or (self.last_update_us is not None and us<=self.last_update_us):raise ValueError('one tracker update per real native timestamp required')
        # This explicit preparation also handles the immutable superclass white
        # short-circuit, and prevents a second target state update per frame.
        self.backend.prepare(rgb)
        if self.backend.latest_diagnostics['global_tracking'].get('hard_reacquired'):
            self.center=None;self.side=None;self.missing=self.config['max_missing']+1
        record=super().update(rgb);self.last_update_us=us;self.backend.observe(record)
        if self.backend.latest_diagnostics.get('accepted_by')=='current_global_target_ROI_IMAGE':record['quality_flags']|=128
        if self.backend.latest_diagnostics.get('accepted_rotation_degrees',0)!=0:record['quality_flags']|=256
        if record['frame_valid']:record['quality_flags']|=2048
        if self.backend.current_target and self.backend.current_target['source']=='flow_current_RGB':record['quality_flags']|=4096
        return record


@contextlib.contextmanager
def open_floor_backend(model_path,config=None):
    config=_config(config);asset=config['auxiliary_assets']['person_detector'];base=config['base_temporal']['image_tracking']
    if _hash(asset['path'])!=asset['sha256']:raise ValueError('global person detector asset hash mismatch')
    person=global_person.YoloXPersonDetector(asset['path'])
    with v2.open_landmarker_backend(model_path,running_mode='VIDEO',num_poses=1,config=base) as primary,v2.open_landmarker_backend(model_path,running_mode='IMAGE',num_poses=1,config=base) as image:
        yield FloorDetectionBackend(primary,image,config,person_detector=person)


BACKEND_SCHEMA='motion-lab-fresh-RGB-floor-backend-v3'
OFFICIAL_ASSET_SHA256=v2.OFFICIAL_ASSET_SHA256


def _write_cache(path,records,ids,pts,bases,source,model,config,source_hash,source_fps,injected,warmup,diagnostics):
    path=Path(path);path.mkdir(parents=True,exist_ok=False)
    records=repair_white_flash_rgb(records,config['base_temporal']['image_tracking'])
    fields=['rgb_uint8','image_joints_xy','confidence','valid_mask','crop_transform','native_size','bbox_xyxy']
    arrays={key:np.stack([r[key] for r in records]) for key in fields}
    arrays.update(frame_valid=np.array([r['frame_valid'] for r in records],bool),
        tracking_state=np.array([r['tracking_state'] for r in records],np.int8),
        quality_flags=np.array([r['quality_flags'] for r in records],np.uint16),
        source_frame_indices=np.asarray(ids,np.int64),raw_pts=np.array([0 if p is None else p for p in pts],np.int64),
        raw_pts_valid=np.array([p is not None for p in pts],bool),
        time_base_num=np.array([b[0] for b in bases],np.int64),time_base_den=np.array([b[1] for b in bases],np.int64))
    if source_fps is not None:times=[round(i*1e6/source_fps) for i in ids]
    else:
        if any(p is None for p in pts):raise ValueError('missing raw PTS requires explicit source_fps clock')
        times=[round(p*b[0]/b[1]*1e6) for p,b in zip(pts,bases)]
    if any(b<=a for a,b in zip(times,times[1:])):raise ValueError('nonmonotonic raw PTS requires explicit nominal source_fps')
    arrays['source_timestamps_us']=np.array(times,np.int64)
    np.savez_compressed(path/'arrays.npz',**arrays)
    manifest={'schema_version':CACHE_SCHEMA,'arrays_path':'arrays.npz','arrays_sha256':_hash(path/'arrays.npz'),
        'source_video':str(source),'source_video_sha256':source_hash,'detector_model_path':str(model),
        'detector_asset_sha256':_hash(model),'detector_name':'MediaPipePoseLandmarkerHeavyVIDEOplusFreshIMAGE_ROI_Tiles',
        'frontend_code_sha256':_hash(__file__),'tracking_core_code_sha256':_hash(Path(__file__).with_name('person_tracking.py')),
        'temporal_code_sha256':_hash(Path(v2.__file__)),
        'floor_retry_accept_counts':{k:sum(d.get('accepted_by')==k for d in diagnostics) for k in ['full_VIDEO','current_global_target_ROI_IMAGE','none']},
        'global_person_tracking_code_sha256':_hash(Path(global_person.__file__)),
        'person_detection_yolox_code_sha256':_hash(Path(global_person.__file__).with_name('person_detection_yolox.py')),
        'auxiliary_assets':copy.deepcopy(config['auxiliary_assets']),
        'IMAGE_retry_calls':sum(sum(a.get('mode')!='full_VIDEO' for a in d.get('attempts',[])) for d in diagnostics),
        'backend_schema':BACKEND_SCHEMA,'warmup_source_frames':warmup,'config':copy.deepcopy(config),'config_sha256':_json_hash(config),
        'source_fps':source_fps,'clock_basis':'nominal_source_frame_ordinal_fps' if source_fps else 'original_raw_pts',
        'selected_frame_count':len(ids),'source_frame_indices':list(map(int,ids)),
        'frame_valid_fraction':float(arrays['frame_valid'].mean()),'test_detector_injected':bool(injected),
        'quality_counts':{str(flag):int(((arrays['quality_flags']&flag)!=0).sum()) for flag in [1,2,4,8,16,32,128,256,2048,4096]},
        'tracking_scope':'one_person_image_continuity_not_identity_reidentification',
        'input_boundary':'RGB IMAGE_x_y_visibility_presence_only_no_z_world3D_GT_or_identity',
        'missing_policy':'all_source_frames_preserved_missing_pose_mask_false_even_if_RGB_interpolated',
        'native_frames_cached':False,'maximum_cached_native_frames':1}
    (path/'manifest.json').write_text(json.dumps(manifest,indent=2,sort_keys=True)+'\n')
    return path/'manifest.json'


def track_video_segments(video_path,segments,cache_root,*,model_path,source_fps=None,config=None,
                         detector_factory=None,progress=None):
    """Bounded sequential decoding, fresh VIDEO engine + RGB preroll per segment."""
    config=_config(config);base=config['base_temporal']['image_tracking']
    source=Path(video_path).resolve(strict=True);model=Path(model_path).resolve(strict=True)
    if detector_factory is None:
        for asset in config['auxiliary_assets'].values():
            if _hash(asset['path'])!=asset['sha256']:raise ValueError('auxiliary person detector asset hash mismatch')
    if detector_factory is None and _hash(model)!=OFFICIAL_ASSET_SHA256[config['base_temporal']['model_variant']]:
        raise ValueError('declared official image-landmark asset variant/hash mismatch')
    if not isinstance(segments,dict) or not 1<=len(segments)<=8 or any(not isinstance(k,str) or re.fullmatch(r'[A-Za-z0-9_-]{1,64}',k) is None for k in segments):
        raise ValueError('one to eight safe named contiguous source segments required')
    if source_fps is not None and (type(source_fps) not in (int,float) or not math.isfinite(source_fps) or not 0<source_fps<=240):
        raise ValueError('finite source fps required')
    ordered=[]
    for key,values in segments.items():
        ids=np.asarray(values)
        if ids.ndim!=1 or ids.dtype.kind not in 'iu' or not 1<=len(ids)<=2048 or (ids<0).any() or (ids>1000000).any():
            raise ValueError('one to2048 bounded contiguous native frame indices required')
        ids=ids.astype(np.int64)
        if (np.diff(ids)!=1).any():raise ValueError('strictly contiguous increasing native frame indices required')
        if (Path(cache_root)/key).exists():raise FileExistsError('cache exists')
        ordered.append((int(ids[0]),key,list(map(int,ids))))
    ordered.sort();source_hash=_hash(source);result={}
    with av.open(str(source)) as container,contextlib.ExitStack() as active:
        stream=container.streams.video[0];stream.codec_context.thread_count=2
        fps=source_fps or float(stream.average_rate)
        if not math.isfinite(fps) or fps<=0:raise ValueError('bounded real source rate required')
        warm=round(config['base_temporal']['preroll_seconds']*fps)
        if any(max(0,b[0]-warm)<=a[2][-1] for a,b in zip(ordered,ordered[1:])):
            raise ValueError('segments including declared preroll must not overlap')
        pointer=0;engine=None;tracker=None;buffer=None
        for index,frame in enumerate(container.decode(stream)):
            if pointer>=len(ordered):break
            start,key,ids=ordered[pointer];warm_start=max(0,start-warm)
            if index<warm_start:continue
            if engine is None:
                context=(detector_factory(model,config) if detector_factory else open_floor_backend(model,config))
                engine=active.enter_context(context);tracker=FloorPersonTracker(engine,config)
                buffer={'records':[],'ids':[],'pts':[],'bases':[],'diagnostics':[]}
            if frame.time_base is None:raise ValueError('source time base missing')
            if source_fps is not None:timestamp_us=round(index*1e6/source_fps)
            elif frame.pts is not None:timestamp_us=round(float(frame.pts*frame.time_base)*1e6)
            else:raise ValueError('original PTS missing; explicit nominal source fps required')
            engine.set_source_timestamp_us(timestamp_us)
            record=tracker.update(frame.to_ndarray(format='rgb24'))
            if index>=start:
                buffer['records'].append(record);buffer['ids'].append(index);buffer['pts'].append(frame.pts)
                buffer['diagnostics'].append(copy.deepcopy(engine.latest_diagnostics))
                buffer['bases'].append([frame.time_base.numerator,frame.time_base.denominator])
            if index==ids[-1]:
                path=_write_cache(Path(cache_root)/key,buffer['records'],buffer['ids'],buffer['pts'],buffer['bases'],
                    source,model,config,source_hash,source_fps,detector_factory is not None,[warm_start,start-1],buffer['diagnostics'])
                result[key]=path
                if progress is not None:progress(key,str(path))
                active.close();engine=None;tracker=None;buffer=None;pointer+=1
    if set(result)!=set(segments):raise ValueError('requested native source frame missing')
    if _hash(source)!=source_hash:raise ValueError('source changed during tracking')
    return result


def track_video_segment(video_path,source_frame_indices,cache_dir,*,model_path,source_fps=None,config=None,detector_factory=None):
    directory=Path(cache_dir)
    return track_video_segments(video_path,{directory.name:source_frame_indices},directory.parent,
        model_path=model_path,source_fps=source_fps,config=config,detector_factory=detector_factory)[directory.name]


def load_tracking_cache(manifest_path,*,allow_test_detector=False,verify_assets=True):
    path=Path(manifest_path);wire=json.loads(path.read_text())
    if not isinstance(wire,dict) or wire.get('schema_version')!=CACHE_SCHEMA or wire.get('arrays_path')!='arrays.npz':
        raise ValueError('unsupported image tracking cache manifest')
    n=wire.get('selected_frame_count');ids=wire.get('source_frame_indices')
    if type(n) is not int or not 1<=n<=2048:raise ValueError('bounded integer selected frame count required')
    if not isinstance(ids,list) or len(ids)!=n or any(type(i) is not int or not 0<=i<=1000000 for i in ids) or any(b!=a+1 for a,b in zip(ids,ids[1:])):
        raise ValueError('bounded increasing source frame indices required')
    config=_config(wire.get('config'))
    if wire.get('config_sha256')!=_json_hash(config) or wire.get('frontend_code_sha256')!=_hash(__file__):
        raise ValueError('tracking config or frontend code hash mismatch')
    if wire.get('person_detection_yolox_code_sha256')!=_hash(Path(global_person.__file__).with_name('person_detection_yolox.py')):raise ValueError('global detector code hash mismatch')
    if wire.get('global_person_tracking_code_sha256')!=_hash(Path(global_person.__file__)):raise ValueError('global person tracker code hash mismatch')
    if wire.get('temporal_code_sha256')!=_hash(Path(v2.__file__)):
        raise ValueError('transitive temporal frontend code hash mismatch')
    if wire.get('tracking_core_code_sha256')!=_hash(Path(__file__).with_name('person_tracking.py')):
        raise ValueError('tracking core code hash mismatch')
    if wire.get('detector_name')!='MediaPipePoseLandmarkerHeavyVIDEOplusFreshIMAGE_ROI_Tiles':
        raise ValueError('declared image-landmark detector mode mismatch')
    if not wire.get('test_detector_injected') and wire.get('detector_asset_sha256')!=OFFICIAL_ASSET_SHA256[config['base_temporal']['model_variant']]:
        raise ValueError('declared official image-landmark asset hash mismatch')
    if wire.get('test_detector_injected') and not allow_test_detector:raise ValueError('test detector cache cannot train a real model')
    if _hash(path.parent/'arrays.npz')!=wire.get('arrays_sha256'):raise ValueError('tracking arrays hash mismatch')
    if wire.get('auxiliary_assets')!=config['auxiliary_assets']:raise ValueError('auxiliary detector config/manifest mismatch')
    if verify_assets:
        for asset in wire['auxiliary_assets'].values():
            if _hash(asset['path'])!=asset['sha256']:raise ValueError('auxiliary detector asset hash mismatch')
        for name,field in [('source_video','source_video_sha256'),('detector_model_path','detector_asset_sha256')]:
            if _hash(wire[name])!=wire.get(field):raise ValueError('original tracking asset hash mismatch')
    with np.load(path.parent/'arrays.npz',allow_pickle=False) as archive:
        if set(archive.files)!=ARRAY_FIELDS:raise ValueError('tracking cache contains unsupported or leaking arrays')
        arrays={k:archive[k] for k in archive.files}
    n=wire.get('selected_frame_count');side=config['base_temporal']['image_tracking']['crop_side']
    shapes={'rgb_uint8':(n,side,side,3),'image_joints_xy':(n,33,2),'confidence':(n,33),'valid_mask':(n,33),
        'frame_valid':(n,),'tracking_state':(n,),'source_frame_indices':(n,),'raw_pts':(n,),'raw_pts_valid':(n,),
        'time_base_num':(n,),'time_base_den':(n,),'source_timestamps_us':(n,),'crop_transform':(n,3,3),
        'native_size':(n,2),'quality_flags':(n,),'bbox_xyxy':(n,4)}
    for key,value in arrays.items():
        if value.shape!=shapes[key] or value.dtype.kind not in 'biuf' or not np.isfinite(value).all():
            raise ValueError('invalid numeric image tracking array '+key)
    if (arrays['rgb_uint8'].dtype!=np.uint8 or arrays['valid_mask'].dtype!=np.bool_
            or arrays['frame_valid'].dtype!=np.bool_ or arrays['raw_pts_valid'].dtype!=np.bool_
            or not np.array_equal(arrays['source_frame_indices'],wire.get('source_frame_indices'))
            or (np.diff(arrays['source_timestamps_us'])<=0).any() or (arrays['time_base_den']<=0).any()
            or (arrays['confidence']<0).any() or (arrays['confidence']>1).any()
            or np.abs(arrays['image_joints_xy'][arrays['valid_mask']]).max(initial=0)>1.00001):
        raise ValueError('invalid image tracking pixel/clock/confidence contract')
    integer_fields=['source_frame_indices','raw_pts','time_base_num','time_base_den','source_timestamps_us','native_size','tracking_state','quality_flags']
    if any(arrays[k].dtype.kind not in 'iu' for k in integer_fields):raise ValueError('integer geometry/clock/state arrays required')
    if (arrays['native_size']<16).any() or (arrays['native_size']>4096).any() or (arrays['time_base_num']<=0).any() or not np.isin(arrays['tracking_state'],[0,1,2]).all():
        raise ValueError('invalid bounded native geometry/clock/state contract')
    missing=~arrays['frame_valid']
    if (arrays['valid_mask'][missing].any() or arrays['confidence'][missing].any()
            or arrays['image_joints_xy'][missing].any()):raise ValueError('missing frames must not contain plausible pose features')
    return arrays,wire
