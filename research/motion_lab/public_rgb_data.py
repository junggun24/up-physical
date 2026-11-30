"""HUM4D real-image/source-label subsets with explicit partial alignment scope.

No pickle is executed: object NPY imgname strings are inspected as pickle
opcodes, not deserialized. Numeric joints24 are read with allow_pickle=False.
Published SMPL-retargeted joint labels need no SMPL model or model weights.
Filename correspondence verifies publication pairing, not optical accuracy,
MoCap-to-camera extrinsics or independently observed event synchronization.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
from pathlib import Path
import pickletools
import re
import zipfile

import numpy as np
import torch
from torch.utils.data import Dataset

from .capture_manifest import load_manifest, _asset_path, _hash_file
from .rgb_dataset import temporal_window_indices
from .structured_fit import publish_json

SCHEMA = 'motion-lab-hum4d-subset-v1'
JOINT_DEFINITION = 'hum4d-smpl24-midpoint-body-v1'
NAME = re.compile(r'^\d{8}_\d{6}_Color_(\d{13})\.png$')
MAX_NPZ_BYTES = 128*1024*1024


def extract_published_imgnames(path):
    """Extract supported literal image paths without unpickling object arrays.

    This is deliberately a narrow reader for the publisher's literal Unicode
    path array, not a general object-array loader. Repeated/reference-only names
    or arbitrary Python objects are not supported. No GLOBAL/REDUCE executes.
    """
    with zipfile.ZipFile(path) as archive:
        info = archive.getinfo('imgname.npy')
        if info.file_size > 2*1024*1024:
            raise ValueError('published image-name array exceeds local bound')
        handle = io.BytesIO(archive.read(info))
        version = np.lib.format.read_magic(handle)
        shape, fortran, dtype = np.lib.format._read_array_header(handle, version)
        if len(shape) != 1 or not 1 <= shape[0] <= 6000 or fortran or dtype.kind != 'O':
            raise ValueError('only bounded one-dimensional publisher object names are supported')
        names=[]
        for opcode, value, _ in pickletools.genops(handle.read()):
            if opcode.name in ('BINUNICODE','SHORT_BINUNICODE','UNICODE') and isinstance(value,str):
                if '/color/' in value and NAME.fullmatch(Path(value).name):
                    if '\x00' in value or '\\' in value:
                        raise ValueError('invalid published image path')
                    names.append(value)
        if len(names) != shape[0] or len(set(names)) != len(names):
            raise ValueError('literal image name count disagrees with source array')
        return names


def map_smpl24_midpoints(joints):
    joints=np.asarray(joints)
    if (joints.ndim != 3 or joints.shape[1:] != (24,3) or not 1 <= len(joints) <= 6000
            or joints.dtype.kind not in 'fiu' or not np.isfinite(joints).all()):
        raise ValueError('finite source joints24[T,24,3] required')
    points=np.zeros((len(joints),17,3),np.float64)
    mapping={1:2,2:5,3:8,4:1,5:4,6:7,9:12,10:15,
             11:16,12:18,13:20,14:17,15:19,16:21}
    for target,source in mapping.items():points[:,target]=joints[:,source]
    points[:,0]=(points[:,1]+points[:,4])/2
    points[:,8]=(points[:,11]+points[:,14])/2
    points[:,7]=(points[:,0]+points[:,8])/2
    mask=np.ones((len(points),17),bool);mask[:,9:11]=False
    return points,mask


def _source(path):
    if not path.is_file() or not 0 < path.stat().st_size <= MAX_NPZ_BYTES:
        raise ValueError('source NPZ missing or outside local bound')
    with zipfile.ZipFile(path) as archive:
        if archive.getinfo('joints24.npy').file_size > 8*1024*1024:
            raise ValueError('numeric joint array exceeds local bound')
        if archive.getinfo('fps.npy').file_size > 4096:
            raise ValueError('publisher fps scalar exceeds decompressed size bound')
    with np.load(path,allow_pickle=False) as data:
        joints=data['joints24'];fps=data['fps']
        if fps.shape != () or fps.dtype.kind not in 'iu' or not 1 <= int(fps) <= 240:
            raise ValueError('publisher fps must be a positive native scalar')
        points,mask=map_smpl24_midpoints(joints)
    names=extract_published_imgnames(path)
    if len(names) != len(points):raise ValueError('source image names and numeric 3D counts differ')
    return points,mask,names,int(fps)


def _check_id(value):
    return isinstance(value,str) and bool(value) and value == value.strip()


def _prepare(manifest_path):
    path=Path(manifest_path).resolve(strict=True);manifest_digest=_hash_file(path)
    wire=load_manifest(path);base=path.parent;snapshot={path:manifest_digest}
    if (not isinstance(wire,dict) or wire.get('schema_version') != SCHEMA
            or wire.get('dataset') != 'HUM4D' or wire.get('license_id') != 'CC-BY-4.0'
            or wire.get('source_url') != 'https://parkyeeun23.github.io/HUM4D/'):
        raise ValueError('explicit HUM4D CC-BY-4.0 source manifest required')
    clips=wire.get('clips')
    if not isinstance(clips,list) or not 1 <= len(clips) <= 100:
        raise ValueError('bounded nonempty source clip list required')
    groups={};prepared=[];seen=set()
    for clip in clips:
        for key in ('capture_id','subject_group_id'):
            if not _check_id(clip.get(key)):raise ValueError('declared capture/person IDs required')
        if clip['capture_id'] in seen:raise ValueError('duplicate original capture')
        seen.add(clip['capture_id'])
        split=clip.get('split')
        if split not in ('train','validation','test'):raise ValueError('explicit split required')
        if clip.get('label_origin') != 'publisher_smpl_retargeted_mocap':
            raise ValueError('do not relabel publisher fits as independent optical joints')
        pose=_asset_path(base,clip['pose_path'])
        if not pose.is_file() or not 0 < pose.stat().st_size <= MAX_NPZ_BYTES:
            raise ValueError('source NPZ missing or outside local bound')
        if _hash_file(pose) != clip['pose_sha256']:raise ValueError('numeric source bytes changed')
        snapshot[pose]=clip['pose_sha256']
        points,mask,names,fps=_source(pose)
        for token in [('person',clip['subject_group_id']),('capture',clip['capture_id']),('pose',clip['pose_sha256'])]:
            prior=groups.setdefault(token,split)
            if prior != split:raise ValueError('original person/capture/source leaks across splits')
        frames=clip.get('frames')
        if not isinstance(frames,list) or not 2 <= len(frames) <= 6000:
            raise ValueError('at least two paired image records required')
        previous_index=previous_time=None;images=[];indices=[];times=[];hashes=[clip['pose_sha256']]
        for frame in frames:
            index=frame.get('label_index')
            if type(index) is not int or not 0 <= index < len(points):raise ValueError('source label index outside array')
            source_name=Path(names[index]).name
            timestamp=int(NAME.fullmatch(source_name).group(1))*1000
            if (frame.get('published_basename') != source_name or type(frame.get('timestamp_us')) is not int
                    or frame['timestamp_us'] != timestamp):
                raise ValueError('published image name/clock pairing disagrees with source NPZ')
            image=_asset_path(base,frame['path'])
            if image.name != source_name or not image.is_file() or image.stat().st_size > 5*1024*1024:
                raise ValueError('actual image path must retain exact published basename')
            if _hash_file(image) != frame['sha256']:raise ValueError('paired RGB bytes changed')
            snapshot[image]=frame['sha256']
            prior=groups.setdefault(('rgb',frame['sha256']),split)
            if prior != split:raise ValueError('same original RGB leaks across splits')
            if previous_index is not None and (index <= previous_index or timestamp <= previous_time):
                raise ValueError('source indices and original image clocks must strictly increase')
            previous_index,previous_time=index,timestamp
            images.append(image);indices.append(index);times.append(timestamp);hashes.append(frame['sha256'])
        selected=points[indices];selected_mask=mask[indices]
        relative=selected-selected[:,:1]
        dt=np.diff(np.asarray(times,np.float64))/1e6
        core=[j for j in range(1,17) if j not in (9,10)]
        velocity=np.diff(relative[:,core],axis=0)/dt[:,None,None]
        audit={'capture_id':clip['capture_id'],'subject_group_id':clip['subject_group_id'],
               'published_temporal_pair_passed':True,'published_dataset_training_ready':True,
               'paired_gate_passed':False,'measured_training_ready':False,'synthetic_fixture':False,
               'geometric_alignment_verified':False,'absolute_3d_accuracy_verified':False,
               'independent_2d_verified':False,'camera_extrinsics_available':False,
               'label_origin':clip['label_origin'],'frames':len(images),'publisher_fps':fps,
               'dataset':'HUM4D','source_url':wire['source_url'],'license_id':wire['license_id'],
               'license_url':'https://creativecommons.org/licenses/by/4.0/',
               'attribution':wire.get('attribution','Park, Naduthodi, Kumar. HUM4D, CVPR 2026 4D World Models Workshop.'),
               'source_manifest_sha256':manifest_digest,'adapter_sha256':_hash_file(Path(__file__)),
               'units_assumption':'publisher SMPL metre convention; not independent metric calibration',
               'axes_assumption':'publisher SMPL Y-up; world-to-camera registration unverified',
               'subject_id_scope':'publisher role labels; identity consistency not independently verified',
               'original_camera_id':clip.get('original_camera_id','unknown'),
               'first_original_image_timestamp_us':times[0],'last_original_image_timestamp_us':times[-1],
               'root_relative_velocity_rms_m_per_s':float(np.sqrt(np.mean(velocity**2))),
               'scope':'Exact publisher imgname/index/hash correspondence only; no camera/reprojection or independent synchronization proof.'}
        prepared.append({'clip':clip,'images':images,'points':selected,'mask':selected_mask,
                         'indices':indices,'times':np.array(times,np.int64),'raw_hashes':hashes,'audit':audit,
                         'asset_snapshot':snapshot})
    _verify_snapshot(snapshot)
    return prepared


def _verify_snapshot(snapshot):
    for path,digest in snapshot.items():
        if not path.is_file() or _hash_file(path) != digest:
            raise ValueError('public source changed during dataset preparation')


def audit_public_subset(manifest_path):
    prepared=_prepare(manifest_path)
    return {'schema_version':'motion-lab-hum4d-subset-audit-v1','dataset':'HUM4D',
            'source_url':'https://parkyeeun23.github.io/HUM4D/','license_id':'CC-BY-4.0',
            'joint_definition':JOINT_DEFINITION,'clips':[item['audit'] for item in prepared],
            'geometric_alignment_verified':False,'paired_gate_passed':False,
            'source_manifest_sha256':_hash_file(Path(manifest_path)),
            'adapter_sha256':_hash_file(Path(__file__))}


class PublicRGBDataset(Dataset):
    """Real RGB/publisher3D reconstruction diagnostic, explicitly NOT full gate.

    Source array paths establish the publisher's frame correspondence. This
    mode cannot replace a calibrated independent measured-data evaluation.
    """
    def __init__(self,manifest_path,*,split='train',window_size=5,stride=1,image_size=(64,64),
                 allow_temporal_only=False,max_gap_us=100000):
        if allow_temporal_only is not True:raise ValueError('partial geometric-unverified dataset requires explicit opt-in')
        if split not in ('train','validation','test'):raise ValueError('invalid split')
        if (not isinstance(image_size,(tuple,list)) or len(image_size)!=2
                or any(type(x) is not int or not 8 <= x <= 256 for x in image_size)):
            raise ValueError('small pilot image_size must be [width,height] in 8..256')
        import cv2
        prepared=_prepare(manifest_path);self.clips=[];self.windows=[];self.audits=[]
        for item in prepared:
            if item['clip']['split'] != split:continue
            if sum(len(c['images']) for c in self.clips)+len(item['images'])>1200:
                raise ValueError('pilot RGB cache exceeds 1200-frame bound')
            resized=[]
            for path in item['images']:
                rgb=cv2.imread(str(path),cv2.IMREAD_COLOR)
                if rgb is None or rgb.shape[0]*rgb.shape[1] > 16777216:raise ValueError('invalid bounded RGB image')
                resized.append(cv2.cvtColor(cv2.resize(rgb,tuple(image_size),interpolation=cv2.INTER_AREA),cv2.COLOR_BGR2RGB))
            item['rgb']=np.stack(resized)
            index=len(self.clips);self.clips.append(item);self.audits.append(item['audit'])
            windows=temporal_window_indices(item['times'],item['mask'][:,0],window_size,stride,max_gap_us)
            self.windows.extend((index,start,end) for start,end in windows
                                if np.all(np.diff(item['indices'][start:end])==1))
        if not self.windows:raise ValueError('no source-contiguous valid windows in requested split')
        _verify_snapshot(prepared[0]['asset_snapshot'])

    def __len__(self):return len(self.windows)

    def __getitem__(self,index):
        clip,start,end=self.windows[index];item=self.clips[clip];span=slice(start,end)
        points=item['points'][span];mask=item['mask'][span].copy()
        relative=points-points[:,:1];relative[~mask]=0
        return {'rgb':torch.tensor(item['rgb'][span].transpose(0,3,1,2),dtype=torch.float32)/255.,
                'joints_3d_world':torch.tensor(points,dtype=torch.float32),
                'joints_3d_root_relative':torch.tensor(relative,dtype=torch.float32),
                'valid_mask':torch.tensor(mask),'supervision_mask':torch.tensor(mask),
                'root_relative_mask':torch.tensor(mask),'video_timestamps_us':torch.tensor(item['times'][span]),
                'capture_id':item['clip']['capture_id'],'subject_group_id':item['clip']['subject_group_id'],
                'split':item['clip']['split'],'joint_definition':JOINT_DEFINITION,
                'synthetic_fixture':False,'measured_training_ready':False,'published_dataset_training_ready':True,
                'raw_source_hashes_json':json.dumps(item['raw_hashes']),
                'alignment_scope':'publisher_filename_correspondence_geometry_unverified'}


def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('manifest');parser.add_argument('--output',required=True)
    args=parser.parse_args(argv);report=audit_public_subset(args.manifest);publish_json(report,args.output)
    print(json.dumps(report,indent=2))


if __name__=='__main__':main()
