"""RGB-only input recovery experiments; old dataset, model and trainer unchanged.

A fixed image-only ROI is cropped from native RGB BEFORE resizing. It is a
capture-specific experiment, not a detector or automatic person tracker. The
bound inference loader checks checkpoint/preprocessing hashes and native shape
so this checkpoint cannot silently consume the former whole-frame 96px input.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path

import av
import cv2
import numpy as np
import torch
from torch.utils.data import Dataset

from .mpi_inf_3dhp import digest
from .rgb_training import load_rgb_checkpoint

PREPROCESS_SCHEMA='motion-lab-fixed-native-rgb-roi-v1'
BUNDLE_SCHEMA='motion-lab-rgb-recovery-bundle-v1'


def make_preprocessing(*,native_size=(2048,2048),roi_xyxy=(750,750,1750,1750),
                       image_size=(96,96),window_size=5):
    values=tuple(native_size)+tuple(roi_xyxy)+tuple(image_size)+(window_size,)
    if any(type(x) is not int for x in values):raise ValueError('integer image sizes, fixed ROI and window required')
    if (len(native_size)!=2 or len(roi_xyxy)!=4 or len(image_size)!=2
            or any(not 16<=n<=4096 for n in native_size)
            or any(not 16<=n<=256 for n in image_size) or not 1<=window_size<=25):
        raise ValueError('bounded native/output image sizes and temporal window required')
    x0,y0,x1,y1=roi_xyxy;w,h=native_size
    if not 0<=x0<x1<=w or not 0<=y0<y1<=h:raise ValueError('fixed ROI outside native RGB image')
    return {'schema_version':PREPROCESS_SCHEMA,'native_size':list(native_size),
        'roi_xyxy':list(roi_xyxy),'image_size':list(image_size),'window_size':window_size,
        'color':'RGB','input_dtype':'uint8','resize':'opencv_INTER_AREA_crop_native_before_resize',
        'roi_selection':'single_fixed_rectangle_from_raw_RGB_visual_observation_no_pose_labels',
        'scope':'capture_specific_reproduction_not_automatic_person_tracking',
        'target_input_used':False,'frame_index_input_used':False}


def _validated_preprocessing(config):
    if not isinstance(config,dict):raise ValueError('explicit preprocessing manifest required')
    expected=make_preprocessing(native_size=tuple(config.get('native_size',())),
        roi_xyxy=tuple(config.get('roi_xyxy',())),image_size=tuple(config.get('image_size',())),
        window_size=config.get('window_size'))
    if config!=expected:raise ValueError('unsupported preprocessing contract')
    return expected


def crop_native_rgb(rgb,config):
    c=_validated_preprocessing(config);w,h=c['native_size']
    if not isinstance(rgb,np.ndarray) or rgb.shape!=(h,w,3) or rgb.dtype!=np.uint8:
        raise ValueError('native-sized uint8 RGB required before fixed ROI crop')
    x0,y0,x1,y1=c['roi_xyxy']
    return cv2.resize(rgb[y0:y1,x0:x1],tuple(c['image_size']),interpolation=cv2.INTER_AREA)


class FixedROIDataset(Dataset):
    """Replace only RGB; preserve source labels, clocks, masks and window IDs."""
    def __init__(self,base,video_path,preprocessing):
        c=_validated_preprocessing(preprocessing);video=Path(video_path).resolve(strict=True)
        if not hasattr(base,'hashes') or base.hashes.get(str(video))!=digest(video):
            raise ValueError('native RGB source hash differs from audited dataset')
        if not hasattr(base,'source_ids') or not hasattr(base,'windows') or not len(base):
            raise ValueError('audited source-frame/window dataset required')
        ids=base.source_ids.tolist()
        if ids!=sorted(set(ids)) or ids[0]<0 or ids[-1]>=1000 or len(ids)>480:
            raise ValueError('bounded increasing source frame IDs required')
        if any(end-start!=c['window_size'] for start,end in base.windows):
            raise ValueError('preprocessing temporal window disagrees with base dataset')
        self.base=base;self.preprocessing=c;self.windows=list(base.windows)
        selected=set(ids);images=[];decoded_ids=[];original_hash=digest(video)
        with av.open(str(video)) as container:
            stream=container.streams.video[0]
            if [stream.width,stream.height]!=c['native_size']:raise ValueError('native video size differs from preprocessing contract')
            for index,frame in enumerate(container.decode(stream)):
                if index in selected:
                    images.append(crop_native_rgb(frame.to_ndarray(format='rgb24'),c))
                    decoded_ids.append(index)
                if index>=ids[-1]:break
        if decoded_ids!=ids or digest(video)!=original_hash:raise ValueError('native source changed or requested RGB frame missing')
        self.rgb=torch.from_numpy(np.stack(images)).permute(0,3,1,2).float()/255.
        self.audits=copy.deepcopy(base.audits)
        for audit in self.audits:
            audit['recovery_preprocessing']=copy.deepcopy(c)
            audit['original_rgb_source_sha256']=original_hash
            audit['labels_clocks_windows_changed']=False
        # Recompute one-variable equality from every actual window before training.
        fields={'source_frame_indices_unchanged':'source_frame_indices',
            'targets_unchanged':'joints_3d_root_relative','timestamps_unchanged':'video_timestamps_us',
            'masks_unchanged':'root_relative_mask','raw_pts_unchanged':'decoded_pts'}
        checks={name:True for name in fields};checks['source_hashes_unchanged']=True
        for i in range(len(base)):
            before,after=base[i],self[i]
            for name,key in fields.items():checks[name]&=torch.equal(before[key],after[key])
            checks['source_hashes_unchanged']&=before['raw_source_hashes_json']==after['raw_source_hashes_json']
        if not all(checks.values()):raise ValueError('ROI wrapper changed source labels, clocks, IDs or hashes')
        self.identity_checks={**checks,'windows_unchanged':self.windows==base.windows,
            'original_rgb_sha256':original_hash,'native_frames_cached':False,
            'resized_rgb_cache_shape':list(self.rgb.shape)}

    def __len__(self):return len(self.base)

    def __getitem__(self,index):
        item=dict(self.base[index]);start,end=self.windows[index]
        item['rgb']=self.rgb[start:end].clone()
        return item


def write_recovery_bundle(run_dir,preprocessing):
    """Bind an existing own checkpoint to immutable RGB preprocessing, no overwrite."""
    root=Path(run_dir);c=_validated_preprocessing(preprocessing)
    if not (root/'checkpoint.pt').is_file():raise ValueError('trained own checkpoint required')
    prep=root/'preprocessing.json';bundle=root/'recovery-bundle.json'
    if prep.exists() or bundle.exists():raise FileExistsError('recovery bundle already exists')
    prep.write_text(json.dumps(c,indent=2,sort_keys=True)+'\n')
    value={'schema_version':BUNDLE_SCHEMA,'checkpoint_file':'checkpoint.pt',
        'checkpoint_sha256':digest(root/'checkpoint.pt'),'preprocessing_file':'preprocessing.json',
        'preprocessing_sha256':digest(prep),'preprocessing_code_sha256':digest(__file__),
        'model_family':'motion-lab-tiny-rgb-fk-v1','inference_entrypoint':'load_recovery_bundle.predict_native_rgb',
        'scope':'training_reproduction_only_no_held_out_accuracy','commercial_use_allowed':False}
    bundle.write_text(json.dumps(value,indent=2,sort_keys=True)+'\n')
    return value


class _BoundPredictor:
    def __init__(self,model,offsets,preprocessing):
        self._model=model;self._offsets=offsets;self._preprocessing=copy.deepcopy(preprocessing)

    @property
    def preprocessing(self):return copy.deepcopy(self._preprocessing)

    def predict_native_rgb(self,frames):
        c=self._preprocessing;w,h=c['native_size']
        if (not isinstance(frames,np.ndarray) or frames.dtype!=np.uint8
                or frames.shape!=(c['window_size'],h,w,3)):
            raise ValueError('exact native uint8 RGB temporal window required by bound checkpoint')
        small=np.stack([crop_native_rgb(frame,c) for frame in frames])
        rgb=torch.from_numpy(small).permute(0,3,1,2).float().unsqueeze(0)/255.
        with torch.no_grad():return self._model(rgb.to(self._offsets.device),self._offsets)[0].detach().cpu()


def load_recovery_bundle(run_dir,*,device='cpu'):
    root=Path(run_dir);wire=json.loads((root/'recovery-bundle.json').read_text())
    if (wire.get('schema_version')!=BUNDLE_SCHEMA or wire.get('checkpoint_file')!='checkpoint.pt'
            or wire.get('preprocessing_file')!='preprocessing.json'
            or wire.get('model_family')!='motion-lab-tiny-rgb-fk-v1'):
        raise ValueError('unsupported recovery checkpoint bundle')
    if digest(root/'checkpoint.pt')!=wire.get('checkpoint_sha256'):raise ValueError('checkpoint hash mismatch')
    if digest(root/'preprocessing.json')!=wire.get('preprocessing_sha256'):raise ValueError('preprocessing hash mismatch')
    if digest(__file__)!=wire.get('preprocessing_code_sha256'):raise ValueError('preprocessing code hash mismatch; use frozen source snapshot')
    config=_validated_preprocessing(json.loads((root/'preprocessing.json').read_text()))
    model,offsets,_=load_rgb_checkpoint(root/'checkpoint.pt',device=device)
    return _BoundPredictor(model,offsets,config)
