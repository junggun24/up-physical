"""Local Thermal-IM RGB with explicitly estimated, camera-frame 3D labels.

Publisher 2D is a pinhole projection of publisher 3D, not independent ground
truth. This adapter never promotes that consistency to the manual paired gate.
No network, teacher model, SMPL asset, pickle or camera fitting is used.
"""
from __future__ import annotations

import argparse
import csv
import io
import json
from pathlib import Path
import re
import zipfile

import av
import numpy as np
import torch
from torch.utils.data import Dataset

from .capture_manifest import _asset_path, _hash_file, load_manifest
from .rgb_dataset import resize_intrinsics, temporal_window_indices
from .structured_fit import publish_json

SCHEMA = 'motion-lab-thermal-im-subset-v1'
UNITS_STATUS = 'source_unit_assumed_meter_not_publisher_declared'
JOINT_DEFINITION = 'thermal-im-body25-midpoints-rh-yup-v1'
MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
MAX_FRAMES = 2000


def project_camera_points(points, K, distortion=None):
    """Positive-depth pinhole or supplied OpenCV k1,k2,p1,p2,k3 distortion."""
    points, K = np.asarray(points), np.asarray(K)
    if (points.shape[-1:] != (3,) or not np.isfinite(points).all()
            or np.any(points[...,2] <= 0) or K.shape != (3,3) or not np.isfinite(K).all()
            or K[0,0] <= 0 or K[1,1] <= 0 or not np.allclose(K[2],[0,0,1])):
        raise ValueError('finite positive-depth camera points and valid intrinsics required')
    xy = points[...,:2] / points[...,2:]
    if distortion is not None:
        d = np.asarray(distortion)
        if d.shape != (5,) or not np.isfinite(d).all():
            raise ValueError('finite OpenCV five-coefficient distortion required')
        x,y = np.moveaxis(xy,-1,0); r = x*x+y*y; k1,k2,p1,p2,k3 = d
        radial = 1+k1*r+k2*r*r+k3*r*r*r
        xy = np.stack([x*radial+2*p1*x*y+p2*(r+2*x*x),
                       y*radial+p1*(r+2*y*y)+2*p2*x*y],axis=-1)
    return xy @ K[:2,:2].T + K[:2,2]


def map_body25(points):
    """Midpoint body with explicit proper camera-to-Y-up rotation, no reflection."""
    points = np.asarray(points)
    if points.ndim != 3 or points.shape[1:] != (25,3) or not np.isfinite(points).all():
        raise ValueError('finite BODY25[T,25,3] required')
    body = np.zeros((len(points),17,3),np.float64)
    for target,source in {1:9,2:10,3:11,4:12,5:13,6:14,
                          11:5,12:6,13:7,14:2,15:3,16:4}.items():
        body[:,target] = points[:,source]
    body[:,0] = (body[:,1]+body[:,4])/2
    body[:,8] = (body[:,11]+body[:,14])/2
    body[:,7] = (body[:,0]+body[:,8])/2
    body[:,9] = points[:,1]; body[:,10] = points[:,0]
    body *= [1.,-1.,-1.]
    mask = np.ones((len(points),17),bool); mask[:,9:11] = False
    return body,mask


def _numeric_npz(payload, max_bytes=2*1024*1024):
    if not 0 < len(payload) <= max_bytes:
        raise ValueError('bounded numeric NPZ required')
    with zipfile.ZipFile(io.BytesIO(payload)) as z:
        if sum(n.file_size for n in z.infolist()) > max_bytes:
            raise ValueError('decompressed numeric NPZ exceeds bound')
    with np.load(io.BytesIO(payload),allow_pickle=False) as z:
        result = {key: z[key] for key in z.files}
    if any(x.dtype.kind not in 'fiu' or not np.isfinite(x).all() for x in result.values()):
        raise ValueError('finite numeric source arrays required')
    return result


class ThermalIMDataset(Dataset):
    """One original capture, train-only reproduction; original decoded PTS retained.

    Assumed metric scale is explicit because publisher docs omit the unit. The
    trainer's internal `_m` fields therefore carry this assumption and cannot
    establish measured millimetre accuracy. Source estimates are silver labels.
    """
    def __init__(self, manifest_path, *, allow_estimated_labels=False,
                 allow_synthetic_fixture=False, image_size=(96,96), window_size=5,
                 stride=1, max_rgb_bytes=256*1024*1024):
        if allow_estimated_labels is not True:
            raise ValueError('estimated source labels require explicit opt-in')
        path = Path(manifest_path).resolve(strict=True); wire = load_manifest(path)
        if (wire.get('schema_version') != SCHEMA or wire.get('dataset') != 'Thermal-IM'
                or wire.get('source_url') != 'https://github.com/ZitianTang/Thermal-IM'
                or wire.get('license_id') != 'BSD-3-Clause' or wire.get('units_status') != UNITS_STATUS):
            raise ValueError('explicit Thermal-IM provenance and unconfirmed scale assumption required')
        synthetic = wire.get('synthetic_fixture')
        if type(synthetic) is not bool or (synthetic and allow_synthetic_fixture is not True):
            raise ValueError('authored fixture requires explicit opt-in')
        if not isinstance(wire.get('clip_id'),str) or not re.fullmatch(r'\d{8}_\d+_split\d+',wire['clip_id']):
            raise ValueError('original publisher clip ID required')
        if type(max_rgb_bytes) is not int or not 1 <= max_rgb_bytes <= 1024**3:
            raise ValueError('bounded eager RGB memory required')
        resize_intrinsics(np.eye(3),(1,1),image_size)
        if window_size*image_size[0]*image_size[1]*3*4 > max_rgb_bytes:
            raise ValueError('RGB window exceeds memory bound')
        assets = wire.get('assets'); required = {'archive','intrinsics','meta','license','readme'}
        if not isinstance(assets,dict) or set(assets) != required:
            raise ValueError('archive/calibration/meta/license/README source snapshots required')
        snapshots = {path:_hash_file(path)}; files = {}
        for name,asset in assets.items():
            if not isinstance(asset,dict) or set(asset) != {'path','sha256'}:
                raise ValueError('source asset path and hash required')
            asset_path = _asset_path(path.parent,asset['path'])
            if not asset_path.is_file() or not 0 < asset_path.stat().st_size <= MAX_ARCHIVE_BYTES:
                raise ValueError('source asset missing or outside size bound')
            if _hash_file(asset_path) != asset['sha256']:
                raise ValueError('source snapshot hash changed')
            snapshots[asset_path] = asset['sha256']; files[name] = asset_path
        if not synthetic:
            readme = files['readme'].read_text()
            if 'Thermal-IM Dataset is released under' not in readme or 'BSD-3-Clause' not in readme:
                raise ValueError('publisher dataset license declaration missing')
            if 'Redistribution and use in source and binary forms' not in files['license'].read_text():
                raise ValueError('dataset BSD notice snapshot missing')
        with files['meta'].open(encoding='utf-8-sig',newline='') as handle:
            rows = list(csv.DictReader(handle))
        matches = [row for row in rows if row.get('file_name') == wire['clip_id']]
        if len(matches) != 1 or matches[0].get('split') != 'train' or not matches[0].get('actor'):
            raise ValueError('one publisher training clip/person metadata row required')
        self.meta = matches[0]; self.manifest = wire
        clip = wire['clip_id']; prefix = clip+'/'
        with zipfile.ZipFile(files['archive']) as archive:
            if len(archive.infolist()) > 10000 or len(set(archive.namelist())) != len(archive.namelist()):
                raise ValueError('bounded unique archive members required')
            for name,limit in [('info.npz',2*1024*1024),('RGBT_RGB.mp4',MAX_ARCHIVE_BYTES)]:
                if archive.getinfo(prefix+name).file_size > limit:
                    raise ValueError('selected archive member exceeds bound')
            arrays = _numeric_npz(archive.read(prefix+'info.npz'))
            video = archive.read(prefix+'RGBT_RGB.mp4')
        points,xy = arrays.get('pose_3d'),arrays.get('pose_2d')
        if (points is None or points.ndim != 3 or points.shape[1:] != (25,3)
                or not 2 <= len(points) <= MAX_FRAMES or xy is None or xy.shape != points.shape[:2]+(2,)):
            raise ValueError('matching bounded BODY25 3D/2D frames required')
        for camera in ('RGBT','RGBD'):
            R,T = arrays.get(camera+'_R'),arrays.get(camera+'_T')
            if (R is None or R.shape != (3,3) or T is None or T.shape != (3,1)
                    or not np.allclose(R@R.T,np.eye(3),atol=1e-5)
                    or not np.isclose(np.linalg.det(R),1.,atol=1e-5)):
                raise ValueError('finite proper original camera extrinsics required')
        intri = _numeric_npz(files['intrinsics'].read_bytes())
        K,D = intri.get('RGBT_K'),intri.get('RGBT_distortion')
        if D is None or D.shape != (5,):
            raise ValueError('original RGB-T distortion coefficients required')
        projected = project_camera_points(points,K)
        distorted = project_camera_points(points,K,D)
        errors = np.linalg.norm(projected-xy,axis=-1)
        # Publisher 2D is exactly the source pinhole projection; distortion is
        # separately reported, never fitted to manufacture agreement.
        if errors.max() > 1e-5:
            raise ValueError('original publisher pinhole projection inconsistent')
        start,stop = wire.get('start_frame'),wire.get('stop_frame')
        if type(start) is not int or type(stop) is not int or not 0 <= start < stop <= len(points):
            raise ValueError('explicit valid source frame interval required')
        self.rgb=[]; decoded=[]; total=0; source_size=None
        with av.open(io.BytesIO(video)) as container:
            stream=container.streams.video[0]
            if stream.average_rate != 15 or stream.width > 4096 or stream.height > 4096:
                raise ValueError('documented 15fps bounded RGB-T video required')
            source_size=(stream.width,stream.height)
            if not synthetic and source_size != (1920,1080):
                raise ValueError('publisher RGB-T RGB dimensions changed')
            for index,frame in enumerate(container.decode(video=0)):
                if index >= MAX_FRAMES or frame.pts is None or frame.time_base is None:
                    raise ValueError('bounded original decoded video PTS required')
                timestamp=int(round(frame.pts*frame.time_base*1000000))
                decoded.append({'index':index,'pts':frame.pts,
                                'time_base':[frame.time_base.numerator,frame.time_base.denominator],
                                'timestamp_us':timestamp})
                if start <= index < stop:
                    small=frame.reformat(width=image_size[0],height=image_size[1],format='rgb24').to_ndarray()
                    total+=small.nbytes
                    if total > max_rgb_bytes: raise ValueError('RGB cache exceeds memory bound')
                    self.rgb.append(np.array(small,copy=True))
        if len(decoded) != len(points):
            raise ValueError('decoded RGB count and current-frame label count differ')
        all_times=np.asarray([f['timestamp_us'] for f in decoded],np.int64)
        expected=np.rint(np.arange(len(points))*1000000/15).astype(np.int64)
        if not np.array_equal(all_times,expected):
            raise ValueError('original 15fps frame/label clock is not documented zero-based sequence')
        body,mask=map_body25(points[start:stop]); body-=body[:,:1]
        self.points=torch.from_numpy(body.astype(np.float32));self.mask=torch.from_numpy(mask)
        self.times=all_times[start:stop]
        self.windows=temporal_window_indices(self.times,np.ones(len(self.times),bool),window_size,stride,66668)
        if not self.windows or len(self.windows)>2048:
            raise ValueError('bounded nonempty temporal windows required')
        self.raw_camera_points=points; self.source_xy=xy;self.source_K=K;self.source_distortion=D
        self.decoded_frames=decoded;self.raw_source_hashes=sorted(set(snapshots.values()))
        for source,sha in snapshots.items():
            if _hash_file(source)!=sha:raise ValueError('source changed during decode')
        self.audits=[{'schema_version':'motion-lab-thermal-im-source-audit-v1',
            'dataset':'Thermal-IM','clip_id':clip,'capture_id':clip,
            'subject_group_id':'thermal-im-actor-'+self.meta['actor'],
            'paired_gate_passed':False,'published_temporal_pair_passed':True,
            'source_projection_consistency_passed':True,'geometric_alignment_verified':False,
            'independent_3d_accuracy_verified':False,
            'label_origin':'publisher_two_camera_eft_easymocap_smpl_estimates',
            'source_2d_origin':'pinhole_projection_of_same_source_3d_not_independent_gt',
            'units_status':UNITS_STATUS,'model_scale_assumption':'one_source_unit_equals_one_meter_unconfirmed',
            'coordinate_transform':{'raw':'RGBT_RGB_camera','model':'RH_Y_up',
                                    'matrix':[[1,0,0],[0,-1,0],[0,0,-1]],'determinant':1},
            'source_frame_count':len(points),'decoded_frame_count':len(decoded),
            'selected_frame_interval':[start,stop], 'fps':15, 'original_rgb_size':list(source_size),
            'pinhole_reprojection_p95_px':float(np.quantile(errors,.95)),
            'pinhole_reprojection_max_px':float(errors.max()),
            'official_distortion_vs_source_2d_p95_px':float(np.quantile(np.linalg.norm(distorted-xy,axis=-1),.95)),
            'camera_parameters_fitted':False,'time_offset_fitted':False,
            'raw_source_hashes':self.raw_source_hashes,
            'scope':'Source camera/time consistency, not independent geometry or true 3D precision.'}]

    def __len__(self):return len(self.windows)

    def __getitem__(self,index):
        start,stop=self.windows[index]
        rgb=torch.from_numpy(np.stack(self.rgb[start:stop])).permute(0,3,1,2).float()/255
        return {'rgb':rgb,'joints_3d_root_relative':self.points[start:stop].clone(),
                'root_relative_mask':self.mask[start:stop].clone(),
                'video_timestamps_us':torch.from_numpy(self.times[start:stop].copy()),
                'capture_id':self.manifest['clip_id'],'subject_group_id':'thermal-im-actor-'+self.meta['actor'],
                'joint_definition':JOINT_DEFINITION,'split':'train',
                'synthetic_fixture':self.manifest['synthetic_fixture'],
                'measured_training_ready':False,'published_dataset_training_ready':True,
                'raw_source_hashes_json':json.dumps(self.raw_source_hashes)}


def main(argv=None):
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('manifest');parser.add_argument('--output',required=True)
    parser.add_argument('--image-side',type=int,default=96)
    args=parser.parse_args(argv)
    data=ThermalIMDataset(args.manifest,allow_estimated_labels=True,image_size=(args.image_side,)*2)
    publish_json({'audits':data.audits,'windows':len(data),'first_rgb_shape':list(data[0]['rgb'].shape)},args.output)
    return 0


if __name__=='__main__':raise SystemExit(main())
