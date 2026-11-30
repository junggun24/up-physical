"""Apply positional corrections while preserving measured local motion."""
from __future__ import annotations

import numpy as np

from .pose_reacquisition import local_linear_motion


def stabilize_positions(baseline, candidate, time_us, direction_gain):
    """Preserve joint displacement magnitudes on each observed video segment."""
    clocks = np.asarray(time_us,np.int64)
    result = baseline.copy()
    active = np.flatnonzero(np.isfinite(baseline).all((1,2)) & np.isfinite(candidate).all((1,2)))
    if not len(active):
        return result
    cadence = np.median(np.diff(clocks)) if len(clocks)>1 else 1
    cuts = (np.diff(active)!=1)|(np.diff(clocks[active])>1.6*cadence)
    for rows in np.split(active,np.flatnonzero(cuts)+1):
        original = baseline[rows]
        target = candidate[rows]
        displacement = np.diff(original,axis=0)
        desired = np.diff(target,axis=0)
        vector = displacement+direction_gain*(desired-displacement)
        length = np.linalg.norm(displacement,axis=-1,keepdims=True)
        magnitude = np.linalg.norm(vector,axis=-1,keepdims=True)
        rotate = vector*(length/np.maximum(magnitude,1e-12))
        steps = np.where(magnitude>1e-12,rotate,displacement)
        aligned = np.concatenate((original[:1],original[:1]+np.cumsum(steps,axis=0)))
        correction = np.clip(np.median(target-aligned,axis=0),-.24,.24)
        result[rows] = aligned+correction
    return result


def bound_new_detections(existing, novel, time_us, support_gain, smoothing, max_span_us=330_000):
    """Keep added RGB observations close to surrounding measured motion when bracketed."""
    clocks = np.asarray(time_us,np.int64)
    result = existing.copy()
    present = np.flatnonzero(np.isfinite(existing).all((1,2)))
    added = np.flatnonzero(np.isfinite(novel).all((1,2)) & ~np.isfinite(existing).all((1,2)))
    new = novel + smoothing*(local_linear_motion(novel,clocks,84_000)-novel) if smoothing else novel
    result[added] = new[added]
    for f in added:
        i = np.searchsorted(present,f)
        if i==0 or i==len(present):
            if len(present)<2:
                continue
            near,far = present[:2] if i==0 else present[-1:-3:-1]
            lag = clocks[f]-clocks[near]
            span = clocks[near]-clocks[far]
            if max(abs(lag),abs(span))>100_000:
                continue
            velocity = (existing[near]-existing[far])/(span*1e-6)
            magnitude = np.linalg.norm(velocity,axis=-1,keepdims=True)
            velocity *= np.minimum(1.,3./np.maximum(magnitude,1e-9))
            anchored = existing[near]+lag*1e-6*velocity
        else:
            a,b = present[i-1:i+1]
            span = clocks[b]-clocks[a]
            if span>max_span_us:
                continue
            fraction = (clocks[f]-clocks[a])/span
            anchored = (1.-fraction)*existing[a]+fraction*existing[b]
        result[f] += support_gain*(anchored-result[f])
    return result


def bridge_short_gaps(pose, track_ids, time_us, max_gap_us, cubic):
    """Estimate only short gaps bounded by two RGB observations of the same track."""
    clocks = np.asarray(time_us,np.int64)
    owners = np.asarray(track_ids)
    result = pose.copy()
    found = np.isfinite(pose).all((1,2))
    active = np.flatnonzero(found)
    for a,b in zip(active[:-1],active[1:],strict=True):
        elapsed = clocks[b]-clocks[a]
        if b-a<2 or elapsed>max_gap_us or owners[a]<0 or owners[a]!=owners[b]:
            continue
        delta = pose[b]-pose[a]
        speed = np.linalg.norm(delta,axis=-1)/(elapsed*1e-6)
        if np.median(speed)>2.5 or np.max(speed)>6.:
            continue
        u = ((clocks[a+1:b]-clocks[a])/elapsed)[:,None,None]
        estimate = pose[a]+u*delta
        if (cubic and a>0 and b+1<len(pose) and found[a-1] and found[b+1]
                and owners[a-1]==owners[a] and owners[b+1]==owners[b]):
            early = (pose[a]-pose[a-1])*elapsed/(clocks[a]-clocks[a-1])
            late = (pose[b+1]-pose[b])*elapsed/(clocks[b+1]-clocks[b])
            shift = u*(1-u)*((1-u)*(early-delta)-u*(late-delta))
            estimate = np.clip(estimate+shift,np.minimum(pose[a],pose[b]),np.maximum(pose[a],pose[b]))
        result[a+1:b] = estimate
    return result
