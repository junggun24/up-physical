"""Streaming RGB-only one-person following, image landmarks and safe caches.

Only MediaPipe IMAGE x/y/visibility/presence are read. Estimated z, world3D,
labels, subject IDs and source frame numbers never enter the tracking decision.
This follows one visible person by image continuity; it is not identity re-ID.
"""
from __future__ import annotations

import contextlib
import copy
import hashlib
import json
import math
from pathlib import Path
import re

import av
import cv2
import numpy as np

CONFIG_SCHEMA = 'motion-lab-image-person-tracker-v1'
CACHE_SCHEMA = 'motion-lab-image-person-tracking-cache-v1'
QUALITY_WHITE_FLASH = 1
QUALITY_DETECTOR_MISSING = 2
QUALITY_CROP_PADDING = 4
QUALITY_REACQUIRED = 8
QUALITY_RGB_INTERPOLATED = 16
QUALITY_REPAIR_UNAVAILABLE = 32
BODY = np.array([11,12,13,14,15,16,23,24,25,26,27,28,29,30,31,32])
ARRAY_FIELDS = {'rgb_uint8','image_joints_xy','confidence','valid_mask','frame_valid',
    'tracking_state','source_frame_indices','raw_pts','raw_pts_valid','time_base_num',
    'time_base_den','source_timestamps_us','crop_transform','native_size','quality_flags','bbox_xyxy'}


def make_tracking_config(*, crop_side=96, detector_max_side=1024, margin=.25,
                         center_alpha=.6, scale_alpha=.35, max_missing=3,
                         min_confidence=.5, min_visible_body_joints=8, white_max_gap=2):
    integers = [crop_side,detector_max_side,max_missing,min_visible_body_joints,white_max_gap]
    if (any(type(x) is not int for x in integers) or not 32<=crop_side<=256
            or not 256<=detector_max_side<=2048 or not 0<=max_missing<=30
            or not 4<=min_visible_body_joints<=16 or not 0<=white_max_gap<=2):
        raise ValueError('bounded integer tracking dimensions and missing policy required')
    for value in [margin,center_alpha,scale_alpha,min_confidence]:
        if type(value) not in (int,float) or not math.isfinite(value):
            raise ValueError('finite tracking thresholds required')
    if not .05<=margin<=1 or not 0<center_alpha<=1 or not 0<scale_alpha<=1 or not .1<=min_confidence<=.95:
        raise ValueError('invalid tracking threshold')
    return {'schema_version':CONFIG_SCHEMA,'crop_side':crop_side,'detector_max_side':detector_max_side,
        'margin':float(margin),'center_alpha':float(center_alpha),'scale_alpha':float(scale_alpha),
        'max_missing':max_missing,'min_confidence':float(min_confidence),
        'min_visible_body_joints':min_visible_body_joints,'white_max_gap':white_max_gap,
        'detector_mode':'IMAGE_CPU_num_poses2','landmark_features':'IMAGE_x_y_visibility_presence_ONLY',
        'crop_resize':'native_to_square_cv2_warpAffine_INTER_LINEAR_zero_padding',
        'coordinate_features':'crop_normalized_minus1_plus1_invalid_zero',
        'selection':'largest_visible_first_then_image_center_continuity_not_identity_reid',
        'white_predicate':{'mean_min':.98,'std_max':.03,'white_channel_min':250,'white_pixel_fraction_min':.99},
        'missing_policy':'zero_image_coordinates_confidence_masks_frame_valid_false',
        'white_repair':'RGB_only_bracketed_valid_neighbors_max2_missing_frames_pose_remains_missing',
        'world_3d_used':False,'estimated_z_used':False,'target_or_identity_input_used':False}


def _config(config):
    if config is None:return make_tracking_config()
    if not isinstance(config,dict):raise ValueError('tracking config must be a dict')
    keys=['crop_side','detector_max_side','margin','center_alpha','scale_alpha','max_missing',
          'min_confidence','min_visible_body_joints','white_max_gap']
    try:expected=make_tracking_config(**{k:config[k] for k in keys})
    except (KeyError,TypeError,ValueError) as exc:raise ValueError('invalid tracking config') from exc
    if config!=expected:raise ValueError('unsupported tracking config')
    return copy.deepcopy(expected)


def _hash(path):
    digest=hashlib.sha256()
    with Path(path).open('rb') as handle:
        for block in iter(lambda:handle.read(1024*1024),b''):digest.update(block)
    return digest.hexdigest()


def _json_hash(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(',',':')).encode()).hexdigest()


def _white(rgb,config):
    small=cv2.resize(rgb,(96,96),interpolation=cv2.INTER_AREA)
    values=small.astype(np.float64)/255.;p=config['white_predicate']
    return (values.mean()>=p['mean_min'] and values.std()<=p['std_max']
            and np.all(small>=p['white_channel_min'],axis=-1).mean()>=p['white_pixel_fraction_min'])


class PersonTracker:
    def __init__(self,detector,config=None):
        if not callable(detector):raise ValueError('RGB image detector callable required')
        self.detector=detector;self.config=_config(config)
        self.center=None;self.side=None;self.missing=0;self.ever_seen=False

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
                confidence=np.array([min(float(p.visibility or 0),float(p.presence or 0)) for p in points])
                valid=np.isfinite(xy).all(-1)&np.isfinite(confidence)&(confidence>=c['min_confidence'])
                valid &= (xy>=0).all(-1)&(xy<=1).all(-1)
                if valid[BODY].sum()<c['min_visible_body_joints']:continue
                native=xy*np.array([w,h]);lo=native[valid].min(0);hi=native[valid].max(0)
                if max(hi-lo)<12:continue
                center=(lo+hi)/2;side=float(max(hi-lo)*(1+2*c['margin']))
                candidates.append((center,side,native,confidence,valid,float(np.prod(hi-lo))))
        if candidates:
            if self.center is not None and self.missing<=c['max_missing']:
                chosen=min(candidates,key=lambda x:float(np.linalg.norm(x[0]-self.center))/max(self.side,1))
            else:chosen=max(candidates,key=lambda x:x[5])
            center,side,native,confidence,valid,_=chosen
            reacquired=self.ever_seen and self.missing>c['max_missing']
            if self.center is not None and not reacquired:
                center=c['center_alpha']*center+(1-c['center_alpha'])*self.center
                side=c['scale_alpha']*side+(1-c['scale_alpha'])*self.side
            # EMA lag must never cut currently confident wrists/ankles/head.
            required=float(np.abs(native[valid]-center).max())*2*(1+c['margin'])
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
        if not frame_valid or valid[BODY].sum()<c['min_visible_body_joints']:
            frame_valid=False;state=0;valid[:]=False
        crop_xy[~valid]=0;confidence=np.clip(confidence,0,1);confidence[~valid]=0
        return {'rgb_uint8':crop,'image_joints_xy':crop_xy.astype(np.float32),
            'confidence':confidence.astype(np.float32),'valid_mask':valid,'frame_valid':bool(frame_valid),
            'tracking_state':state,'crop_transform':transform,'native_size':np.array([w,h],np.int32),
            'quality_flags':int(flags),'bbox_xyxy':np.r_[lo,hi].astype(np.float32)}


def repair_white_flash_rgb(records,config=None):
    c=_config(config);result=copy.deepcopy(records);n=len(result);i=0
    while i<n:
        if not result[i]['quality_flags']&QUALITY_WHITE_FLASH:i+=1;continue
        start=i
        while i<n and result[i]['quality_flags']&QUALITY_WHITE_FLASH:i+=1
        stop=i;left=start-1;right=stop
        can=(stop-start<=c['white_max_gap'] and left>=0 and right<n
             and result[left]['frame_valid'] and result[right]['frame_valid'])
        for j in range(start,stop):
            if can:
                alpha=(j-left)/(right-left)
                pixels=(1-alpha)*records[left]['rgb_uint8'].astype(np.float64)+alpha*records[right]['rgb_uint8'].astype(np.float64)
                result[j]['rgb_uint8']=np.floor(pixels+.5).clip(0,255).astype(np.uint8)
                result[j]['quality_flags']|=QUALITY_RGB_INTERPOLATED
            else:result[j]['quality_flags']|=QUALITY_REPAIR_UNAVAILABLE
            # A repaired RGB image is not a new detection or a plausible pose.
            result[j]['frame_valid']=False;result[j]['tracking_state']=0
            result[j]['image_joints_xy'][:]=0;result[j]['confidence'][:]=0;result[j]['valid_mask'][:]=False
    return result


@contextlib.contextmanager
def _mediapipe_detector(model_path,config):
    import mediapipe as mp
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision
    options=vision.PoseLandmarkerOptions(base_options=mp_python.BaseOptions(model_asset_path=str(model_path),
        delegate=mp_python.BaseOptions.Delegate.CPU),running_mode=vision.RunningMode.IMAGE,
        num_poses=2,output_segmentation_masks=False)
    with vision.PoseLandmarker.create_from_options(options) as detector:
        def detect(rgb):
            h,w=rgb.shape[:2];ratio=min(1.,config['detector_max_side']/max(w,h))
            image=cv2.resize(rgb,(max(1,round(w*ratio)),max(1,round(h*ratio))),interpolation=cv2.INTER_AREA) if ratio<1 else rgb
            return detector.detect(mp.Image(image_format=mp.ImageFormat.SRGB,data=np.ascontiguousarray(image)))
        yield detect


def _write_cache(path,records,ids,pts,bases,source,model,config,source_hash,source_fps,injected):
    path=Path(path);path.mkdir(parents=True,exist_ok=False)
    records=repair_white_flash_rgb(records,config)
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
        'detector_asset_sha256':_hash(model),'detector_name':'MediaPipePoseLandmarkerFullIMAGE',
        'frontend_code_sha256':_hash(__file__),'config':copy.deepcopy(config),'config_sha256':_json_hash(config),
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
    """Decode once, retaining only the current segment's small crops/numeric data."""
    config=_config(config);source=Path(video_path).resolve(strict=True);model=Path(model_path).resolve(strict=True)
    if (not isinstance(segments,dict) or not 1<=len(segments)<=8
            or any(not isinstance(k,str) or re.fullmatch(r'[A-Za-z0-9_-]{1,64}',k) is None for k in segments)):
        raise ValueError('one to eight safe named contiguous source segments required')
    if source_fps is not None and (type(source_fps) not in (int,float) or not math.isfinite(source_fps) or not 0<source_fps<=240):
        raise ValueError('finite positive source_fps or original PTS clock required')
    selected={};ordered=[]
    for key,values in segments.items():
        ids=np.asarray(values)
        if (ids.ndim!=1 or ids.dtype.kind not in 'iu' or not 1<=len(ids)<=2048
                or ids[0]<0 or ids[-1]>1_000_000 or (np.diff(ids)!=1).any()):
            raise ValueError('one to2048 contiguous nonnegative native frame indices required')
        ids=list(map(int,ids));ordered.append((ids[0],key,ids))
        for i in ids:
            if i in selected:raise ValueError('tracking segments must not overlap')
            selected[i]=key
        if (Path(cache_root)/key).exists():raise FileExistsError('tracking cache already exists')
    ordered.sort();source_hash=_hash(source);result={};buffers={};trackers={}
    factory=detector_factory or _mediapipe_detector
    with factory(model,config) as detector,av.open(str(source)) as container:
        stream=container.streams.video[0];stream.codec_context.thread_count=2
        for index,frame in enumerate(container.decode(stream)):
            if index>max(selected):break
            if index not in selected:continue
            key=selected[index]
            if key not in trackers:
                trackers[key]=PersonTracker(detector,config);buffers[key]={'records':[],'ids':[],'pts':[],'bases':[]}
            b=buffers[key];b['records'].append(trackers[key].update(frame.to_ndarray(format='rgb24')))
            b['ids'].append(index);b['pts'].append(frame.pts)
            if frame.time_base is None:raise ValueError('original native frame time_base missing')
            b['bases'].append([frame.time_base.numerator,frame.time_base.denominator])
            if index==int(segments[key][-1]):
                manifest=_write_cache(Path(cache_root)/key,b['records'],b['ids'],b['pts'],b['bases'],
                    source,model,config,source_hash,source_fps,detector_factory is not None)
                result[key]=manifest
                if progress is not None:progress(key,str(manifest))
                del buffers[key],trackers[key]
    if set(result)!=set(segments):raise ValueError('requested tracking source frame missing from actual video tail')
    if _hash(source)!=source_hash:raise ValueError('source video changed during tracking')
    return result


def track_video_segment(video_path,source_frame_indices,cache_dir,*,model_path,source_fps=None,
                        config=None,detector_factory=None):
    directory=Path(cache_dir)
    return track_video_segments(video_path,{directory.name:source_frame_indices},directory.parent,
        model_path=model_path,source_fps=source_fps,config=config,detector_factory=detector_factory)[directory.name]


def load_tracking_cache(manifest_path,*,allow_test_detector=False,verify_assets=True):
    path=Path(manifest_path);wire=json.loads(path.read_text())
    if not isinstance(wire,dict) or wire.get('schema_version')!=CACHE_SCHEMA or wire.get('arrays_path')!='arrays.npz':
        raise ValueError('unsupported image tracking cache manifest')
    config=_config(wire.get('config'))
    if wire.get('config_sha256')!=_json_hash(config) or wire.get('frontend_code_sha256')!=_hash(__file__):
        raise ValueError('tracking config or frontend code hash mismatch')
    if wire.get('test_detector_injected') and not allow_test_detector:raise ValueError('test detector cache cannot train a real model')
    if _hash(path.parent/'arrays.npz')!=wire.get('arrays_sha256'):raise ValueError('tracking arrays hash mismatch')
    if verify_assets:
        for name,field in [('source_video','source_video_sha256'),('detector_model_path','detector_asset_sha256')]:
            if _hash(wire[name])!=wire.get(field):raise ValueError('original tracking asset hash mismatch')
    with np.load(path.parent/'arrays.npz',allow_pickle=False) as archive:
        if set(archive.files)!=ARRAY_FIELDS:raise ValueError('tracking cache contains unsupported or leaking arrays')
        arrays={k:archive[k] for k in archive.files}
    n=wire.get('selected_frame_count');side=config['crop_side']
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
