"""Explicit 30 Hz canonical labels, with original timestamp/index provenance."""
from __future__ import annotations

import copy
import hashlib
from pathlib import Path
import numpy as np

from .cmu import MAX_AMC_BYTES, import_cmu
from .data import MAX_SEQUENCE_FRAMES, PoseSequence
from .skeleton_v2 import CANONICAL_SKELETON, canonicalize_sequence


def resample_sequence(sequence: PoseSequence, *, target_fps=30, max_gap_us=50000) -> PoseSequence:
    """Interpolate coordinates on a new grid; retain native times and brackets.

    No extrapolation. Missing endpoints and long native gaps invalidate output
    supervision. Interpolated finite placeholders are not observed locations.
    Head/neck stay masked. Native AMC frame times are not renamed to 30 Hz.
    """
    sequence.validate()
    if sequence.provenance.get('canonical_skeleton')!=CANONICAL_SKELETON:
        raise ValueError('canonical v2 sequence required before resampling')
    if 'resampling' in sequence.provenance:
        raise ValueError('sequence already resampled; retain the native source instead')
    if type(target_fps) is not int or not 1<=target_fps<=240:
        raise ValueError('target_fps must be an integer in 1..240')
    if type(max_gap_us) is not int or not 0<max_gap_us<=1_000_000:
        raise ValueError('max_gap_us must be in 1..1000000')
    times=sequence.timestamps_us.astype(np.int64,copy=False)
    first,last=int(times[0]),int(times[-1])
    # Integer arithmetic keeps cadence deterministic and prevents extrapolation.
    count=((last-first)*target_fps)//1_000_000+2
    if count>MAX_SEQUENCE_FRAMES+1:
        raise ValueError('resampling would exceed the 100000-frame record bound')
    # One extra candidate retains a rounded 33,333us endpoint, while Python int
    # addition avoids int64 overflow near the maximum representable source time.
    offsets=[round(i*1_000_000/target_fps) for i in range(count)]
    target=np.asarray([first+offset for offset in offsets if offset<=last-first],dtype=np.int64)
    if len(target)>MAX_SEQUENCE_FRAMES:
        raise ValueError('resampling would exceed the 100000-frame record bound')
    right=np.searchsorted(times,target,side='left')
    left=np.maximum(right-1,0)
    exact=times[right]==target
    left[exact]=right[exact]
    span=times[right]-times[left]
    fraction=np.divide(target-times[left],span,out=np.zeros(len(target),dtype=float),where=span>0)
    p=sequence.joints_3d
    points=p[left]*(1-fraction[:,None,None])+p[right]*fraction[:,None,None]
    valid=sequence.valid_mask[left]&sequence.valid_mask[right]
    valid[span>max_gap_us]=False
    valid[:,9:11]=False
    provenance=copy.deepcopy(sequence.provenance)
    provenance['resampling']={
        'version':'motion-lab-resampling-v2',
        'target_fps':target_fps,
        'method':'linear interpolation of canonical world positions; masks require both bracket endpoints',
        'target_time_origin':'first original timestamp, retained without root/time shift',
        'source_frame_count':len(times),'target_frame_count':len(target),
        'source_first_timestamp_us':first,'source_last_timestamp_us':last,
        'source_duration_us':last-first,
        'target_first_timestamp_us':int(target[0]),'target_last_timestamp_us':int(target[-1]),
        'truncated_tail_us':last-int(target[-1]),
        'original_timestamps_us':times.tolist(),
        'source_left_index':left.tolist(),'source_right_index':right.tolist(),
        'interpolation_fraction':fraction.tolist(),
        'max_interpolation_gap_us':max_gap_us,
        'long_gap_output_frames':int(np.count_nonzero(span>max_gap_us)),
        'source_pts_available':False,
        'source_timing_note':'AMC frame indices divided by declared original frame rate; no video PTS were measured',
        'label_note':'Interpolated supervision locations, not newly captured 30Hz measurements',
    }
    return PoseSequence(sequence.source_id,sequence.subject_id,target,points,valid,provenance).validate()


def import_cmu_v2(asf_path,amc_path,*,frame_rate,source_id,subject_id,source_url='',
                  rights_basis='',length_to_meters=None,target_fps=30,max_gap_us=50000):
    """Use the strict v1 FK importer, then explicit canonicalization/resampling."""
    native=import_cmu(asf_path,amc_path,frame_rate=frame_rate,source_id=source_id,
                      subject_id=subject_id,source_url=source_url,rights_basis=rights_basis,
                      length_to_meters=length_to_meters)
    with Path(amc_path).open('rb') as handle:raw=handle.read(MAX_AMC_BYTES+1)
    if len(raw)>MAX_AMC_BYTES or hashlib.sha256(raw).hexdigest()!=native.provenance['amc_sha256']:
        raise ValueError('AMC input changed during v2 import')
    # The strict importer already parsed/validated the complete AMC. Preserve
    # its explicit native frame numbers too, including gaps, not inferred PTS.
    cleaned=[line.split('#',1)[0].strip() for line in raw.decode().splitlines()]
    indices=[int(line) for line in cleaned if line.isdigit()]
    if len(indices)!=len(native.timestamps_us):
        raise ValueError('native AMC frame index count differs')
    native.provenance['source_frame_indices']=indices
    return resample_sequence(canonicalize_sequence(native),target_fps=target_fps,max_gap_us=max_gap_us)
