"""Fit joint-specific corrections and apply them on the native video clock."""
from __future__ import annotations

import numpy as np
from scipy.optimize import lsq_linear

from .single_phone_floor import clock_filtered_correction

JOINT_GROUPS = ((1,4),(2,5),(3,6),(11,14),(12,15),(13,16))


def fit_joint_weights(deltas, residual, valid, prior=None, penalty=12.):
    """Fit independent bounded expert weights for x, y and depth."""
    inputs = np.asarray(deltas)[valid]
    target = np.asarray(residual)[valid]
    n_experts = deltas.shape[-1]
    prior = np.zeros((3,n_experts)) if prior is None else np.asarray(prior)
    if len(inputs) < 12:
        return prior.copy()

    weights = np.empty_like(prior)
    for axis in range(3):
        x = inputs[:,axis]
        y = target[:,axis]
        scale = np.maximum(np.sqrt(np.mean(x*x,axis=0)),.04)
        normalized = x / scale
        regularizer = penalty * np.eye(n_experts)
        support = np.ones(len(y))
        for _ in range(3):
            weighted = normalized.T * support
            normal = weighted @ normalized + regularizer
            rhs = weighted @ y + regularizer @ (prior[axis]*scale)
            matrix = np.linalg.cholesky(normal)
            fit = lsq_linear(matrix.T,np.linalg.solve(matrix,rhs),bounds=(0.,scale),lsq_solver='exact')
            if not fit.success:
                raise ValueError(fit.message)
            support = np.minimum(1.,.12/np.maximum(np.abs(normalized @ fit.x-y),1e-6))
        weights[axis] = fit.x / scale
    return weights


def blend_correction(base, deltas, weights, time_us, limit=.22, smoothing=1.):
    """Apply bounded residuals while keeping missing frames explicitly missing."""
    active = np.isfinite(base).all((1,2))
    state = active.astype(np.int8)
    state[active & np.r_[False,~active[:-1]]] = 2
    shift = np.sum(np.nan_to_num(deltas,nan=0.) * weights,axis=-1)
    wanted = base + np.clip(shift,-limit,limit)
    wanted -= wanted[:,[1,4]].mean(1)[:,None]
    wanted[:,8] = wanted[:,[11,14]].mean(1)
    wanted[:,7] = wanted[:,8] * .5
    return wanted + smoothing * (clock_filtered_correction(base,wanted,time_us,state)-wanted)


def local_linear_motion(pose, time_us, radius_us=84_000):
    """Denoise the trajectory on real timestamps while preserving linear motion."""
    clocks = np.asarray(time_us,np.int64)
    active = np.flatnonzero(np.isfinite(pose).all((1,2)))
    steps = np.diff(clocks)
    tolerance = 1.6 * np.median(steps) if len(steps) else 0
    boundaries = (np.diff(active) != 1) | (np.diff(clocks[active]) > tolerance)
    output = pose.copy()
    for track in np.split(active,np.flatnonzero(boundaries)+1):
        if len(track) < 3:
            continue
        time = clocks[track]
        for i, frame in enumerate(track):
            ids = np.flatnonzero(np.abs(time-time[i]) <= radius_us)
            if len(ids) < 3:
                continue
            elapsed = (time[ids]-time[i]) / radius_us
            w = np.exp(-2*elapsed**2)
            n = w.sum()
            s = w @ elapsed
            q = w @ elapsed**2
            kernel = w * (q-s*elapsed) / (n*q-s*s)
            output[frame] = np.einsum('f,fjc->jc',kernel,pose[track[ids]])
    return output


def stabilize_recovery(pose, reference, recovered, time_us, max_us, strength):
    """Keep the RGB correction's mean offset and restore short-span reference motion."""
    clocks = np.asarray(time_us,np.int64)
    active = np.flatnonzero(recovered & np.isfinite(pose).all((1,2)) &
                           np.isfinite(reference).all((1,2)))
    if len(active) < 2:
        return pose.copy()
    cadence = np.median(np.diff(clocks))
    cuts = (np.diff(active) != 1) | (np.diff(clocks[active]) > 1.6*cadence)
    result = pose.copy()
    for segment in np.split(active,np.flatnonzero(cuts)+1):
        if len(segment) < 2 or clocks[segment[-1]]-clocks[segment[0]] > max_us:
            continue
        offsets = pose[segment]-reference[segment]
        result[segment] += strength * (offsets.mean(0)-offsets)
    return result
