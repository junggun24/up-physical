"""Experimental fixed-duration input windows for the calibrated lifter."""

import numpy as np
import torch


def time_context_indices(timestamps_us, tracking_state, radius, step_us):
    """Select nearest native observations while respecting tracking cuts."""
    times = np.asarray(timestamps_us, dtype=np.int64)
    state = np.asarray(tracking_state)
    if (times.ndim != 1 or not len(times) or state.shape != times.shape
            or (np.diff(times) <= 0).any() or radius < 0 or step_us <= 0):
        raise ValueError('positive window step and aligned increasing source timestamps required')
    elapsed = np.diff(times)
    gap = elapsed > 1.5 * np.median(elapsed) if len(elapsed) else np.zeros(0, dtype=bool)
    cuts = np.r_[True, gap | (state[1:] == 2) | (state[1:] <= 0) | (state[:-1] <= 0)]
    start = np.flatnonzero(cuts)
    stop = np.r_[start[1:], len(times)] - 1
    frame = np.arange(len(times))
    group = np.searchsorted(start, frame, side='right') - 1
    lower, upper = start[group, None], stop[group, None]
    query = times[:, None] + step_us * np.arange(-radius, radius + 1)
    estimate = np.searchsorted(times, query)
    right = np.clip(estimate, lower, upper)
    left = np.clip(estimate - 1, lower, upper)
    return np.where(np.abs(times[left] - query) <= np.abs(times[right] - query), left, right)


@torch.inference_mode()
def predict_with_time_context(model, segment, step_us=40_000, device='cpu'):
    """Keep output on the native clock, sampling input at the training cadence."""
    model.eval()
    indices = time_context_indices(segment.times, segment.states, model.radius, step_us)
    prediction = np.full(segment.target.shape, np.nan, dtype=np.float32)
    observed = np.flatnonzero(segment.states > 0)
    for start in range(0, len(observed), 128):
        rows = observed[start:start + 128]
        features = segment.features[indices[rows]].copy()
        features[..., -1] = np.log(step_us / 40_000)
        values = model(torch.from_numpy(features).to(device))[:, model.radius]
        prediction[rows] = values.cpu().numpy()
    return prediction
