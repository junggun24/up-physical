"""Reconnect short RGB track gaps using observations on both sides."""
from __future__ import annotations

import numpy as np


TORSO = np.array([5, 6, 11, 12])


def _scale(points):
    shoulders = points[..., :2, :2].mean(-2)
    hips = points[..., 2:, :2].mean(-2)
    return np.linalg.norm(shoulders - hips, axis=-1)


def choose_bracketed_observations(anchors, detected, candidates, times, rivals, max_span_us=175_000):
    """Select a measured frame only when it agrees with the actor's two anchors."""
    result = np.full(len(detected), -1, dtype=np.int64)
    if not len(candidates):
        return result
    ids = np.flatnonzero(detected)
    for lo, hi in zip(ids[:-1], ids[1:], strict=True):
        span = times[hi] - times[lo]
        if hi-lo < 2 or not 0 < span <= max_span_us:
            continue
        edges = anchors[[lo, hi]][:, TORSO]
        anchors_good = (edges[..., 2] >= .42).all(0)
        if anchors_good.sum() < 3:
            continue
        scale = max(20., *map(float, _scale(edges)))
        for index in range(lo+1, hi):
            weight = (times[index]-times[lo])/span
            if not 0. < weight < 1.:
                continue
            expected = (1.-weight)*edges[0, :, :2]+weight*edges[1, :, :2]
            values = candidates[:, index, TORSO]
            strong = (values[..., 2] >= .51) & anchors_good
            usable = np.isfinite(values).all((1,2)) & (strong.sum(1) >= 3)
            usable &= (candidates[:,index,:,2]>=.49).sum(1)>=8
            error = np.linalg.norm(values[..., :2]-expected, axis=-1)
            expected_cost = np.sum(np.where(strong,error,0.),axis=1) / np.maximum(strong.sum(1),1) / scale
            ratio = _scale(values)/scale
            usable &= (expected_cost <= .34) & (ratio >= .55) & (ratio <= 1.40)
            for peer in rivals[:,index][:,TORSO]:
                if (peer[:,2] >= .50).sum()<3:
                    continue
                support = strong & (peer[None,:,2] >= .50)
                distance = np.linalg.norm(values[..., :2]-peer[None,:,:2],axis=-1)
                cost = np.sum(np.where(support,distance,0.),axis=1)/np.maximum(support.sum(1),1)/scale
                usable &= (support.sum(1)<3) | (cost > np.maximum(.16, expected_cost + .04))
            costs = np.where(usable,expected_cost + .045*(1.-values[...,2].mean(1)),np.inf)
            if np.isfinite(costs).any():
                result[index]=int(np.argmin(costs))
    return result


def interpolate_bracketed(points, visible, times, max_span_us=175_000):
    """Interpolate training gaps from surrounding inputs on the native clock."""
    result=points.copy()
    support=np.flatnonzero(visible)
    for lo,hi in zip(support[:-1],support[1:],strict=True):
        elapsed=times[hi]-times[lo]
        if hi-lo>1 and 0<elapsed<=max_span_us:
            weight=(times[lo+1:hi]-times[lo])/elapsed
            weight=weight.reshape((-1,)+(1,)*(points.ndim-1))
            result[lo+1:hi]=(1.-weight)*points[lo]+weight*points[hi]
    return result
