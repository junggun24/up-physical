"""Own TCN reconstruction from image-space observations only.

Real-video focal length, body scale and depth are not known. This adapter makes
those assumptions explicit and never substitutes detector world landmarks.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
import tempfile
import time
from pathlib import Path

import numpy as np
import torch

from .data import JOINT_NAMES
from .model import TemporalPoseModel
from .runtime import memory_usage, select_device, synchronize
from .training import load_checkpoint

SCHEMA_VERSION = "motion-lab-reconstruction-v1"


def normalize_frame(frame, *, width, height, focal_px, delta_seconds):
    """Root-centered camera-normalized xy with y up and explicit observation flags."""
    if (not math.isfinite(focal_px) or focal_px <= 0 or width <= 0 or height <= 0
            or not math.isfinite(delta_seconds) or delta_seconds < 0):
        raise ValueError("invalid camera dimensions, focal length or time interval")
    xy = np.asarray(frame["xy"], dtype=np.float32)
    confidence = np.asarray(frame["confidence"], dtype=np.float32)
    observed = np.asarray(frame["observed"])
    if xy.shape != (17, 2) or confidence.shape != (17,) or observed.shape != (17,) or observed.dtype != np.bool_:
        raise ValueError("expected 17 image observations, confidences and boolean masks")
    if not np.isfinite(xy).all() or not np.isfinite(confidence).all() or np.any((confidence < 0) | (confidence > 1)):
        raise ValueError("image observations and confidence must be finite and bounded")
    if not observed[0]:
        raise ValueError("observed pelvis is required to normalize a frame")
    centered = xy - xy[:1]
    centered[:, 0] *= width / focal_px
    centered[:, 1] *= -height / focal_px
    centered[~observed] = 0
    return np.concatenate([centered, confidence[:, None] * observed[:, None],
                           observed[:, None].astype(np.float32),
                           np.full((17, 1), delta_seconds, dtype=np.float32)], axis=-1)


def _eligible(frame):
    observed = frame["observed"]
    return (frame["status"] == "observed" and len(observed) == 17 and observed[0] and observed[8]
            and sum(observed) >= 6)


def infer_frames(observations, model, device, *, window=27, focal_px=None, batch_size=32,
                 max_gap_us=250000, deadline=None):
    """Center-window inference independent of batch boundaries, with gap barriers.

    A missing/ambiguous/insufficient frame is never filled, even if neighbours
    exist. Context at a segment boundary repeats only that segment's endpoints.
    """
    if not isinstance(window, int) or not 3 <= window <= 243 or window % 2 == 0:
        raise ValueError("window must be odd in 3..243")
    if not isinstance(batch_size, int) or not 1 <= batch_size <= 128:
        raise ValueError("batch_size must be in 1..128")
    if not isinstance(max_gap_us, int) or not 0 < max_gap_us <= 1_000_000:
        raise ValueError("max_gap_us must be in 1..1000000")
    source = observations["source"]
    width, height = source["display_width"], source["display_height"]
    focal = float(height if focal_px is None else focal_px)
    if not math.isfinite(focal) or focal <= 0:
        raise ValueError("focal_px must be positive and finite")
    frames = observations["frames"]
    if not 1 <= len(frames) <= 3600:
        raise ValueError("expected 1..3600 observation frames")
    times = [frame["timestamp_us"] for frame in frames]
    if any(type(t) is not int or t < 0 for t in times) or any(b <= a for a, b in zip(times, times[1:])):
        raise ValueError("observation timestamps must be strictly increasing nonnegative integers")
    out = []
    segments, active = [], []
    for index, frame in enumerate(frames):
        eligible = _eligible(frame)
        if active and (not eligible or times[index] - times[active[-1]] > max_gap_us):
            segments.append(active)
            active = []
        if eligible:
            active.append(index)
        out.append({
            "timestamp_us": frame["timestamp_us"], "source_time_us": frame["source_time_us"],
            "source_pts": frame["source_pts"], "time_base": list(frame["time_base"]),
            "status": "pending" if eligible else "missing" if frame["status"] != "observed" else "insufficient_observations",
            "observation_status": frame["status"], "joints_3d": None,
            "observation_xy": frame["xy"], "observation_confidence": frame["confidence"],
            "observed": frame["observed"], "context_segment": None,
        })
    if active:
        segments.append(active)
    half = window // 2
    model.eval()
    with torch.inference_mode():
        for segment_id, indices in enumerate(segments):
            features = []
            previous = None
            for i in indices:
                dt = 0. if previous is None else (times[i] - times[previous])/1_000_000
                features.append(normalize_frame(frames[i], width=width, height=height, focal_px=focal, delta_seconds=dt))
                previous = i
            features = np.stack(features).astype(np.float32)
            for start in range(0, len(indices), batch_size):
                if deadline is not None and time.perf_counter() >= deadline:
                    raise TimeoutError("reconstruction soft wall-clock budget reached; no completed output published")
                positions = np.arange(start, min(start+batch_size, len(indices)))
                context = np.clip(positions[:, None] + np.arange(-half, half+1), 0, len(indices)-1)
                inputs = torch.from_numpy(features[context]).to(device)
                prediction = model(inputs)[:, half].detach().cpu().numpy()
                if prediction.shape != (len(positions), 17, 3) or not np.isfinite(prediction).all():
                    raise RuntimeError("own model returned malformed or nonfinite 3D positions")
                for local, value in zip(positions, prediction):
                    out[indices[int(local)]].update(status="inferred", joints_3d=value.tolist(), context_segment=segment_id)
    return out, {
        "focal_px": focal, "focal_origin": "assumed_display_height" if focal_px is None else "provided",
        "root_centered": True, "image_x_right_y_down_to_camera_x_right_y_up": True,
        "reference_depth_m": 4., "metric_scale_known": False,
        "assumptions": ["Unknown camera intrinsics unless focal_px was explicitly supplied",
                        "Root-centered image subtraction approximates root-centered training projection",
                        "Training projection placed the pelvis at 4m; real subject depth is not measured",
                        "No torso scaling, 2D pose replacement or detector world landmarks used"],
        "context": {"window": window, "boundary": "repeat same-segment endpoints",
                    "missing_frame": "null output and context barrier", "max_gap_us": max_gap_us,
                    "minimum_observed_joints": 6, "required_observed_joints": ["pelvis", "thorax"]},
    }


def _publish_json(document, output):
    destination = Path(output)
    if destination.exists():
        raise FileExistsError(f"refusing to overwrite {destination}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=destination.parent,
                                         prefix=".reconstruction-", suffix=".json.tmp", delete=False) as handle:
            temporary = Path(handle.name)
            json.dump(document, handle, separators=(",", ":"), allow_nan=False)
            handle.write("\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.link(temporary, destination)  # Atomic no-overwrite publication on this filesystem.
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _input_hash(path, limit):
    digest = hashlib.sha256()
    total = 0
    with Path(path).open("rb") as handle:
        while block := handle.read(1024 * 1024):
            total += len(block)
            if total > limit:
                raise ValueError("reconstruction input exceeds size bound")
            digest.update(block)
    return digest.hexdigest()


def reconstruct(observations_path, checkpoint_path, output, *, device="auto", focal_px=None,
                batch_size=32, max_gap_us=250000, max_seconds=120.):
    if not math.isfinite(max_seconds) or not 0 < max_seconds <= 3600:
        raise ValueError("max_seconds must be in (0,3600]")
    started = time.perf_counter()
    deadline = started + max_seconds
    from .video import load_observations
    if Path(output).exists():
        raise FileExistsError(f"refusing to overwrite {output}")
    observation_hash = _input_hash(observations_path, 64 * 1024 * 1024)
    checkpoint_hash = _input_hash(checkpoint_path, 100 * 1024 * 1024)
    observations = load_observations(observations_path)
    state = load_checkpoint(checkpoint_path)
    if (_input_hash(observations_path, 64 * 1024 * 1024) != observation_hash
            or _input_hash(checkpoint_path, 100 * 1024 * 1024) != checkpoint_hash):
        raise ValueError("input changed during reconstruction loading; no output published")
    selected = select_device(device)
    model = TemporalPoseModel(**state["identity"]["model"]).to(selected)
    model.load_state_dict(state["model_state"])
    synchronize(selected)
    frames, normalization = infer_frames(observations, model, selected, window=state["identity"]["window"],
                                          focal_px=focal_px, batch_size=batch_size,
                                          max_gap_us=max_gap_us, deadline=deadline)
    synchronize(selected)
    times = np.asarray([frame["timestamp_us"] for frame in frames], dtype=np.int64)
    dt = np.diff(times).astype(float)/1_000_000
    document = {
        "schema_version": SCHEMA_VERSION, "joint_names": list(JOINT_NAMES),
        "coordinate_space": "root_relative_camera_x_right_y_up_z_toward_scene", "units": "meters_estimated",
        "source": observations["source"], "range": observations["range"],
        "duration_us": observations["range"]["duration_us"],
        "observation_model": observations["model"],
        "observation_mapping": observations["mapping"],
        "observation_parameters": observations["parameters"],
        "observation_decoder": observations["decoder"],
        "observations_sha256": observation_hash,
        "checkpoint": {"sha256": checkpoint_hash,
                       "step": state["step"], "model_config": state["identity"]["model"],
                       "training_identity": state["identity"], "parameter_count": sum(p.numel() for p in model.parameters())},
        "normalization": normalization,
        "runtime": {"requested_device": device, "device": str(selected), "seconds": time.perf_counter()-started,
                    "batch_size": batch_size, "parameter_device": str(next(model.parameters()).device),
                    "memory": memory_usage(selected),
                    "inference_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest()},
        "timing": {"source": "decoded_video_presentation_timestamps", "retimed": False,
                   "median_sample_interval_seconds": None if not len(dt) else float(np.median(dt)),
                   "training_interval_seconds": None,
                   "training_interval_status": "not encoded in checkpoint; consult its source dataset manifest",
                   "distribution_shift": "Actual video cadence and detector noise can differ from projected-mocap training; timestamps are not relabeled"},
        "summary": {"frames": len(frames), "inferred_frames": sum(frame["joints_3d"] is not None for frame in frames),
                    "missing_or_insufficient_frames": sum(frame["joints_3d"] is None for frame in frames)},
        "frames": frames,
        "limitations": ["Own learned 3D prediction from observed 2D only, not measured 3D",
                        "Initial model trained on projected mocap; real-video generalization is unvalidated",
                        "Camera focal, body scale and real subject depth are not calibrated",
                        "No absolute travel, contact, hand/finger, equipment or body-identity recovery",
                        "Missing whole-body observations are left null, never marked as observed"],
    }
    if time.perf_counter() >= deadline:
        raise TimeoutError("reconstruction soft wall-clock budget reached before output publication")
    if (_input_hash(observations_path, 64 * 1024 * 1024) != observation_hash
            or _input_hash(checkpoint_path, 100 * 1024 * 1024) != checkpoint_hash):
        raise ValueError("input changed during reconstruction; no output published")
    _publish_json(document, output)
    return document
