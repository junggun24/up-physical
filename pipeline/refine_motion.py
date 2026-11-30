"""Refine a separate copy of a hip-relative motion recording on the Mac.

python3 pipeline/refine_motion.py RAW_DIRECTORY NEW_OUTPUT_DIRECTORY
Requires NumPy. Input is index.json and its recorded joint chunks. No video is read.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path
import re
import tempfile

import numpy as np


# A depth displacement at a joint carries its descendants along without changing
# their local bone vectors. Corrections for different links are computed from raw data.
CHAINS = (
    (11, 13, 15, 17, 19, 21), (12, 14, 16, 18, 20, 22),
    (23, 25, 27, 29, 31), (24, 26, 28, 30, 32),
)
TORSO = [11, 12, 23, 24]


@dataclass
class Excursion:
    left: int
    right: int
    offsets: np.ndarray
    severity: float
    kind: str


def observations(frames, field):
    values = np.full((len(frames), 33, 4), np.nan)
    for i, frame in enumerate(frames):
        points = frame.get(field)
        if points is None:
            continue
        if len(points) != 33:
            raise ValueError(f"{field} must contain 33 points")
        values[i] = [[point[k] for k in ("x", "y", "z", "visibility")] for point in points]
        if not np.isfinite(values[i]).all() or np.any((values[i, :, 3] < 0) | (values[i, :, 3] > 1)):
            raise ValueError(f"Invalid {field} at {frame['timestamp_us']}")
    return values


def length(values):
    return np.linalg.norm(values, axis=-1)


def excursions(times, world, image, parent, child, torso_size, torso_ok):
    """Two flanks corroborate a brief excursion; retain unbounded and poorly supported moves."""
    bone = world[:, child, :3] - world[:, parent, :3]
    depth = bone[:, 2]
    projected = image[:, child, :2] - image[:, parent, :2]
    confidence = np.minimum.reduce([world[:, child, 3], world[:, parent, 3],
                                    image[:, child, 3], image[:, parent, 3]])
    on_screen = np.all((image[:, [parent, child], :2] >= 0) &
                       (image[:, [parent, child], :2] <= 1), axis=(1, 2))
    sizes = length(bone)
    reliable = sizes[(confidence >= .75) & on_screen & torso_ok]
    if len(reliable) < 8:
        return []
    scale = np.median(reliable)
    if not .08 < scale < .75:
        return []

    candidates = []
    for count in range(1, 6):
        # Two additional witnesses outside the bounding pair help protect the start
        # and end of a real depth transition. Use actual PTS for irregular clips.
        for left in range(1, len(times) - count - 2):
            right = left + count + 1
            around = slice(left - 1, right + 2)
            if times[right] - times[left] > 125_000 or np.max(np.diff(times[around])) > 55_000:
                continue
            if not np.all(torso_ok[around] & on_screen[around]) or not np.all(confidence[around] >= .30):
                continue
            if min(confidence[left], confidence[right]) < .65:
                continue
            inside = slice(left + 1, right)
            t = (times[inside] - times[left]) / (times[right] - times[left])
            predicted = depth[left] + t * (depth[right] - depth[left])
            error = predicted - depth[inside]
            if min(abs(error)) < .24 * scale or min(error) * max(error) <= 0:
                continue
            # A brief depth peak alone is insufficient. Require abrupt entry AND
            # exit, relative to adjacent measured velocities on both flanks.
            dt = np.diff(times[around]) / 1e6
            speed = abs(np.diff(depth[around]) / dt)
            if min(speed[1], speed[-2]) < 4 * scale or min(speed[1], speed[-2]) < 1.35 * max(speed[0], speed[-1]):
                continue
            if abs(depth[right] - depth[left]) > .55 * scale:
                continue
            screen_scale = min(torso_size[left], torso_size[right])
            predicted_xy = projected[left] + t[:, None] * (projected[right] - projected[left])
            if max(length(projected[inside] - predicted_xy)) > .13 * screen_scale:
                continue
            # Check player continuity on all four torso landmarks before using either flank.
            torso = image[around, :, :2][:, TORSO]
            if np.max(length(np.diff(torso, axis=0))) > .36 * screen_scale:
                continue
            raw_length = sizes[inside]
            expected_length = sizes[left] + t * (sizes[right] - sizes[left])
            new_length = np.sqrt(np.sum(bone[inside, :2] ** 2, axis=1) + predicted ** 2)
            # Avoid making a credible observed bone markedly less plausible.
            if np.any(abs(new_length - expected_length) > abs(raw_length - expected_length) + .14 * scale):
                continue
            reversal = np.all(predicted * depth[inside] < 0)
            weak = np.all(confidence[inside] < .65)
            distorted = np.all(abs(raw_length - expected_length) - abs(new_length - expected_length) > .12 * scale)
            if not (weak or reversal or distorted):
                continue
            kind = "low-confidence depth" if weak else ("depth reversal" if reversal else "bone length excursion")
            candidates.append(Excursion(left, right, error, float(min(abs(error)) / scale), kind))
    # No observation used as an anchor may itself be replaced.
    selected, occupied = [], set()
    for candidate in sorted(candidates, key=lambda e: -e.severity):
        interval = set(range(candidate.left, candidate.right + 1))
        if interval.isdisjoint(occupied):
            selected.append(candidate)
            occupied.update(interval)
    return sorted(selected, key=lambda e: e.left)


def quiet_foot(times, world, image, ankle, torso_size, torso_ok, corrections):
    """Find isolated depth spikes of a low, stationary projected foot. Hip-relative
    coordinates do not establish court contact. Never lock its absolute location."""
    foot = [ankle, ankle + 2, ankle + 4]
    opposite = 55 - ankle
    knee = ankle - 2
    z = world[:, ankle, 2] - .5 * (world[:, 23, 2] + world[:, 24, 2])
    events = []
    occupied = set()
    for i in range(4, len(times) - 4):
        span = slice(i - 4, i + 5)
        if times[i + 4] - times[i - 4] not in range(100_000, 300_001) or np.max(np.diff(times[span])) > 50_000:
            continue
        if np.any(corrections[span, ankle]) or not np.all(torso_ok[span]) or i in occupied:
            continue
        patch = image[span][:, foot]
        if (not np.all(patch[:, :, 3] >= .75) or not np.all((patch[:, :, :2] >= 0) & (patch[:, :, :2] <= 1)) or
                not np.all(world[span][:, [knee, *foot], 3] >= .70) or not np.all(image[span, opposite, 3] >= .60)):
            continue
        body = min(torso_size[span])
        if min(image[span, ankle, 1] - image[span, opposite, 1]) < -.04 * body:
            continue
        xy = patch[:, :, :2]
        if np.max(length(xy - np.mean(xy, axis=0))) > .12 * body:
            continue
        # Independent flanks include three observations each, outside the immediate
        # neighbors. Require both to predict a reversal of the center residual.
        a, b = np.median(z[i - 4:i - 1]), np.median(z[i + 2:i + 5])
        before = z[i] - z[i - 1]
        after = z[i] - z[i + 1]
        if abs(a - b) > .065 or before * after <= 0 or min(abs(before), abs(after)) < .035:
            continue
        t = (times[i] - times[i - 3]) / (times[i + 3] - times[i - 3])
        predicted = a + t * (b - a)
        shift = predicted - z[i]
        if abs(shift) < .065 or shift * before >= 0 or min(abs(z[i] - a), abs(z[i] - b)) < .055:
            continue
        bone = world[span, ankle, :3] - world[span, knee, :3]
        lengths = length(bone)
        typical = np.median(np.delete(lengths, 4))
        revised = length(bone[4] + [0., 0., shift])
        if abs(revised - typical) > abs(lengths[4] - typical) + .012:
            continue
        corrections[i, foot] += shift
        occupied.update(range(i - 4, i + 5))
        events.append({"parent": knee, "joint": ankle, "reason": "stationary projected foot depth",
                       "bracket_us": [int(times[i - 4]), int(times[i + 4])],
                       "timestamps_us": [int(times[i])], "depth_changes_m": [float(shift)]})
    return events


def wrist_projection(times, world, image, torso_size, torso_ok):
    """Conservative weak-perspective screen constraints, with elbows held out of the fit.
    Fit the horizontal and vertical scale separately since image coordinates are normalized.
    Gate corrections on a persistent directional residual supported by both neighbors."""
    anchors = [11, 12, 23, 24, 25, 26, 27, 28]
    world_xy = world[:, :, :2] - np.mean(world[:, [23, 24], :2], axis=1)[:, None, :]
    image_xy = image[:, :, :2] - np.mean(image[:, [23, 24], :2], axis=1)[:, None, :]
    residual = np.full((len(times), 2, 2), np.nan)
    units = np.full((len(times), 2), np.nan)
    confidence = np.minimum(world[:, :, 3], image[:, :, 3])
    visible = np.all((image[:, :, :2] >= 0) & (image[:, :, :2] <= 1), axis=2)
    for i in range(3, len(times) - 3):
        span = slice(i - 3, i + 4)
        if (not np.all(torso_ok[span]) or times[i + 3] - times[i - 3] > 245_000 or
                np.max(np.diff(times[span])) > 50_000):
            continue
        xy = world_xy[span][:, anchors]
        uv = image_xy[span][:, anchors]
        ok = (confidence[span][:, anchors] >= .85) & visible[span][:, anchors]
        if ok.sum() < 24 or np.any(np.mean(xy[ok] ** 2, axis=0) < .002):
            continue
        x, y = xy[ok], uv[ok]
        scale = np.sum(x * y, axis=0) / np.sum(x * x, axis=0)
        if np.min(scale) < .025 or np.max(scale) > 2:
            continue
        error = length(x * scale - y) / torso_size[i]
        inliers = error <= np.median(error) + .055
        if inliers.sum() < 20 or np.any(np.mean(x[inliers] ** 2, axis=0) < .002):
            continue
        x, y = x[inliers], y[inliers]
        scale = np.sum(x * y, axis=0) / np.sum(x * x, axis=0)
        if np.min(scale) < .025 or np.max(scale) > 2:
            continue
        if np.median(length(xy[ok] * scale - uv[ok])) > .07 * torso_size[i]:
            continue
        units[i] = scale
        for side, wrist in enumerate((15, 16)):
            elbow = wrist - 2
            if not np.all(visible[i, [wrist, elbow]]) or min(confidence[i, wrist], confidence[i, elbow]) < .80:
                continue
            # The elbow is independent of calibration and close to the target in depth.
            if length(world_xy[i, elbow] * scale - image_xy[i, elbow]) > .12 * torso_size[i]:
                continue
            relative_xy = world_xy[i, wrist] - world_xy[i, elbow]
            relative_uv = image_xy[i, wrist] - image_xy[i, elbow]
            residual[i, side] = relative_uv - relative_xy * scale

    shifts = np.zeros((len(times), 33, 2))
    log = []
    for side, wrist in enumerate((15, 16)):
        elbow = wrist - 2
        fingers = [wrist, wrist + 2, wrist + 4, wrist + 6]
        bone = world[:, wrist, :3] - world[:, elbow, :3]
        sizes = length(bone)
        measured = sizes[(confidence[:, wrist] > .80) & (confidence[:, elbow] > .80)]
        if len(measured) < 10:
            continue
        typical = np.median(measured)
        if not .10 < typical < .5:
            continue
        # Center frames need an independent agreeing discrepancy on each side. We
        # attenuate near the activation threshold and cap world-space movement.
        for i in range(1, len(times) - 1):
            neighbors = residual[i - 1:i + 2, side]
            if not np.isfinite(neighbors).all():
                continue
            size = length(neighbors)
            normalized = size / torso_size[i - 1:i + 2]
            if min(normalized) <= .09 or normalized[1] <= .12:
                continue
            unit = neighbors / size[:, None]
            if min(unit @ unit[1]) < .85:
                continue
            correction = neighbors[1] / units[i]
            weight = min(.55, (min(normalized) - .09) * 8, (normalized[1] - .12) * 8)
            delta = correction * min(weight, .18 * typical / length(correction))
            new_length = length(bone[i] + [delta[0], delta[1], .0])
            if abs(new_length - typical) > abs(sizes[i] - typical) + .012:
                continue
            shifts[i, fingers] = delta
            log.append({"parent": elbow, "joint": wrist, "reason": "held-out wrist projection",
                        "bracket_us": [int(times[i - 1]), int(times[i + 1])],
                        "timestamps_us": [int(times[i])], "xy_changes_m": delta.tolist()})
    return shifts, log


def refine(frames):
    times = np.array([f["timestamp_us"] for f in frames], dtype=np.int64)
    if not len(times) or np.any(np.diff(times) <= 0):
        raise ValueError("Expected increasing, unique frame timestamps")
    world = observations(frames, "landmarks")
    image = observations(frames, "image_landmarks")
    torso = image[:, TORSO, :2]
    torso_size = length((torso[:, 0] + torso[:, 1] - torso[:, 2] - torso[:, 3]) * .5)
    torso_ok = (torso_size >= .035) & np.all(image[:, TORSO, 3] >= .65, axis=1)
    corrections = np.zeros((len(times), 33))
    log = []
    for chain in CHAINS:
        candidates = [excursions(times, world, image, chain[k], chain[k + 1], torso_size, torso_ok)
                      for k in (0, 1)]
        # When both arm links flip as one, a distal-only detector can mistake the
        # next good observation for a second spike. Use the proximal bracketing
        # samples for both links, protecting the observed wrist on each boundary.
        if chain[0] in (11, 12):
            p, c = chain[1:3]
            depth = world[:, c, 2] - world[:, p, 2]
            projected = image[:, c, :2] - image[:, p, :2]
            for proximal in candidates[0]:
                if proximal.kind != "depth reversal":
                    continue
                a, b = proximal.left, proximal.right
                inside = slice(a + 1, b)
                if (times[b] - times[a] > 65_000 or np.min(world[a:b + 1, [p, c], 3]) < .60 or
                        not np.all((image[a:b + 1, [p, c], :2] >= 0) & (image[a:b + 1, [p, c], :2] <= 1))):
                    continue
                t = (times[inside] - times[a]) / (times[b] - times[a])
                predicted = depth[a] + t * (depth[b] - depth[a])
                error = predicted - depth[inside]
                xy = projected[a] + t[:, None] * (projected[b] - projected[a])
                if (depth[a] * depth[b] <= 0 or not np.all(predicted * depth[inside] < 0) or
                        min(abs(error)) < .08 or max(length(projected[inside] - xy)) > .16 * min(torso_size[a], torso_size[b])):
                    continue
                candidates[1] = [other for other in candidates[1] if other.right < a or other.left > b]
                candidates[1].append(Excursion(a, b, error, proximal.severity, "coupled arm depth reversal"))

        for link, events in enumerate(candidates):
            parent, child = chain[link:link + 2]
            descendants = chain[link + 1:]
            for event in events:
                inside = slice(event.left + 1, event.right)
                corrections[inside, descendants] += event.offsets[:, None]
                log.append({"parent": parent, "joint": child, "reason": event.kind,
                            "bracket_us": [int(times[event.left]), int(times[event.right])],
                            "timestamps_us": times[inside].tolist(), "depth_changes_m": event.offsets.tolist()})
    for ankle in (27, 28):
        log.extend(quiet_foot(times, world, image, ankle, torso_size, torso_ok, corrections))
    xy_shifts, projection_events = wrist_projection(times, world, image, torso_size, torso_ok)
    log.extend(projection_events)
    for i, j in zip(*np.nonzero(corrections)):
        frames[i]["landmarks"][j]["z"] += float(corrections[i, j])
    for i, j in zip(*np.nonzero(np.any(xy_shifts != 0, axis=2))):
        for axis, key in enumerate(("x", "y")):
            frames[i]["landmarks"][j][key] += float(xy_shifts[i, j, axis])
    changed = np.any(corrections != 0, axis=1) | np.any(xy_shifts != 0, axis=(1, 2))
    return {"method": "bidirectional-limb-and-wrist-projection-v1", "frames": len(frames),
            "changed_frames": int(changed.sum()), "events": log}


def run(raw: Path, output: Path):
    if output.exists() or raw.resolve() in output.resolve().parents:
        raise ValueError("Choose a new output directory outside the raw recording")
    index_bytes = (raw / "index.json").read_bytes()
    index = json.loads(index_bytes)
    chunks, flat, digests = {}, [], {}
    for entry in index["chunks"]:
        name = entry["file_name"]
        if not re.fullmatch(r"chunk-[0-9]{8}\.json", name) or name in chunks:
            raise ValueError(f"Invalid chunk name: {name}")
        data = (raw / name).read_bytes()
        chunk = json.loads(data)
        points = chunk["frames"]
        if (not points or len(points) != entry["frame_count"] or points[0]["timestamp_us"] != entry["start_us"]
                or points[-1]["timestamp_us"] != entry["end_us"]
                or any(chunk[k] != index[k] for k in ("source_sha256", "capture_id", "model_id", "model_sha256",
                                                       "duration_us", "coordinate_space", "timing_source"))):
            raise ValueError(f"Index mismatch in {name}")
        chunks[name] = chunk
        flat.extend(points)
        digests[name] = hashlib.sha256(data).hexdigest()
    report = refine(flat)
    report["input_sha256"] = {"index.json": hashlib.sha256(index_bytes).hexdigest(), **digests}
    report["source_sha256"] = index["source_sha256"]
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temp:
        prepared = Path(temp) / "recording"
        prepared.mkdir()
        (prepared / "index.json").write_bytes(index_bytes)
        for name, chunk in chunks.items():
            (prepared / name).write_text(json.dumps(chunk, separators=(",", ":"), allow_nan=False))
        (prepared / "refinement-report.json").write_text(json.dumps(report, indent=2, allow_nan=False))
        prepared.rename(output)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("raw", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    report = run(args.raw, args.output)
    print(f"{report['changed_frames']}/{report['frames']} frames, {len(report['events'])} joint corrections.")
