"""Bounded MPI-INF-3DHP RGB/annot3 adapter for noncommercial reproduction.

The source is multi-camera markerless reconstructed benchmark ground truth,
not optical marker measurements. annot3 is already camera-space; univ_annot3
must not be substituted because its normalized body does not project to annot2.
Source-projected 2D consistency is not an independent landmark/accuracy gate.
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re

import av
import cv2
import numpy as np
from scipy.io import loadmat
import torch
from torch.utils.data import Dataset

from .rgb_dataset import resize_intrinsics, temporal_window_indices

SOURCE_URL='https://vcai.mpi-inf.mpg.de/3dhp-dataset/'
JOINT_DEFINITION='mpi-inf-3dhp-28-limbs-midpoint17-camera-y-up-v1'
# Zero-based official all_joint_names, not the separate 17-joint "relevant" order.
DIRECT={1:23,2:24,3:25,4:18,5:19,6:20,11:9,12:10,13:11,14:14,15:15,16:16}
EDGES=((0,1),(1,2),(2,3),(0,4),(4,5),(5,6),(0,7),(7,8),
       (8,11),(11,12),(12,13),(8,14),(14,15),(15,16))


def digest(path):
    h=hashlib.sha256()
    with Path(path).open('rb') as f:
        for block in iter(lambda:f.read(1024*1024),b''):h.update(block)
    return h.hexdigest()


def read_calibration(path,camera_id):
    if type(camera_id) is not int or not 0<=camera_id<=13:
        raise ValueError('explicit zero-based camera ID in0..13 required')
    text=Path(path).read_text()
    sections=re.split(r'(?m)^name\s+',text)[1:]
    matches=[s for s in sections if int(s.split()[0])==camera_id]
    if len(matches)!=1:raise ValueError('camera calibration ID missing or repeated')
    def field(name,count):
        match=re.search(r'(?m)^\s*'+name+r'\s+([^\n]+)',matches[0])
        if match is None:raise ValueError('missing calibration '+name)
        v=np.asarray([float(x) for x in match.group(1).split()])
        if len(v)!=count or not np.isfinite(v).all():raise ValueError('invalid calibration '+name)
        return v
    size=field('size',2)
    if not np.equal(size,size.astype(int)).all() or (size<=0).any():raise ValueError('invalid calibration image size')
    k=field('intrinsic',16).reshape(4,4)[:3,:3]
    extrinsic=field('extrinsic',16).reshape(4,4)
    radial=float(field('radial',1)[0])
    if radial!=0 or k[0,0]<=0 or k[1,1]<=0 or not np.allclose(k[2],[0,0,1]):
        raise ValueError('only documented zero-radial perspective cameras supported')
    return {'K':k,'image_size':tuple(map(int,size)),'extrinsic_source_mm':extrinsic,'radial':radial}


def load_annotations(path,camera_id):
    a=loadmat(path,variable_names=['cameras','frames','annot3','annot2'])
    cameras=np.asarray(a.get('cameras')).reshape(-1)
    frames=np.asarray(a.get('frames')).reshape(-1)
    if (cameras.dtype.kind not in 'iu' or len(set(cameras.tolist()))!=len(cameras)
            or frames.dtype.kind not in 'iu' or not len(frames) or frames[0]!=0
            or (np.diff(frames.astype(np.int64))<=0).any()):
        raise ValueError('official zero-based cameras and strictly increasing zero-based frames required')
    selected=np.flatnonzero(cameras==camera_id)
    if len(selected)!=1:raise ValueError('camera ID missing from annotation correspondence')
    arrays=[]
    for name,dim in (('annot3',3),('annot2',2)):
        cells=a.get(name)
        if cells is None or cells.dtype!=object or cells.size!=len(cameras):
            raise ValueError('invalid '+name+' MATLAB camera cells')
        value=np.asarray(cells.flat[int(selected[0])],dtype=np.float64)
        if value.shape!=(len(frames),28*dim) or not np.isfinite(value).all():
            raise ValueError('invalid '+name+' row/frame/joint shape')
        arrays.append(value.reshape(len(frames),28,dim))
    if (arrays[0][...,2]<=0).any():raise ValueError('annot3 has nonpositive camera depth')
    return {'frame_indices':frames.astype(np.int64),'camera_points_m':arrays[0]/1000.,
            'source_xy_px':arrays[1],'camera_id':camera_id}


def project_camera(points_m,k):
    p=np.asarray(points_m,dtype=np.float64);k=np.asarray(k,dtype=np.float64)
    if p.shape[-1:]!=(3,) or k.shape!=(3,3) or not np.isfinite(p).all() or (p[...,2]<=0).any():
        raise ValueError('positive-depth camera XYZ and3x3K required')
    h=p@k.T
    return h[...,:2]/h[...,2:]


def map_body28(points_m):
    p=np.asarray(points_m,dtype=np.float64)
    if p.ndim!=3 or p.shape[1:]!=(28,3) or not np.isfinite(p).all():
        raise ValueError('finite [N,28,3] camera points inmeters required')
    q=np.zeros((len(p),17,3));mask=np.ones((len(p),17),bool)
    for target,source in DIRECT.items():q[:,target]=p[:,source]
    q[:,0]=(q[:,1]+q[:,4])/2
    q[:,8]=(q[:,11]+q[:,14])/2
    q[:,7]=(q[:,0]+q[:,8])/2
    q[:,10]=p[:,6] # head display only; source neck not interchangeable with rig proxy.
    q[:,9]=.75*q[:,8]+.25*q[:,10]
    mask[:,9:11]=False
    # Proper rotation, determinant+1: xright, yup, ztowardcamera. No PA/fit.
    q*=np.array([1.,-1.,-1.])
    return q,mask


def _overlay(rgb,xy,frame_id,timestamp_us):
    side=480;image=cv2.resize(rgb,(side,side));scale=np.array([side/rgb.shape[1],side/rgb.shape[0]])
    for a,b in EDGES:
        if a in DIRECT and b in DIRECT:
            aa,bb=xy[DIRECT[a]],xy[DIRECT[b]]
        else:continue
        cv2.line(image,tuple(np.rint(aa*scale).astype(int)),tuple(np.rint(bb*scale).astype(int)),(30,255,30),2)
    for source in DIRECT.values():cv2.circle(image,tuple(np.rint(xy[source]*scale).astype(int)),3,(255,70,40),-1)
    cv2.putText(image,f'camera0 source frame {frame_id} | {timestamp_us/1e6:.2f}s',(8,22),cv2.FONT_HERSHEY_SIMPLEX,.48,(255,255,255),1)
    return image


class MPI3DHPDataset(Dataset):
    """Snapshot <=480 selected source frames, retaining actual decoded PTS.

    Supports the documented S1/Seq1 25Hz source only in this bounded baseline.
    The source 2D/projection check never sets the stronger manual pairing gate.
    """
    def __init__(self,source_dir,*,frame_indices,camera_id=0,allow_research_only=False,
                 window_size=5,stride=1,image_size=(96,96),review_dir=None,clock_basis=None):
        if allow_research_only is not True:raise ValueError('explicit noncommercial research-only opt-in required')
        if clock_basis not in (None,'official_zero_based_frame_ordinal_25hz'):
            raise ValueError('unsupported clock basis')
        root=Path(source_dir);ids=np.asarray(frame_indices)
        if (ids.ndim!=1 or ids.dtype.kind not in 'iu' or not 1<=len(ids)<=480
                or any(not 0<=int(n)<1000 for n in ids)):
            raise ValueError('select1..480 increasing source frame IDs within first1000')
        ids=ids.astype(np.int64)
        if (np.diff(ids)<=0).any():raise ValueError('source frame IDs must strictly increase')
        resize_intrinsics(np.eye(3),(1,1),image_size)
        video=root/f'video_{camera_id}.avi';annot=root/'annot.mat';calib=root/'camera.calibration'
        hashes={str(p.resolve()):digest(p) for p in (video,annot,calib)}
        a=load_annotations(annot,camera_id);c=read_calibration(calib,camera_id)
        rows=np.searchsorted(a['frame_indices'],ids)
        if (rows>=len(a['frame_indices'])).any() or not np.array_equal(a['frame_indices'][rows],ids):
            raise ValueError('requested source frame missing in annotations')
        p=a['camera_points_m'][rows];xy=a['source_xy_px'][rows]
        projected=project_camera(p,c['K']);err=np.linalg.norm(projected-xy,axis=-1)
        # Source-annotation internal consistency, not independent human accuracy.
        if np.median(err)>.1 or np.percentile(err,95)>2. or np.max(err)>3.:
            raise ValueError('source camera projection inconsistent with annot2')
        q,mask=map_body28(p);relative=q-q[:,:1];relative[~mask]=0
        selected={int(fid):i for i,fid in enumerate(ids)}
        images=[];times=[];pts=[];bases=[];overlays=[];decoded=0;raw_prefix_times=[]
        review_ids=set(ids[np.linspace(0,len(ids)-1,min(6,len(ids))).astype(int)].tolist())
        with av.open(str(video)) as container:
            stream=container.streams.video[0]
            if stream.average_rate!=25:raise ValueError('S1/Seq1 decoded video must be25Hz')
            if (stream.width,stream.height)!=c['image_size']:raise ValueError('video size disagrees with calibration')
            declared=int(stream.frames)
            for index,frame in enumerate(container.decode(stream)):
                decoded+=1
                if frame.pts is None or frame.time_base is None:raise ValueError('original video PTS required')
                raw_timestamp=int(round(float(frame.pts*frame.time_base)*1e6))
                raw_prefix_times.append(raw_timestamp)
                if index in selected:
                    if raw_timestamp!=index*40000 and clock_basis is None:
                        raise ValueError('decoded PTS disagree: explicit official frame clock basis required')
                    timestamp=index*40000 if clock_basis is not None else raw_timestamp
                    rgb=frame.to_ndarray(format='rgb24')
                    images.append(cv2.resize(rgb,tuple(image_size),interpolation=cv2.INTER_AREA))
                    times.append(timestamp);pts.append(int(frame.pts));bases.append([frame.time_base.numerator,frame.time_base.denominator])
                    if index in review_ids:overlays.append(_overlay(rgb,xy[selected[index]],index,timestamp))
                if index>=int(ids[-1]):break
        if len(images)!=len(ids):raise ValueError('requested source frame missing from decoded video tail')
        for name,before in hashes.items():
            if digest(name)!=before:raise ValueError('original source changed during decode')
        self.rgb=torch.from_numpy(np.stack(images)).permute(0,3,1,2).float()/255.
        self.relative=torch.tensor(relative,dtype=torch.float32);self.mask=torch.tensor(mask)
        self.times=torch.tensor(times,dtype=torch.int64);self.source_ids=torch.tensor(ids.astype(np.int64))
        self.pts=torch.tensor(pts);self.bases=torch.tensor(bases);self.points=q;self.camera_points=p
        self.source_xy=xy;self.calibration=c;self.image_size=tuple(image_size)
        self.windows=temporal_window_indices(np.array(times,np.int64),mask[:,0],window_size,stride,60000)
        if not self.windows:raise ValueError('no complete temporal windows with consecutive source frames')
        self.hashes=hashes
        self.audits=[{'schema_version':'motion-lab-mpi3dhp-source-audit-v1','dataset':'MPI-INF-3DHP',
            'source_url':SOURCE_URL,'license_id':'MPI-INF-3DHP-noncommercial-research-only',
            'commercial_use_allowed':False,'trained_model_commercial_use_allowed':False,
            'label_origin':'multi_camera_markerless_reconstructed_benchmark_ground_truth',
            'pose_array':'annot3','universal_body_normalization_used':False,'camera_id':camera_id,
            'source_coordinate_space':'camera_xyz_mm_annot3_already_camera_space_no_extrinsic_reapplication',
            'training_coordinate_space':'root_relative_metres_xright_yup_ztowardcamera',
            'source_to_training_axes':np.diag([1,-1,-1]).tolist(),
            'source_frame_indices':ids.tolist(),'label_row_indices':rows.tolist(),
            'video_timestamps_us':times,'decoded_pts':pts,'decoded_time_bases':bases,
            'clock_basis':clock_basis or 'decoded_pts_verified_equal_official_frame_ordinal_25hz',
            'decoded_raw_pts_prefix_first12_us':raw_prefix_times[:12],
            'decoded_raw_pts_nonmonotonic_count':sum(b<=a for a,b in zip(raw_prefix_times,raw_prefix_times[1:])),
            'decoded_raw_pts_different_from_nominal_count':sum(t!=i*40000 for i,t in enumerate(raw_prefix_times)),
            'source_fps':25,'declared_video_frames':declared,'decoded_prefix_frames':decoded,
            'full_video_tail_validated':False,'timing_policy':'official_zero_based_frames_to_decoded_index_no_offset_fit',
            'projection_consistency_px':{'median':float(np.median(err)),'p95':float(np.percentile(err,95)),'max':float(np.max(err))},
            'source_projection_consistency_passed':True,'independent_2d_landmarks':False,
            'manual_landmark_gate_passed':False,'paired_gate_passed':False,
            'published_temporal_pair_passed':True,'measured_training_ready':False,
            'geometric_alignment_verified':False,
            'source_camera_projection_verified':True,'evaluation_scope':'training_reproduction_only',
            'source_sha256':hashes,
            'limitations':['annot2 is source projection, not independent image annotation.',
                           'Official frame-ordinal clock is nominal; raw AVI PTS are retained separately and may be nonmonotonic. Exact physical clock synchronization was not measured.',
                           'No held-out capture/person evaluation in this subset.',
                           'No optical marker or manual-landmark accuracy claim.']}]
        if review_dir is not None:
            out=Path(review_dir);out.mkdir(parents=True,exist_ok=False)
            for i,image in enumerate(overlays):cv2.imwrite(str(out/f'overlay-{i}.jpg'),cv2.cvtColor(image,cv2.COLOR_RGB2BGR))
            sheet=np.concatenate([np.concatenate(overlays[i:i+3],axis=1) for i in range(0,len(overlays),3)],axis=0) if len(overlays)==6 else np.concatenate(overlays,axis=1)
            cv2.imwrite(str(out/'source-alignment-contactsheet.jpg'),cv2.cvtColor(sheet,cv2.COLOR_RGB2BGR))
            (out/'source-audit.json').write_text(json.dumps(self.audits[0],indent=2,allow_nan=False)+'\n')

    def __len__(self):return len(self.windows)

    def __getitem__(self,index):
        start,end=self.windows[index];s=slice(start,end)
        return {'rgb':self.rgb[s].clone(),'joints_3d_root_relative':self.relative[s].clone(),
            'root_relative_mask':self.mask[s].clone(),'video_timestamps_us':self.times[s].clone(),
            'source_frame_indices':self.source_ids[s].clone(),'decoded_pts':self.pts[s].clone(),
            'decoded_time_base':self.bases[s].clone(),'capture_id':'mpi-inf-3dhp-S1-Seq1',
            'subject_group_id':'mpi-inf-3dhp-S1','split':'train','joint_definition':JOINT_DEFINITION,
            'synthetic_fixture':False,'published_dataset_training_ready':True,
            'measured_training_ready':False,'raw_source_hashes_json':json.dumps(list(self.hashes.values()))}
