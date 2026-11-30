"""Frozen canonical TCN inference on real image observations.

No training, body-scale fitting, detector depth or posthoc pose constraints are
used. The camera focal/depth assumptions are explicit, not calibrated values.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
from pathlib import Path
import time

import numpy as np
import torch

from .data import JOINT_NAMES
from .inference import _input_hash, _publish_json
from .model_v2 import TemporalPoseModelV2
from .runtime import memory_usage, select_device, synchronize
from .skeleton_v2 import CANONICAL_SKELETON, canonicalize_xy
from .training_v2 import load_checkpoint_v2, predict_features
from .video import load_observations

METHOD='canonical_tcn_v2'
NOMINAL_FPS=30
CADENCE_TOLERANCE_FRACTION=.01
IMPLEMENTATIONS=('model_v2.py','training_v2.py','skeleton_v2.py','dataset_v2.py')


def _implementation_hashes():
    return {name:hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
            for name in IMPLEMENTATIONS}


def normalize_frame_v2(frame,*,width,height,focal_px,delta_seconds):
    """Actual detector XY/score -> the frozen canonical body feature convention."""
    if (type(width) is not int or type(height) is not int or width<=0 or height<=0
            or not math.isfinite(focal_px) or focal_px<=0
            or not math.isfinite(delta_seconds) or delta_seconds<0):
        raise ValueError('invalid image/focal/time normalization')
    xy=np.asarray(frame['xy'],dtype=float);scores=np.asarray(frame['confidence'],dtype=float)
    observed=np.asarray(frame['observed'])
    if (xy.shape!=(17,2) or scores.shape!=(17,) or observed.shape!=(17,)
            or observed.dtype!=np.bool_ or not np.isfinite(xy).all()
            or not np.isfinite(scores).all() or np.any(scores<0) or np.any(scores>1)):
        raise ValueError('finite 17-joint XY/confidence and boolean masks required')
    xy,mask=canonicalize_xy(xy,observed)
    if not mask[0] or not mask[8]:raise ValueError('both observed hips and shoulders required')
    scores=scores.copy();scores[0]=min(scores[1],scores[4]);scores[8]=min(scores[11],scores[14])
    scores[7]=min(scores[0],scores[8]);scores[9:11]=0
    xy-=xy[:1];xy*=np.array([width/focal_px,-height/focal_px])
    xy[~mask]=0;scores[~mask]=0
    return np.concatenate((xy,scores[:,None],mask[:,None].astype(float),
                            np.full((17,1),delta_seconds)),axis=-1).astype(np.float32)


def _cadence_ok(delta_us):
    return abs(delta_us-1_000_000/NOMINAL_FPS)<=1_000_000/NOMINAL_FPS*CADENCE_TOLERANCE_FRACTION


def infer_frames_v2(observations,model,device,*,focal_px=None,batch_size=128,deadline=None):
    """Keep source PTS and null gaps; never invent a 30Hz reconstruction clock.

    Nominal 30Hz within 1% admits NTSC29.97 without retiming. The learned model
    still has a fixed 30Hz velocity operation, which is recorded as a mismatch.
    """
    if type(batch_size) is not int or not 1<=batch_size<=512:raise ValueError('batch_size must be in 1..512')
    source=observations['source'];width=source['display_width'];height=source['display_height']
    focal=float(height if focal_px is None else focal_px)
    if not math.isfinite(focal) or focal<=0:raise ValueError('finite positive focal_px required')
    frames=observations['frames']
    if not isinstance(frames,list) or not 1<=len(frames)<=3600:raise ValueError('expected 1..3600 frames')
    times=[f['timestamp_us'] for f in frames]
    if any(type(t) is not int or t<0 for t in times) or any(b<=a for a,b in zip(times,times[1:])):
        raise ValueError('original timestamps must strictly increase')
    output=[];features=[];segments=[];active=[]
    for i,f in enumerate(frames):
        reason=None
        if f['status']!='observed':reason='missing_or_ambiguous_observation'
        else:
            mask=np.asarray(f['observed'])
            if mask.shape!=(17,) or mask.dtype!=np.bool_:raise ValueError('invalid observation masks')
            if not all(mask[[1,4,11,14]]) or np.count_nonzero(mask[[j for j in range(17) if j not in [9,10]]])<6:
                reason='insufficient_canonical_torso'
            elif ((i>0 and not _cadence_ok(times[i]-times[i-1]))
                  or (i==0 and len(times)>1 and not _cadence_ok(times[1]-times[0]))):
                reason='cadence_not_30hz'
        if reason is not None:
            if active:segments.append(active);active=[]
            x=None
        else:
            # The first frame after a barrier has the training segment's dt=0.
            dt=(times[i]-times[active[-1]])/1e6 if active else 0.
            x=normalize_frame_v2(f,width=width,height=height,focal_px=focal,delta_seconds=dt)
            active.append(i)
        features.append(x)
        output.append({'timestamp_us':f['timestamp_us'],'source_time_us':f['source_time_us'],
            'source_pts':f['source_pts'],'time_base':list(f['time_base']),
            'status':'pending' if reason is None else 'missing' if f['status']!='observed' else 'insufficient_observations',
            'observation_status':f['status'],'joints_3d':None,'context_segment':None,
            'inference_exclusion':reason,
            'observation_xy':copy.deepcopy(f['xy']),'observation_confidence':list(f['confidence']),
            'observed':list(f['observed']),
            'model_observed':None if x is None else x[:,3].astype(bool).tolist(),
            'model_confidence':None if x is None else x[:,2].tolist()})
    if active:segments.append(active)
    for sid,indices in enumerate(segments):
        x=np.stack([features[i] for i in indices])
        prediction=predict_features(model,x,device,batch_size=batch_size,deadline=deadline)
        if prediction.shape!=(len(indices),17,3) or not np.isfinite(prediction).all():
            raise RuntimeError('malformed learned-v2 output')
        for i,p in zip(indices,prediction):output[i].update(status='inferred',joints_3d=p.tolist(),context_segment=sid)
    intervals=np.diff(times).astype(float)
    return output,{'focal_px':focal,'focal_origin':'assumed_display_height' if focal_px is None else 'provided',
        'camera_model':'perspective','reference_depth_m':4.,'metric_scale_known':False,
        'canonical_skeleton':CANONICAL_SKELETON,'root_centered':True,'retimed':False,
        'input_xy':'normalized image x-right/y-down -> aspect-correct camera XY with y-up; root is recomputed hip midpoint',
        'input_confidence':'minimum actual detector visibility/presence for each contributor; training used binary observed scores',
        'head_neck':'indices9,10 zero XY/confidence/mask at input; output is trunk-derived display proxy',
        'context':{'frames':model.receptive_field,'boundary':'same-segment raw endpoint repetition','missing':'null and context barrier',
                   'segments':len(segments),'isolated_segment_frames':sum(len(s)==1 for s in segments)},
        'cadence':{'nominal_fps':NOMINAL_FPS,'tolerance_fraction':CADENCE_TOLERANCE_FRACTION,
            'original_median_interval_us':float(np.median(intervals)) if len(intervals) else None,
            'original_median_fps':float(1e6/np.median(intervals)) if len(intervals) else None,
            'original_interval_min_us':float(intervals.min()) if len(intervals) else None,
            'original_interval_max_us':float(intervals.max()) if len(intervals) else None,
            'model_velocity_hz':30,'policy':'keep actual PTS and dt; reject unsupported transition, no interpolation/retiming',
            'mismatch':'Model central image velocity uses fixed30Hz; NTSC29.97 differs about0.1%, admitted within declared1% cadence tolerance'},
        'assumptions':['Unknown real focal length defaults to display height without per-video tuning',
            '4m model reference depth is a training prior, not measured subject depth',
            'Observed 2D is estimated input, not ground-truth3D; no detector world/depth is used',
            'No body-scale normalization, posthoc fitting, IK, temporal smoothing or test-time training']}


def reconstruct(observations_path,checkpoint_path,output,*,device='auto',focal_px=None,batch_size=128,max_seconds=120.):
    if not math.isfinite(max_seconds) or not 0<max_seconds<=3600:raise ValueError('max_seconds must be in (0,3600]')
    output=Path(output)
    if output.exists() or output.is_symlink():raise FileExistsError('refusing to overwrite output')
    started=time.perf_counter();deadline=started+max_seconds
    ohash=_input_hash(observations_path,64*1024*1024);chash=_input_hash(checkpoint_path,100*1024*1024)
    observations=load_observations(observations_path);state=load_checkpoint_v2(checkpoint_path)
    implementation=_implementation_hashes()
    if state['identity'].get('implementation_sha256')!=implementation:
        raise ValueError('checkpoint implementation identity differs from frozen v2 source')
    if state['identity'].get('fps')!=30 or state['identity'].get('canonical_skeleton')!=CANONICAL_SKELETON:
        raise ValueError('checkpoint must use canonical-v2 30Hz training')
    if state['identity']['model'].get('reference_depth')!=4.:
        raise ValueError('checkpoint must use declared4m training reference')
    if _input_hash(observations_path,64*1024*1024)!=ohash or _input_hash(checkpoint_path,100*1024*1024)!=chash:
        raise ValueError('input changed during frozen-v2 loading')
    selected=select_device(device);model=TemporalPoseModelV2(**state['identity']['model']).to(selected)
    model.load_state_dict(state['model_state']);model.eval();synchronize(selected)
    frames,normalization=infer_frames_v2(observations,model,selected,focal_px=focal_px,batch_size=batch_size,deadline=deadline)
    synchronize(selected)
    doc={'schema_version':'motion-lab-reconstruction-v1','joint_names':list(JOINT_NAMES),
        'reconstruction_method':METHOD,'coordinate_space':'root_relative_camera_x_right_y_up_z_toward_scene','units':'meters_estimated',
        'source':copy.deepcopy(observations['source']),'range':copy.deepcopy(observations['range']),
        'duration_us':observations['range']['duration_us'],'observations_sha256':ohash,
        'observation_model':copy.deepcopy(observations['model']),'observation_mapping':copy.deepcopy(observations['mapping']),
        'observation_parameters':copy.deepcopy(observations['parameters']),'observation_decoder':copy.deepcopy(observations['decoder']),
        'checkpoint':{'sha256':chash,'step':state['step'],'model_config':model.config,'training_identity':state['identity'],
            'parameter_count':sum(p.numel() for p in model.parameters()),'weights_frozen':True},
        'normalization':normalization,
        'runtime':{'requested_device':device,'device':str(selected),'parameter_device':str(next(model.parameters()).device),
            'seconds':time.perf_counter()-started,'batch_size':batch_size,'memory':memory_usage(selected),
            'inference_sha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest()},
        'timing':{'source':'decoded_video_presentation_timestamps','retimed':False,'training_interval_seconds':1/30,
            'cadence':normalization['cadence']},
        'summary':{'frames':len(frames),'inferred_frames':sum(f['joints_3d'] is not None for f in frames),
            'missing_or_insufficient_frames':sum(f['joints_3d'] is None for f in frames)},'frames':frames,
        'evaluation_scope':'Frozen own TCN on actual detector XY; no measured3D labels, training, fitting or camera search',
        'limitations':['Actual3D accuracy cannot be measured without independent paired ground truth',
            'Camera focal, real depth, subject scale and detector noise differ from ideal projected mocap training',
            'Head/neck are display proxies; global travel, ground contact and hand/foot articulation are not recovered',
            'Byte-hash comparison cannot establish capture/person independence; inspect dataset provenance separately']}
    if time.perf_counter()>=deadline:raise TimeoutError('frozen-v2 inference exceeded soft wall-clock budget')
    if (_input_hash(observations_path,64*1024*1024)!=ohash or _input_hash(checkpoint_path,100*1024*1024)!=chash
            or _implementation_hashes()!=implementation):
        raise ValueError('input changed during frozen-v2 inference; no output published')
    _publish_json(doc,output)
    return doc


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--observations','--obs',required=True)
    p.add_argument('--checkpoint',required=True);p.add_argument('--output',required=True);p.add_argument('--device',default='auto')
    p.add_argument('--focal-px',type=float);p.add_argument('--batch-size',type=int,default=128);p.add_argument('--max-seconds',type=float,default=120.)
    args=vars(p.parse_args());d=reconstruct(args.pop('observations'),args.pop('checkpoint'),args.pop('output'),**args)
    print(json.dumps({'method':d['reconstruction_method'],'summary':d['summary'],'runtime':d['runtime']},indent=2))


if __name__=='__main__':main()
