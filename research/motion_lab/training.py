"""Bounded from-scratch temporal training on explicitly sourced 3D sequences.

Projection experiments test a training pipeline, not real-video accuracy. 3D labels
must come from the declared source; MediaPipe output is never silently a target.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
import time
from pathlib import Path

import numpy as np
import torch

from .data import JOINT_NAMES, PoseSequence, load_sequence, project_sequence
from .model import TemporalPoseModel
from .runtime import memory_usage, select_device, synchronize

CHECKPOINT_VERSION = "motion-lab-checkpoint-1"
SCOPE = "source-disjoint; subject independence not established"


def make_camera_sample(sequence: PoseSequence, *, rotation=None, dropout=.1, rng=None):
    sequence.validate()
    if not 0 <= dropout < 1:
        raise ValueError("dropout must be in [0,1)")
    rng = np.random.default_rng() if rng is None else rng
    if rotation is None:
        angle = float(rng.uniform(-math.pi, math.pi))
        c, s = math.cos(angle), math.sin(angle)
        rotation = np.array([[c, 0, s], [0, 1, 0], [-s, 0, c]], dtype=np.float32)
    rotation = np.asarray(rotation, dtype=np.float32)
    # Normalize root translation before projecting. This v0 does not learn world travel.
    centered = sequence.joints_3d - sequence.joints_3d[:, :1]
    root_valid = sequence.valid_mask[:, :1]
    target_mask = sequence.valid_mask & root_valid
    centered = np.where(target_mask[..., None], centered, 0).astype(np.float32)
    relative = PoseSequence(sequence.source_id, sequence.subject_id, sequence.timestamps_us,
                            centered, target_mask, sequence.provenance)
    xy, visible = project_sequence(relative, rotation, np.array([0, 0, 4], dtype=np.float32))
    observed = visible & (rng.random(visible.shape) >= dropout)
    xy = np.where(observed[..., None], xy, 0)
    dt = np.zeros(len(sequence.timestamps_us), dtype=np.float32)
    dt[1:] = np.diff(sequence.timestamps_us).astype(np.float64) / 1_000_000
    features = np.concatenate([xy, observed[..., None].astype(np.float32),
                               observed[..., None].astype(np.float32),
                               np.broadcast_to(dt[:, None, None], (*observed.shape, 1))], axis=-1)
    target = centered @ rotation.T
    # The root is structurally zero and excluded from reported errors.
    mask = target_mask & visible
    mask[:, 0] = False
    return features.astype(np.float32), target.astype(np.float32), mask


def _check_deadline(deadline):
    if deadline is not None and time.perf_counter() >= deadline:
        raise TimeoutError("soft wall-clock budget reached between operations")


def _load_paths(paths, deadline=None):
    if not paths:
        raise ValueError("at least one sequence path is required")
    if len(paths) > 16:
        raise ValueError("at most 16 input sequences per split in this bounded prototype")
    sequences, identities = [], []
    seen = set()
    raw_seen = set()
    for path in paths:
        _check_deadline(deadline)
        path = Path(path)
        if path.stat().st_size > 32 * 1024 * 1024:
            raise ValueError("input sequence exceeds 32 MiB bound")
        seq = load_sequence(path)
        _check_deadline(deadline)
        if seq.provenance.get("source_type") == "estimated":
            raise ValueError("estimated model output is not an independent 3D training/evaluation target")
        if seq.source_id in seen:
            raise ValueError("duplicate source identity; combine views/windows under one original source")
        raw_hash = seq.provenance.get("amc_sha256")
        if raw_hash is not None:
            if not isinstance(raw_hash, str) or len(raw_hash) != 64 or any(c not in "0123456789abcdef" for c in raw_hash):
                raise ValueError("invalid raw AMC hash")
            if raw_hash in raw_seen:
                raise ValueError("duplicate raw source hash")
            raw_seen.add(raw_hash)
        seen.add(seq.source_id)
        sequences.append(seq)
        identities.append({"source_id": seq.source_id, "subject_id": seq.subject_id,
                           "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                           "raw_source_sha256": raw_hash,
                           "source_type": seq.provenance["source_type"],
                           "rights_basis": seq.provenance["rights_basis"]})
    return sequences, identities


def _window(sequence, start, size):
    stop = start + size
    return PoseSequence(sequence.source_id, sequence.subject_id,
                        sequence.timestamps_us[start:stop], sequence.joints_3d[start:stop],
                        sequence.valid_mask[start:stop], sequence.provenance)


def _tensors(sequence, device, *, rotation, dropout, rng):
    arrays = make_camera_sample(sequence, rotation=rotation, dropout=dropout, rng=rng)
    return tuple(torch.from_numpy(array).unsqueeze(0).to(device) for array in arrays)


def _masked_mse(prediction, target, mask):
    count = mask.sum()
    if count.item() == 0:
        raise ValueError("sample has no valid non-root targets")
    return ((prediction - target).square().sum(-1) * mask).sum() / (count * 3)


def _metrics(model, sequences, device, window, deadline=None):
    model.eval()
    squared, distance, count = 0., 0., 0
    with torch.no_grad():
        for seq in sequences:
            # Disjoint chunks, with a shorter last chunk. Every timestamp counted once.
            for start in range(0, len(seq.timestamps_us), window):
                _check_deadline(deadline)
                x, y, mask = _tensors(_window(seq, start, window), device,
                                      rotation=np.eye(3), dropout=0, rng=np.random.default_rng(0))
                error = model(x) - y
                n = int(mask.sum().item())
                squared += float((error.square().sum(-1) * mask).sum().item())
                distance += float((error.norm(dim=-1) * mask).sum().item())
                count += n
    if not count:
        raise ValueError("evaluation has no valid non-root labels")
    return {"mse_m2": squared/(count*3), "mpjpe_m": distance/count, "valid_joint_observations": count,
            "camera": "fixed normalized camera at +4m depth; root-relative positions",
            "root_excluded": True}


def _rng_state(rng, device):
    result = {"sampler": rng.bit_generator.state, "torch_cpu": torch.get_rng_state()}
    if device.type == "cuda":
        result["torch_cuda"] = torch.cuda.get_rng_state_all()
    if device.type == "mps" and hasattr(torch.mps, "get_rng_state"):
        result["torch_mps"] = torch.mps.get_rng_state()
    return result


def _restore_rng(state, rng, device):
    rng.bit_generator.state = state["sampler"]
    torch.set_rng_state(state["torch_cpu"])
    if device.type == "cuda" and "torch_cuda" in state:
        torch.cuda.set_rng_state_all(state["torch_cuda"])
    if device.type == "mps" and "torch_mps" in state:
        torch.mps.set_rng_state(state["torch_mps"])


def _atomic_torch_save(payload, path):
    temporary = path.with_suffix(path.suffix + ".tmp")
    try:
        torch.save(payload, temporary)
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def load_checkpoint(path):
    path = Path(path)
    if path.stat().st_size > 100 * 1024 * 1024:
        raise ValueError("checkpoint exceeds this small model's 100 MiB bound")
    state = torch.load(path, weights_only=True, map_location="cpu")
    if not isinstance(state, dict) or state.get("version") != CHECKPOINT_VERSION:
        raise ValueError("unsupported checkpoint schema")
    if tuple(state.get("joint_names", [])) != tuple(JOINT_NAMES):
        raise ValueError("checkpoint joint layout differs")
    if not isinstance(state.get("step"), int) or state["step"] < 0:
        raise ValueError("invalid checkpoint step")
    return state


def fit(train_paths, validation_paths, output, *, device="auto", steps=100, window=27,
        channels=64, blocks=3, seed=0, learning_rate=.001, dropout=.1,
        random_camera=True, max_seconds=120., resume=None):
    if not isinstance(steps, int) or not 1 <= steps <= 100000:
        raise ValueError("steps must be in 1..100000")
    if not isinstance(window, int) or not 3 <= window <= 243 or window % 2 == 0:
        raise ValueError("window must be odd and in 3..243")
    if not math.isfinite(max_seconds) or not 0 < max_seconds <= 3600:
        raise ValueError("max_seconds must be in (0,3600]")
    if not math.isfinite(learning_rate) or not 0 < learning_rate <= .1:
        raise ValueError("learning_rate must be in (0,.1]")
    if not 0 <= dropout < 1:
        raise ValueError("dropout must be in [0,1)")
    wall_started = time.perf_counter()
    deadline = wall_started + max_seconds
    train, train_identity = _load_paths(train_paths, deadline)
    validation, validation_identity = _load_paths(validation_paths, deadline)
    train_ids = {x.source_id for x in train}
    if train_ids & {x.source_id for x in validation}:
        raise ValueError("training and validation source identities overlap")
    train_raw = {x["raw_source_sha256"] for x in train_identity} - {None}
    validation_raw = {x["raw_source_sha256"] for x in validation_identity} - {None}
    if train_raw & validation_raw:
        raise ValueError("training and validation raw source hashes overlap")
    if any(len(x.timestamps_us) < window for x in train):
        raise ValueError("each training source must contain at least one full window")
    selected = select_device(device)
    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    model = TemporalPoseModel(channels=channels, blocks=blocks).to(selected)
    optimizer = torch.optim.Adam(model.parameters(), lr=learning_rate)
    identity = {"training": train_identity, "validation": validation_identity,
                "model": model.config, "window": window, "seed": seed,
                "learning_rate": learning_rate, "dropout": dropout, "random_camera": random_camera,
                "features": "xy,confidence,observed,delta_seconds", "units": "meters",
                "initialization": "random; no pretrained weights",
                "implementation_sha256": {name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
                    for name in ["model.py", "training.py", "runtime.py", "data.py"]}}
    start_step = 0
    previous_device = None
    if resume is not None:
        state = load_checkpoint(resume)
        if state.get("identity") != identity:
            raise ValueError("checkpoint identity differs from data, split or model configuration")
        model.load_state_dict(state["model_state"])
        optimizer.load_state_dict(state["optimizer_state"])
        start_step = state["step"]
        if start_step >= steps:
            raise ValueError("requested total steps must exceed checkpoint step")
        _restore_rng(state["rng_state"], rng, selected)
        previous_device = state.get("device")
    output = Path(output)
    if output.exists() and any(output.iterdir()):
        raise ValueError("output directory must be empty; resume into a new run directory")
    output.mkdir(parents=True, exist_ok=True)
    initial = _metrics(model, train, selected, window, deadline)
    validation_initial = _metrics(model, validation, selected, window, deadline)
    if selected.type == "cuda":
        torch.cuda.reset_peak_memory_stats(selected)
    synchronize(selected)
    started = time.perf_counter()
    training_losses = []
    completed_step = start_step
    for step in range(start_step, steps):
        if time.perf_counter() >= deadline:
            break
        source = train[int(rng.integers(len(train)))]
        start = int(rng.integers(len(source.timestamps_us)-window+1))
        x, y, mask = _tensors(_window(source, start, window), selected,
                             rotation=None if random_camera else np.eye(3), dropout=dropout, rng=rng)
        model.train()
        optimizer.zero_grad(set_to_none=True)
        prediction = model(x)
        loss = _masked_mse(prediction, y, mask)
        if not torch.isfinite(loss).item():
            raise RuntimeError("training loss is nonfinite; no success report was written")
        loss.backward()
        if any(not torch.isfinite(p.grad).all().item() for p in model.parameters() if p.grad is not None):
            raise RuntimeError("training gradient is nonfinite")
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.)
        optimizer.step()
        training_losses.append(float(loss.detach().item()))
        completed_step = step + 1
    synchronize(selected)
    seconds = time.perf_counter() - started
    if completed_step == start_step:
        raise RuntimeError("time limit elapsed before any training step completed")
    final, validation_final = None, None
    try:
        final = _metrics(model, train, selected, window, deadline)
        validation_final = _metrics(model, validation, selected, window, deadline)
    except TimeoutError:
        pass  # Preserve the checkpoint; absent metrics are explicitly null in the report.
    state = {"version": CHECKPOINT_VERSION, "joint_names": list(JOINT_NAMES), "identity": identity,
             "model_state": model.state_dict(), "optimizer_state": optimizer.state_dict(),
             "step": completed_step, "rng_state": _rng_state(rng, selected), "device": str(selected)}
    _atomic_torch_save(state, output / "checkpoint.pt")
    report = {"report_schema": "motion-lab-training-1", "identity": identity,
              "torch_version": str(torch.__version__), "numpy_version": np.__version__,
              "requested_device": device, "device": str(selected), "resume_device": previous_device,
              "completed_steps": completed_step, "start_step": start_step,
              "requested_total_steps": steps, "stop_reason": "time_limit" if time.perf_counter() >= deadline else "step_limit",
              "training_seconds": seconds, "seconds_per_step": seconds/len(training_losses),
              "wall_seconds_before_report": time.perf_counter()-wall_started,
              "max_seconds": max_seconds, "budget_kind": "soft wall-clock; checked between operations; checkpoint/report writes may overrun",
              "final_metrics_complete": final is not None and validation_final is not None,
              "parameter_count": sum(p.numel() for p in model.parameters()),
              "training_loss_initial_m2": initial["mse_m2"], "training_loss_final_m2": None if final is None else final["mse_m2"],
              "sampled_training_loss_first_m2": training_losses[0], "sampled_training_loss_last_m2": training_losses[-1],
              "training_initial": initial, "training_final": final,
              "validation_initial": validation_initial, "validation_final": validation_final,
              "evaluation_scope": SCOPE, "memory": memory_usage(selected),
              "limitations": ["Projected 3D labels; not real-video reconstruction accuracy",
                              "No absolute travel, camera calibration, hand/finger or racket estimation",
                              "Cross-device resume may differ numerically; same CPU resume is tested",
                              "Validation set is for model selection, not an untouched final test"]}
    temporary_report = output / "report.json.tmp"
    try:
        temporary_report.write_text(json.dumps(report, indent=2, allow_nan=False) + "\n")
        os.replace(temporary_report, output / "report.json")
    finally:
        temporary_report.unlink(missing_ok=True)
    return report


def evaluate_checkpoint(checkpoint, sequence_paths, *, device="auto", max_seconds=120.):
    if not math.isfinite(max_seconds) or not 0 < max_seconds <= 3600:
        raise ValueError("max_seconds must be in (0,3600]")
    deadline = time.perf_counter() + max_seconds
    state = load_checkpoint(checkpoint)
    sequences, identities = _load_paths(sequence_paths, deadline)
    training_ids = {x["source_id"] for x in state["identity"]["training"]}
    if training_ids & {x.source_id for x in sequences}:
        raise ValueError("evaluation overlaps a training source")
    training_raw = {x.get("raw_source_sha256") for x in state["identity"]["training"]} - {None}
    if training_raw & ({x["raw_source_sha256"] for x in identities} - {None}):
        raise ValueError("evaluation overlaps a raw training source")
    selected = select_device(device)
    model = TemporalPoseModel(**state["identity"]["model"]).to(selected)
    model.load_state_dict(state["model_state"])
    metrics = _metrics(model, sequences, selected, state["identity"]["window"], deadline)
    return {"report_schema": "motion-lab-evaluation-1", "device": str(selected), "checkpoint_step": state["step"],
            "sources": identities, "evaluation_scope": SCOPE,
            "validation_sources_reused": bool(
                {x["source_id"] for x in state["identity"]["validation"]} & {x.source_id for x in sequences}
                or ({x.get("raw_source_sha256") for x in state["identity"]["validation"]} - {None})
                & ({x["raw_source_sha256"] for x in identities} - {None})),
            "limitations": ["Projected labels only; not a real-video accuracy benchmark"], **metrics}
