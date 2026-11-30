"""Lazy tracked-RGB/IMAGE2D windows and separately joined benchmark labels.

Source/subject IDs are optimizer grouping metadata only. GT-valid masks never
enter model inputs or the RGB-only tracker. Native-fps dominance and overlapping
window duplication do not affect TRAIN reference body/mean statistics.
"""
from __future__ import annotations

import hashlib
import json
from pathlib import Path

import numpy as np
from scipy.io import loadmat
import torch

from .mpi_inf_3dhp import digest,map_body28,DIRECT
from .structured_body import default_offsets,PARENTS

DATA_SCHEMA='motion-lab-tracked-supervised-manifest-v1'
MODEL_INPUT_KEYS={'rgb','image_xy','confidence','valid_mask','frame_valid','relative_dt'}


def load_feature_cache(path,*,verify_assets=True):
    """Versioned, fixed-whitelist dispatch; historical IMAGE caches stay immutable."""
    header=json.loads(Path(path).read_text());schema=header.get('schema_version')
    if schema=='motion-lab-image-person-tracking-cache-v1':
        from .person_tracking import load_tracking_cache
    elif schema=='motion-lab-image-person-tracking-cache-v2':
        from .person_tracking_temporal import load_tracking_cache
    else:raise ValueError('unsupported RGB-only tracking cache version')
    return load_tracking_cache(path,verify_assets=verify_assets)


def validate_registry(specs):
    if not isinstance(specs,list) or not specs:raise ValueError('complete supervised segment registry required')
    maps={k:{} for k in ('subject_id','capture_id','source_video_sha256','annotation_sha256')}
    ids=set();ranges={};subjects={s:set() for s in ('train','validation','test')}
    for spec in specs:
        split=spec['split']
        if split not in subjects or spec['segment_id'] in ids:raise ValueError('valid distinct segment IDs/splits required')
        ids.add(spec['segment_id']);subjects[split].add(spec['subject_id'])
        if (type(spec['fps']) is not int or not 1<=spec['fps']<=120 or spec['camera_id']!=0
                or any(type(spec[k]) is not int for k in ('frame_start','frame_stop','source_video_frame_count'))
                or not 0<=spec['frame_start']<spec['frame_stop']<=spec['source_video_frame_count']):
            raise ValueError('documented source video clock and bounded actual-video interval required')
        for key,mapping in maps.items():
            value=spec[key]
            if not isinstance(value,str) or not value:raise ValueError('source/group identities required')
            if key.endswith('sha256') and (len(value)!=64 or any(c not in '0123456789abcdef' for c in value)):
                raise ValueError('source SHA256 required')
            if value in mapping and mapping[value]!=split:raise ValueError('subject/capture/original source crosses splits')
            mapping[value]=split
        key=(spec['capture_id'],spec['source_video_sha256'])
        span=(spec['frame_start'],spec['frame_stop'])
        if any(max(span[0],a)<min(span[1],b) for a,b in ranges.get(key,[])):
            raise ValueError('source intervals overlap within capture')
        ranges.setdefault(key,[]).append(span)
    return {'subjects':{s:sorted(v) for s,v in subjects.items()},'segment_count':len(specs),
            'split_source_leakage':False}


def window_spans(source_frame_indices,timestamps_us,window_size=9,stride=4,max_gap_us=60000):
    ids=np.asarray(source_frame_indices);times=np.asarray(timestamps_us)
    if (ids.ndim!=1 or ids.dtype.kind not in 'iu' or times.shape!=ids.shape or times.dtype.kind not in 'iu'
            or not len(ids) or any(not 0<=int(i)<2**63 for i in ids)
            or any(not 0<=int(t)<2**63 for t in times)
            or type(window_size) is not int or not 1<=window_size<=65
            or type(stride) is not int or not 1<=stride<=window_size
            or not np.isfinite(max_gap_us) or max_gap_us<=0):raise ValueError('integer increasing source clocks and bounded windows required')
    ids=ids.astype(np.int64);times=times.astype(np.int64)
    if (np.diff(ids)<=0).any() or (np.diff(times)<=0).any():raise ValueError('source IDs/times must strictly increase')
    cuts=np.r_[0,np.flatnonzero((np.diff(ids)!=1)|(np.diff(times)>max_gap_us))+1,len(ids)]
    spans=[]
    for start,stop in zip(cuts[:-1],cuts[1:]):
        if stop-start<window_size:continue
        starts=list(range(int(start),int(stop-window_size)+1,stride))
        if starts[-1]!=stop-window_size:starts.append(int(stop-window_size))
        spans.extend((s,s+window_size) for s in starts)
    return spans


def tracking_window_spans(ids,times,frame_valid,tracking_state,window_size=9,stride=4,max_gap_us=60000):
    """Image-only short-gap context; hard reset on long loss/reacquisition.

    A candidate needs five observed frames. A missing CURRENT frame is never
    publicly emitted even when the network can compute a diagnostic prediction.
    """
    ids=np.asarray(ids);times=np.asarray(times);valid=np.asarray(frame_valid);state=np.asarray(tracking_state)
    window_spans(ids,times,window_size,stride,max_gap_us) # validate integer clocks first.
    if valid.shape!=ids.shape or valid.dtype!=np.bool_ or state.shape!=ids.shape:
        raise ValueError('image-only tracking state per source frame required')
    barriers=set(np.flatnonzero(state==2).tolist());i=0
    while i<len(valid):
        if valid[i]:i+=1;continue
        start=i
        while i<len(valid) and not valid[i]:i+=1
        if i-start>3:barriers.update([start,i])
    cuts=sorted({0,len(ids),*barriers});result=[]
    for start,stop in zip(cuts[:-1],cuts[1:]):
        if stop<=start:continue
        for a,b in window_spans(ids[start:stop],times[start:stop],window_size,stride,max_gap_us):
            a+=start;b+=start
            if valid[a:b].sum()>=5:result.append((a,b))
    return result


class BalancedWindowSampler:
    def __init__(self,segments,windows):
        groups={}
        for i,(segment,_,_) in enumerate(windows):
            groups.setdefault(segments[segment]['subject_id'],{}).setdefault(segment,[]).append(i)
        if not groups:raise ValueError('nonempty balanced training windows required')
        self.groups=[list(v.values()) for _,v in sorted(groups.items())]

    def draw(self,count,generator):
        result=[]
        for _ in range(count):
            person=int(torch.randint(len(self.groups),(1,),generator=generator))
            groups=self.groups[person];segment=int(torch.randint(len(groups),(1,),generator=generator))
            windows=groups[segment];result.append(windows[int(torch.randint(len(windows),(1,),generator=generator))])
        return result


def balanced_training_statistics(segments):
    if not segments or any(s['split']!='train' for s in segments):raise ValueError('TRAIN-only statistics required')
    seen=set();people={};reference=default_offsets();frame_keys=[]
    for s in segments:
        target=s['target'].float();mask=s['target_mask'].bool();ids=np.asarray(s['source_frame_indices'])
        if target.shape!=(len(ids),17,3) or mask.shape!=(len(ids),17):raise ValueError('target/frame/mask shape mismatch')
        for fid in ids:
            key=(s['capture_id'],int(fid))
            if key in seen:raise ValueError('overlapping TRAIN frames would bias statistics')
            seen.add(key);frame_keys.append(key)
        counts=mask.sum(0);mean=(target*mask[...,None]).sum(0)/counts.clamp_min(1)[...,None]
        lengths=torch.full((17,),float('nan'))
        for j,p in enumerate(PARENTS[1:],1):
            if j in (9,10):continue
            valid=mask[:,j]&mask[:,p]
            if valid.any():lengths[j]=(target[:,j]-target[:,p]).norm(dim=-1)[valid].median()
        people.setdefault(s['subject_id'],[]).append((mean,counts>0,lengths))
    person_means=[];person_valid=[];person_lengths=[]
    for subject,records in sorted(people.items()):
        means=torch.stack([r[0] for r in records]);valid=torch.stack([r[1] for r in records])
        person_means.append((means*valid[...,None]).sum(0)/valid.sum(0).clamp_min(1)[...,None]);person_valid.append(valid.any(0))
        person_lengths.append(torch.nanmedian(torch.stack([r[2] for r in records]),dim=0).values)
    means=torch.stack(person_means);valid=torch.stack(person_valid)
    mean=(means*valid[...,None]).sum(0)/valid.sum(0).clamp_min(1)[...,None]
    lengths=torch.nanmedian(torch.stack(person_lengths),dim=0).values
    for j in range(1,17):
        if j in (9,10):continue
        if not torch.isfinite(lengths[j]) or lengths[j]<=1e-6:raise ValueError('missing valid TRAIN bone length')
        reference[j]*=lengths[j]/reference[j].norm()
    return {'mean_pose':mean,'fixed_offsets_m':reference,'unique_training_frames':len(seen),
        'subject_ids':sorted(people),'segment_count':len(segments),
        'frame_keys_sha256':hashlib.sha256(json.dumps(sorted(frame_keys)).encode()).hexdigest(),
        'weighting':'unique_frames_once_within_segment_then_equal_segment_equal_person',
        'head_neck':'unsupervised display proxy lengths retain authored defaults'}


def _pose_table(path,camera_id):
    wire=loadmat(path,variable_names=['cameras','frames','annot3'])
    cameras=wire['cameras'].reshape(-1);frames=wire['frames'].reshape(-1)
    matches=np.flatnonzero(cameras==camera_id)
    if len(matches)!=1 or frames.dtype.kind not in 'iu' or (np.diff(frames.astype(np.int64))<=0).any():
        raise ValueError('official camera/frame annotation mapping invalid')
    table=np.asarray(wire['annot3'].flat[int(matches[0])],dtype=np.float64)
    if table.shape!=(len(frames),84):raise ValueError('official28-joint camera-space annot3 shape required')
    return frames.astype(np.int64),table.reshape(-1,28,3).copy()/1000.


def _targets_from_camera_points(raw):
    raw=np.asarray(raw);valid28=np.isfinite(raw).all(-1)&(raw[...,2]>0)
    clean=np.where(valid28[...,None],raw,0.)
    points,mask=map_body28(clean)
    for dst,src in DIRECT.items():mask[:,dst]=valid28[:,src]
    mask[:,0]=mask[:,1]&mask[:,4];mask[:,8]=mask[:,11]&mask[:,14]
    mask[:,7]=mask[:,0]&mask[:,8];mask[:,9:11]=False
    mask&=mask[:,:1];points-=points[:,:1];points[~mask]=0
    return torch.tensor(points,dtype=torch.float32),torch.tensor(mask)


def image_relative17(arrays):
    from .tracked_motion_model import map_image33_to_body17
    xy=torch.tensor(arrays['image_joints_xy'],dtype=torch.float32)
    valid=torch.tensor(arrays['valid_mask'],dtype=torch.bool)&torch.tensor(arrays['frame_valid'])[:,None]
    clean=torch.where(valid[...,None],xy,torch.zeros_like(xy))
    q,_,m=map_image33_to_body17(clean,torch.tensor(arrays['confidence']),valid)
    m=m&m[:,:1];q=(q-q[:,:1])*torch.tensor([1.,-1.])
    q=torch.where(m[...,None],q,torch.zeros_like(q))
    return q.numpy().astype(np.float64),m.numpy()


def fit_planar_baseline(segments):
    """One global TRAIN-only 2x2 weighted least-squares XY map, no bias/depth."""
    if not segments or any(s['split']!='train' for s in segments):raise ValueError('planar fit must use TRAIN only')
    counts={p:sum(s['subject_id']==p for s in segments) for p in {s['subject_id'] for s in segments}}
    xs=[];ys=[];observations=0
    core=[1,2,3,4,5,6,7,8,11,12,13,14,15,16]
    for s in segments:
        xy,observed=image_relative17(s['arrays']);gt=s['target'].numpy().astype(np.float64)
        valid=observed&s['target_mask'].numpy();valid[:,9:11]=False;valid[:,0]=False
        if not valid.any():raise ValueError('TRAIN segment has no valid observed image/GT planar pairs')
        x=xy[valid];y=gt[...,:2][valid]
        weight=1./(len(counts)*counts[s['subject_id']]*len(x))
        xs.append(x*np.sqrt(weight));ys.append(y*np.sqrt(weight));observations+=len(x)
    x=np.concatenate(xs);y=np.concatenate(ys);matrix,_,rank,_=np.linalg.lstsq(x,y,rcond=1e-8)
    if rank<2 or not np.isfinite(matrix).all():raise ValueError('TRAIN planar fit is not identifiable')
    return {'xy_matrix':matrix,'rank':int(rank),'observed_training_pairs':observations,
        'scope':'global_TRAIN_only_equal_person_equal_segment_weighted_LS_no_bias_rcond1e-8_Zzero',
        'test_fit_used':False}


def planar_predictions(segment,matrix,training_mean):
    xy,valid=image_relative17(segment['arrays']);matrix=np.asarray(matrix,dtype=np.float64)
    mean=np.asarray(training_mean,dtype=np.float64)
    result=np.zeros((len(xy),17,3));result[:,:,:2]=xy@matrix
    result[:,:,:2]=np.where(valid[...,None],result[:,:,:2],mean[None,:,:2]);result[:,0]=0
    return result


def feature_window(arrays,start,stop):
    """Shared label-free cache→NN boundary for training, evaluation and phone video."""
    span=slice(start,stop);local=arrays['source_timestamps_us'][span].astype(np.float64)/1e6
    if len(local)<2 or (np.diff(local)<=0).any():raise ValueError('positive local source clock required')
    dt=np.r_[np.median(np.diff(local)),np.diff(local)].astype(np.float32)
    return {'rgb':torch.from_numpy(arrays['rgb_uint8'][span]).permute(0,3,1,2).float()/255.,
        'image_xy':torch.tensor(arrays['image_joints_xy'][span],dtype=torch.float32),
        'confidence':torch.tensor(arrays['confidence'][span],dtype=torch.float32),
        'valid_mask':torch.tensor(arrays['valid_mask'][span],dtype=torch.bool),
        'frame_valid':torch.tensor(arrays['frame_valid'][span],dtype=torch.bool),
        'relative_dt':torch.from_numpy(dt)}


class TrackedPoseDataset:
    """Eager numeric per-frame uint8 caches; windows and float batches are lazy."""
    def __init__(self,manifest_path,*,split,window_size=9,stride=4,allow_research_only=False,frozen_selection_path=None):
        if allow_research_only is not True:raise ValueError('explicit research-only data/model license opt-in required')
        path=Path(manifest_path).resolve();wire=json.loads(path.read_text())
        if wire.get('schema_version')!=DATA_SCHEMA:raise ValueError('supervised tracking manifest schema mismatch')
        self.registry=validate_registry(wire['segments']);self.manifest_path=path;self.manifest_sha256=digest(path)
        if split not in ('train','validation','test'):raise ValueError('explicit dataset split required')
        selected=[s for s in wire['segments'] if s['split']==split]
        if not selected:raise ValueError('selected split has no segments')
        if split=='test':
            if frozen_selection_path is None:raise ValueError('final test requires frozen validation-only checkpoint selection')
            lock=json.loads(Path(frozen_selection_path).read_text())
            if (lock.get('schema_version')!='motion-lab-tracked-selection-lock-v1'
                    or lock.get('supervised_manifest_sha256')!=self.manifest_sha256
                    or lock.get('selection_used_test') is not False
                    or digest(lock['selected_checkpoint'])!=lock.get('selected_checkpoint_sha256')):
                raise ValueError('final test selection lock is missing or changed')
            self.frozen_selection_path=str(Path(frozen_selection_path).resolve())
        self.segments=[];self.windows=[];tables={};rgb_bytes=0
        for spec in selected:
            cache_path=Path(spec['tracking_manifest_path'])
            if digest(cache_path)!=spec['tracking_manifest_sha256']:raise ValueError('tracking manifest changed')
            arrays,metadata=load_feature_cache(cache_path,verify_assets=True)
            if metadata['source_video_sha256']!=spec['source_video_sha256'] or metadata['test_detector_injected']:
                raise ValueError('original source RGB or real2D frontend provenance mismatch')
            ids=arrays['source_frame_indices'];expected=np.arange(spec['frame_start'],spec['frame_stop'])
            if not np.array_equal(ids,expected) or metadata['source_fps']!=spec['fps']:
                raise ValueError('tracking cache differs from frozen original frame interval/rate')
            ann=Path(spec['annotation_path'])
            if digest(ann)!=spec['annotation_sha256']:raise ValueError('source annotation bytes changed')
            if spec['annotation_sha256'] not in tables:tables[spec['annotation_sha256']]=_pose_table(ann,spec['camera_id'])
            frames,table=tables[spec['annotation_sha256']];rows=np.searchsorted(frames,ids)
            if (rows>=len(frames)).any() or not np.array_equal(frames[rows],ids):raise ValueError('selected source GT row missing')
            target,mask=_targets_from_camera_points(table[rows]);times=arrays['source_timestamps_us']
            span=tracking_window_spans(ids,times,arrays['frame_valid'],arrays['tracking_state'],
                                       window_size,stride,1.5e6/spec['fps'])
            segment_index=len(self.segments);rgb_bytes+=arrays['rgb_uint8'].nbytes
            if rgb_bytes>1024**3:raise ValueError('per-frame uint8 RGB cache exceeds1GiB')
            self.segments.append({**spec,'arrays':arrays,'target':target,'target_mask':mask,
                'source_frame_indices':ids,'times':times,'tracking_metadata':metadata})
            self.windows.extend((segment_index,start,end) for start,end in span)
        self.split=split;self.window_size=window_size;self.stride=stride;self.rgb_cache_bytes=rgb_bytes
        if split=='train' and not self.windows:raise ValueError('no usable image-only temporal training contexts')

    def __len__(self):return len(self.windows)

    def batch(self,indices,device='cpu'):
        inputs={k:[] for k in MODEL_INPUT_KEYS};targets=[];masks=[];times=[]
        for index in indices:
            si,start,stop=self.windows[index];s=self.segments[si];a=s['arrays'];span=slice(start,stop)
            features=feature_window(a,start,stop)
            for key in inputs:inputs[key].append(features[key])
            targets.append(s['target'][span]);masks.append(s['target_mask'][span]);times.append(torch.tensor(s['times'][span]))
        return ({k:torch.stack(v).to(device) for k,v in inputs.items()},
                {'target':torch.stack(targets).to(device),'target_mask':torch.stack(masks).to(device),
                 'timestamps_us':torch.stack(times).to(device)})
