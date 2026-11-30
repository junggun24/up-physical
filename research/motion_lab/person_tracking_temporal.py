"""Versioned temporal IMAGE-landmark backend; v1 IMAGE caches stay immutable.

VIDEO means MediaPipe's previous visible-pose ROI, not world/depth features.
Presence and per-joint observability are separate. All policies and the real
source clock are versioned, while the historical v1 module remains immutable.
"""
from __future__ import annotations

import contextlib
import copy
import json
import math
import re
from pathlib import Path
import av
import cv2
import numpy as np

from .person_tracking import (_config, PersonTracker, BODY, _white, QUALITY_WHITE_FLASH,
    QUALITY_DETECTOR_MISSING, QUALITY_CROP_PADDING, QUALITY_REACQUIRED,
    _hash, _json_hash, ARRAY_FIELDS, repair_white_flash_rgb, make_tracking_config as make_image_config)

BACKEND_SCHEMA='motion-lab-temporal-image-landmarker-backend-v1'


class RelativeSourceClock:
    def __init__(self):
        self.origin_us=None;self.last_us=None;self.timestamp_ms=None

    def update(self,timestamp_us):
        if isinstance(timestamp_us,(bool,np.bool_)) or not isinstance(timestamp_us,(int,np.integer)):
            raise ValueError('original or nominal source timestamp must be integer microseconds')
        timestamp_us=int(timestamp_us)
        if self.last_us is not None and timestamp_us<=self.last_us:
            raise ValueError('source clock must increase; do not sort or invent time steps')
        origin=timestamp_us if self.origin_us is None else self.origin_us
        ms=int(round((timestamp_us-origin)/1000))
        if self.timestamp_ms is not None and ms<=self.timestamp_ms:
            raise ValueError('source clock does not provide distinct real millisecond timestamps')
        self.origin_us=origin;self.last_us=timestamp_us;self.timestamp_ms=ms
        return ms


class LandmarkerBackend:
    def __init__(self,engine,running_mode,config,image_builder):
        if running_mode not in ('IMAGE','VIDEO'):raise ValueError('explicit IMAGE or VIDEO backend required')
        self.engine=engine;self.running_mode=running_mode;self.config=_config(config)
        self.image_builder=image_builder;self.clock=RelativeSourceClock()

    def set_source_timestamp_us(self,timestamp_us):
        return self.clock.update(timestamp_us)

    def __call__(self,rgb):
        h,w=rgb.shape[:2];ratio=min(1.,self.config['detector_max_side']/max(w,h))
        image=cv2.resize(rgb,(max(1,round(w*ratio)),max(1,round(h*ratio))),interpolation=cv2.INTER_AREA) if ratio<1 else rgb
        image=self.image_builder(np.ascontiguousarray(image))
        if self.running_mode=='IMAGE':return self.engine.detect(image)
        if self.clock.timestamp_ms is None:raise ValueError('VIDEO inference requires an explicit real source clock')
        return self.engine.detect_for_video(image,self.clock.timestamp_ms)


@contextlib.contextmanager
def open_landmarker_backend(model_path,*,running_mode='VIDEO',config=None,num_poses=2):
    if type(num_poses) is not int or num_poses not in (1,2):
        raise ValueError('explicit num_poses1 or2 required')
    import mediapipe as mp
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision
    config=_config(config)
    if running_mode not in ('IMAGE','VIDEO'):raise ValueError('explicit IMAGE or VIDEO backend required')
    options=vision.PoseLandmarkerOptions(base_options=mp_python.BaseOptions(
        model_asset_path=str(model_path),delegate=mp_python.BaseOptions.Delegate.CPU),
        running_mode=getattr(vision.RunningMode,running_mode),num_poses=num_poses,
        min_pose_detection_confidence=.5,min_pose_presence_confidence=.5,
        min_tracking_confidence=.5,output_segmentation_masks=False)
    with vision.PoseLandmarker.create_from_options(options) as engine:
        yield LandmarkerBackend(engine,running_mode,config,
            lambda rgb:mp.Image(image_format=mp.ImageFormat.SRGB,data=rgb))


class PresencePersonTracker(PersonTracker):
    """Human-presence gate is separate from honest per-joint observability.

    At least8 body and3 torso points must have image presence>=.5/inbounds.
    Their estimated image coordinates bound the crop. Only visibility>=.5
    points enter model features; occluded coordinates/confidence are zero.
    """
    def update(self,rgb):
        if (not isinstance(rgb,np.ndarray) or rgb.dtype!=np.uint8 or rgb.ndim!=3
                or rgb.shape[-1]!=3 or not 16<=rgb.shape[0]<=4096 or not 16<=rgb.shape[1]<=4096):
            raise ValueError('native uint8 RGB HWC with dimensions16..4096 required')
        h,w=rgb.shape[:2];c=self.config;white=bool(_white(rgb,c));candidates=[]
        if not white:
            result=self.detector(rgb)
            # Intentionally no getattr/read of z or pose_world_landmarks.
            for points in result.pose_landmarks:
                if len(points)!=33:continue
                xy=np.array([[float(p.x),float(p.y)] for p in points],np.float64)
                visibility=np.array([float(p.visibility or 0) for p in points])
                presence=np.array([float(p.presence or 0) for p in points])
                inside=np.isfinite(xy).all(-1)&(xy>=0).all(-1)&(xy<=1).all(-1)
                present=inside&np.isfinite(presence)&(presence>=c['min_confidence'])
                if present[BODY].sum()<8 or present[[11,12,23,24]].sum()<3:continue
                confidence=np.minimum(visibility,presence)
                valid=present&np.isfinite(visibility)&(visibility>=c['min_confidence'])
                native=xy*np.array([w,h]);lo=native[present].min(0);hi=native[present].max(0)
                if max(hi-lo)<12:continue
                center=(lo+hi)/2;side=float(max(hi-lo)*(1+2*c['margin']))
                candidates.append((center,side,native,confidence,valid,float(np.prod(hi-lo)),present))
        if candidates:
            if self.center is not None and self.missing<=c['max_missing']:
                chosen=min(candidates,key=lambda x:float(np.linalg.norm(x[0]-self.center))/max(self.side,1))
            else:chosen=max(candidates,key=lambda x:x[5])
            center,side,native,confidence,valid,_,present=chosen
            reacquired=self.ever_seen and self.missing>c['max_missing']
            if self.center is not None and not reacquired:
                center=c['center_alpha']*center+(1-c['center_alpha'])*self.center
                side=c['scale_alpha']*side+(1-c['scale_alpha'])*self.side
            # ROI uses estimated present image points, including occluded points; never expose them as visible features.
            required=float(np.abs(native[present]-center).max())*2*(1+c['margin'])
            side=max(32.,side,required)
            self.center=center;self.side=side;self.missing=0;self.ever_seen=True
            frame_valid=True;state=2 if reacquired else 1
        else:
            self.missing+=1;frame_valid=False;state=0
            native=np.zeros((33,2));confidence=np.zeros(33);valid=np.zeros(33,bool)
            if self.center is None or self.missing>c['max_missing']:
                center=np.array([w/2,h/2]);side=float(max(w,h))
            else:center=self.center.copy();side=self.side
        side=min(float(side),float(2*max(w,h)));lo=np.asarray(center)-side/2;hi=lo+side
        scale=c['crop_side']/side
        transform=np.array([[scale,0,(-lo[0]+.5)*scale-.5],
                            [0,scale,(-lo[1]+.5)*scale-.5],[0,0,1]],np.float32)
        crop=cv2.warpAffine(rgb,transform[:2],(c['crop_side'],c['crop_side']),flags=cv2.INTER_LINEAR,
                            borderMode=cv2.BORDER_CONSTANT,borderValue=(0,0,0))
        flags=(QUALITY_WHITE_FLASH if white else 0)|(QUALITY_DETECTOR_MISSING if not frame_valid else 0)
        if (lo<0).any() or hi[0]>w or hi[1]>h:flags|=QUALITY_CROP_PADDING
        if state==2:flags|=QUALITY_REACQUIRED
        crop_xy=(native@transform[:2,:2].T+transform[:2,2]+.5)/c['crop_side']*2-1
        valid &= (np.abs(crop_xy)<=1).all(-1)
        if not frame_valid:
            frame_valid=False;state=0;valid[:]=False
        crop_xy[~valid]=0;confidence=np.clip(confidence,0,1);confidence[~valid]=0
        return {'rgb_uint8':crop,'image_joints_xy':crop_xy.astype(np.float32),
            'confidence':confidence.astype(np.float32),'valid_mask':valid,'frame_valid':bool(frame_valid),
            'tracking_state':state,'crop_transform':transform,'native_size':np.array([w,h],np.int32),
            'quality_flags':int(flags),'bbox_xyxy':np.r_[lo,hi].astype(np.float32)}



CACHE_SCHEMA='motion-lab-image-person-tracking-cache-v2'
CONFIG_SCHEMA='motion-lab-temporal-person-tracker-v2'
OFFICIAL_ASSET_SHA256={'Full':'5134a3aad27a58b93da0088d431f366da362b44e3ccfbe3462b3827a839011b1',
    'Heavy':'64437af838a65d18e5ba7a0d39b465540069bc8aae8308de3e318aad31fcbc7b'}

def make_tracking_config(*,model_variant='Heavy'):
    if model_variant not in ('Full','Heavy'):raise ValueError('official Full or Heavy image landmark asset required')
    return {'schema_version':CONFIG_SCHEMA,'image_tracking':make_image_config(),
        'running_mode':'VIDEO','num_poses':1,'model_variant':model_variant,'preroll_seconds':2.,
        'presence_policy':{'body_min':8,'torso_min':3,'presence_min':.5,'minimum_extent_pixels':12,
            'points_in_native_bounds':True,'crop_uses_estimated_present_points_including_occluded':True},
        'feature_policy':'per_joint_presence_and_visibility_ge_.5_only_other_xy_confidence_zero',
        'segment_reset':'new_detector_clock_and_tracker_per_disjoint_segment',
        'clock_policy':'relative_original_monotonic_PTS_or_explicit_nominal_frame_ordinal_fps',
        'ROI_retry':'none','estimated_z_used':False,'world_3d_used':False,'GT_or_identity_used':False}


def _temporal_config(config):
    if config is None:return make_tracking_config()
    if not isinstance(config,dict) or config!=make_tracking_config(model_variant=config.get('model_variant')):
        raise ValueError('unsupported temporal tracking configuration')
    return copy.deepcopy(config)


def _write_cache(path,records,ids,pts,bases,source,model,config,source_hash,source_fps,injected,warmup):
    path=Path(path);path.mkdir(parents=True,exist_ok=False)
    records=repair_white_flash_rgb(records,config['image_tracking'])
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
        'detector_asset_sha256':_hash(model),'detector_name':'MediaPipePoseLandmarker'+config['model_variant']+config['running_mode'],
        'frontend_code_sha256':_hash(__file__),'tracking_core_code_sha256':_hash(Path(__file__).with_name('person_tracking.py')),
        'backend_schema':BACKEND_SCHEMA,'warmup_source_frames':warmup,'config':copy.deepcopy(config),'config_sha256':_json_hash(config),
        'source_fps':source_fps,'clock_basis':'nominal_source_frame_ordinal_fps' if source_fps else 'original_raw_pts',
        'selected_frame_count':len(ids),'source_frame_indices':list(map(int,ids)),
        'frame_valid_fraction':float(arrays['frame_valid'].mean()),'test_detector_injected':bool(injected),
        'quality_counts':{str(flag):int(((arrays['quality_flags']&flag)!=0).sum()) for flag in [1,2,4,8,16,32]},
        'tracking_scope':'one_person_image_continuity_not_identity_reidentification',
        'input_boundary':'RGB IMAGE_x_y_visibility_presence_only_no_z_world3D_GT_or_identity',
        'missing_policy':'all_source_frames_preserved_missing_pose_mask_false_even_if_RGB_interpolated',
        'native_frames_cached':False,'maximum_cached_native_frames':1}
    (path/'manifest.json').write_text(json.dumps(manifest,indent=2,sort_keys=True)+'\n')
    return path/'manifest.json'


def track_video_segments(video_path,segments,cache_root,*,model_path,source_fps=None,config=None,
                         detector_factory=None,progress=None):
    """Bounded sequential decoding, fresh VIDEO engine + RGB preroll per segment."""
    config=_temporal_config(config);base=config['image_tracking']
    source=Path(video_path).resolve(strict=True);model=Path(model_path).resolve(strict=True)
    if detector_factory is None and _hash(model)!=OFFICIAL_ASSET_SHA256[config['model_variant']]:
        raise ValueError('declared official image-landmark asset variant/hash mismatch')
    if not isinstance(segments,dict) or not 1<=len(segments)<=8 or any(not isinstance(k,str) or re.fullmatch(r'[A-Za-z0-9_-]{1,64}',k) is None for k in segments):
        raise ValueError('one to eight safe named contiguous source segments required')
    if source_fps is not None and (type(source_fps) not in (int,float) or not math.isfinite(source_fps) or not 0<source_fps<=240):
        raise ValueError('finite source fps required')
    ordered=[]
    for key,values in segments.items():
        ids=np.asarray(values)
        if ids.ndim!=1 or ids.dtype.kind not in 'iu' or not 1<=len(ids)<=2048 or ids[0]<0 or ids[-1]>1000000 or (np.diff(ids)!=1).any():
            raise ValueError('one to2048 contiguous native frame indices required')
        if (Path(cache_root)/key).exists():raise FileExistsError('cache exists')
        ordered.append((int(ids[0]),key,list(map(int,ids))))
    ordered.sort();source_hash=_hash(source);result={}
    with av.open(str(source)) as container,contextlib.ExitStack() as active:
        stream=container.streams.video[0];stream.codec_context.thread_count=2
        fps=source_fps or float(stream.average_rate)
        if not math.isfinite(fps) or fps<=0:raise ValueError('bounded real source rate required')
        warm=round(config['preroll_seconds']*fps)
        if any(max(0,b[0]-warm)<=a[2][-1] for a,b in zip(ordered,ordered[1:])):
            raise ValueError('segments including declared preroll must not overlap')
        pointer=0;engine=None;tracker=None;buffer=None
        for index,frame in enumerate(container.decode(stream)):
            if pointer>=len(ordered):break
            start,key,ids=ordered[pointer];warm_start=max(0,start-warm)
            if index<warm_start:continue
            if engine is None:
                context=(detector_factory(model,base) if detector_factory else open_landmarker_backend(model,
                    config=base,running_mode=config['running_mode'],num_poses=config['num_poses']))
                engine=active.enter_context(context);tracker=PresencePersonTracker(engine,base)
                buffer={'records':[],'ids':[],'pts':[],'bases':[]}
            if frame.time_base is None:raise ValueError('source time base missing')
            if source_fps is not None:timestamp_us=round(index*1e6/source_fps)
            elif frame.pts is not None:timestamp_us=round(float(frame.pts*frame.time_base)*1e6)
            else:raise ValueError('original PTS missing; explicit nominal source fps required')
            engine.set_source_timestamp_us(timestamp_us)
            record=tracker.update(frame.to_ndarray(format='rgb24'))
            if index>=start:
                buffer['records'].append(record);buffer['ids'].append(index);buffer['pts'].append(frame.pts)
                buffer['bases'].append([frame.time_base.numerator,frame.time_base.denominator])
            if index==ids[-1]:
                path=_write_cache(Path(cache_root)/key,buffer['records'],buffer['ids'],buffer['pts'],buffer['bases'],
                    source,model,config,source_hash,source_fps,detector_factory is not None,[warm_start,start-1])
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
    config=_temporal_config(wire.get('config'))
    if wire.get('config_sha256')!=_json_hash(config) or wire.get('frontend_code_sha256')!=_hash(__file__):
        raise ValueError('tracking config or frontend code hash mismatch')
    if wire.get('tracking_core_code_sha256')!=_hash(Path(__file__).with_name('person_tracking.py')):
        raise ValueError('tracking core code hash mismatch')
    if wire.get('detector_name')!='MediaPipePoseLandmarker'+config['model_variant']+config['running_mode']:
        raise ValueError('declared image-landmark detector mode mismatch')
    if not wire.get('test_detector_injected') and wire.get('detector_asset_sha256')!=OFFICIAL_ASSET_SHA256[config['model_variant']]:
        raise ValueError('declared official image-landmark asset hash mismatch')
    if wire.get('test_detector_injected') and not allow_test_detector:raise ValueError('test detector cache cannot train a real model')
    if _hash(path.parent/'arrays.npz')!=wire.get('arrays_sha256'):raise ValueError('tracking arrays hash mismatch')
    if verify_assets:
        for name,field in [('source_video','source_video_sha256'),('detector_model_path','detector_asset_sha256')]:
            if _hash(wire[name])!=wire.get(field):raise ValueError('original tracking asset hash mismatch')
    with np.load(path.parent/'arrays.npz',allow_pickle=False) as archive:
        if set(archive.files)!=ARRAY_FIELDS:raise ValueError('tracking cache contains unsupported or leaking arrays')
        arrays={k:archive[k] for k in archive.files}
    n=wire.get('selected_frame_count');side=config['image_tracking']['crop_side']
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
    missing=~arrays['frame_valid']
    if (arrays['valid_mask'][missing].any() or arrays['confidence'][missing].any()
            or arrays['image_joints_xy'][missing].any()):raise ValueError('missing frames must not contain plausible pose features')
    return arrays,wire
