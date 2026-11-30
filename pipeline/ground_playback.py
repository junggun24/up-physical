"""Mac experiment: translate a playback rig's pelvis during supported stances.

python3 pipeline/ground_playback.py RAW_DIR RAW_PLAYBACK.json ATHLETE.glb NEW_OUTPUT_DIR
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import struct
import tempfile

import numpy as np

from refine_motion import observations


FEET = ("LeftFoot", "RightFoot")


def sole_geometry(path):
    """Get the athlete's rigid, skinned outsole vertices in each foot's local space."""
    blob = path.read_bytes()
    if blob[:4] != b"glTF" or struct.unpack_from("<I", blob, 4)[0] != 2:
        raise ValueError("Expected a GLB 2 athlete")
    size = struct.unpack_from("<I", blob, 12)[0]
    gltf = json.loads(blob[20:20 + size])
    binary = memoryview(blob)[28 + size:]

    def access(index):
        a = gltf["accessors"][index]
        view = gltf["bufferViews"][a["bufferView"]]
        dtype = np.dtype({5121: "u1", 5123: "<u2", 5126: "<f4"}[a["componentType"]])
        dims = {"VEC3": 3, "VEC4": 4, "MAT4": 16}[a["type"]]
        return np.ndarray((a["count"], dims), dtype=dtype, buffer=binary,
                          offset=view.get("byteOffset", 0) + a.get("byteOffset", 0),
                          strides=(view.get("byteStride", dtype.itemsize * dims), dtype.itemsize))

    skin = gltf["skins"][0]
    vertices = gltf["meshes"][0]["primitives"][0]["attributes"]
    points, joints, weights = (access(vertices[k]) for k in ("POSITION", "JOINTS_0", "WEIGHTS_0"))
    inverse = access(skin["inverseBindMatrices"]).reshape(-1, 4, 4).transpose(0, 2, 1)
    nodes = gltf["nodes"]
    parents = {nodes[ch]["name"]: node["name"] for node in nodes for ch in node.get("children", [])}
    soles = {}
    for name in FEET:
        joint = next(i for i, node in enumerate(skin["joints"]) if nodes[node]["name"] == name)
        rigid = points[np.sum((joints == joint) * weights, axis=1) > .99999]
        if len(rigid) < 3:
            raise ValueError(f"Missing rigid shoe mesh on {name}")
        # In the athlete's Y-up bind pose this selects the flat underside, excluding upper and ankle.
        flat = np.unique(rigid[rigid[:, 1] <= np.min(rigid[:, 1]) + .004], axis=0)
        if len(flat) < 3:
            raise ValueError(f"Missing sole plane on {name}")
        homogeneous = np.column_stack([flat, np.ones(len(flat))])
        soles[name] = homogeneous @ inverse[joint].T
    return soles, parents


def foot_matrices(frames, parents):
    result = np.full((len(frames), 2, 4, 4), np.nan)
    for i, frame in enumerate(frames):
        rig = frame["rig"]
        if frame.get("absent") or frame.get("referenceUs") is not None or not rig:
            continue
        for side, name in enumerate(FEET):
            chain = []
            while name in rig:
                chain.append(np.asarray(rig[name]).reshape(4, 4).T)
                name = parents.get(name)
            if name is not None or not chain:
                continue
            matrix = np.eye(4)
            for link in reversed(chain):
                matrix = matrix @ link
            result[i, side] = matrix
    return result


def support_labels(raw, times):
    """Image evidence for a support foot in an upright fixed-view sports clip.
    A local lower envelope, low image-space velocity and multiple independent
    timestamps are required. Never infer contact from the hip-relative mesh alone."""
    timestamps = np.array([f["timestamp_us"] for f in raw])
    if np.any(np.diff(timestamps) <= 0):
        raise ValueError("Raw timestamps must increase")
    matching = np.searchsorted(timestamps, times).clip(0, len(raw) - 1)
    prior = np.maximum(0, matching - 1)
    matching = np.where(abs(timestamps[prior] - times) < abs(timestamps[matching] - times), prior, matching)
    image = observations(raw, "image_landmarks")[matching]
    torso = (image[:, 23, :2] + image[:, 24, :2] - image[:, 11, :2] - image[:, 12, :2]) * .5
    height = np.linalg.norm(torso, axis=1)
    upright = (height > .035) & (torso[:, 1] > .45 * height)
    valid_time = abs(timestamps[matching] - times) <= 18_000
    feet = np.full((len(times), 2, 3, 2), np.nan)
    borrowed = np.zeros((len(times), 2), bool)
    for side in (0, 1):
        ids = [27 + side, 29 + side, 31 + side]
        points = image[:, ids]
        valid = (upright & valid_time & (points[:, :, 3].min(axis=1) >= .55)
                 & np.all((points[:, :, :2] >= 0) & (points[:, :, :2] <= 1), axis=(1, 2)))
        feet[valid, side] = points[valid, :, :2]
        original = np.where(valid)[0]
        for a, b in zip(original, original[1:]):
            if 1 < b - a <= 3 and times[b] - times[a] <= 105_000:
                if np.max(np.linalg.norm(feet[b, side] - feet[a, side], axis=1)) <= .23 * min(height[a], height[b]):
                    for j in range(a + 1, b):
                        t = (times[j] - times[a]) / (times[b] - times[a])
                        feet[j, side] = feet[a, side] * (1 - t) + feet[b, side] * t
                        borrowed[j, side] = True
    lowest = np.max(feet[:, :, 1:, 1], axis=2)
    evidence = np.full((len(times), 2), np.inf)
    for i, us in enumerate(times):
        body = height[i]
        if not upright[i]:
            near = (abs(times - us) <= 110_000) & upright
            body = np.median(height[near]) if np.any(near) else np.nan
        if not np.isfinite(body) or body <= .035:
            continue
        lower = lowest[abs(times - us) <= 450_000]
        lower = lower[np.isfinite(lower)]
        now = lowest[i, np.isfinite(lowest[i])]
        if len(lower) < 5 or not len(now):
            continue
        floor = np.quantile(lower, .88)
        for side in (0, 1):
            if not np.isfinite(lowest[i, side]):
                continue
            gap = max(0., floor - lowest[i, side], max(now) - lowest[i, side]) / body
            if gap > .17:
                continue
            context = (abs(times - us) <= 75_000) & np.isfinite(lowest[:, side]) & ~borrowed[:, side]
            if context.sum() < 3 or np.ptp(times[context]) < 60_000:
                continue
            current = feet[i, side, 1:]
            if abs(current[0, 1] - current[1, 1]) > .25 * body:
                continue  # posed heel lift or tiptoe: a flat support constraint becomes ambiguous
            # The heel and toe can move differently during weight transfer. Require
            # a stationary, low part of the actual sole plus an adjacent ankle check.
            displacement = np.linalg.norm(feet[context, side] - feet[i, side], axis=2)
            median = np.median(displacement, axis=0) / body
            low = current[:, 1] >= lowest[i, side] - .18 * body
            spread = min(median[1:][low])
            if spread <= .16 and median[0] <= .21:
                evidence[i, side] = gap + spread
    labels = np.full(len(times), -1)
    previous = -1
    for i, scores in enumerate(evidence):
        if previous < 0 or not np.isfinite(scores[previous]):
            previous = int(np.argmin(scores)) if np.isfinite(scores).any() else -1
        labels[i] = previous
    for start, stop, _ in runs(labels):
        if times[stop - 1] - times[start] < 100_000:
            labels[start:stop] = -1
    return labels, borrowed


def runs(labels):
    edges = np.flatnonzero(np.r_[True, labels[1:] != labels[:-1], True])
    return [(a, b, int(labels[a])) for a, b in zip(edges, edges[1:]) if labels[a] >= 0]


def bounded_translation(times, raw_offsets):
    """Solve a smooth root path with stationary boundaries and bounded movement."""
    n = len(times)
    if n < 4:
        return np.zeros((n, 3))
    seconds = (times - times[0]) / 1e6
    dt = np.diff(seconds)
    # Clip isolated FK spikes against the median of five neighboring samples. The
    # uncorrected remainder stays visible at the foot instead of snapping the pelvis.
    center = np.array([np.median(raw_offsets[max(0, i-2):i+3], axis=0) for i in range(n)])
    residual = raw_offsets - center
    target = center + residual * np.minimum(1., .065 / np.maximum(np.linalg.norm(residual, axis=1), 1e-8))[:, None]
    # Smooth acceleration (actual PTS), with the first and last roots constrained to zero.
    d = np.zeros((n - 2, n))
    for i in range(n - 2):
        scale = 2 / (dt[i] + dt[i + 1])
        d[i, i:i+3] = scale * np.array([1 / dt[i], -1 / dt[i] - 1 / dt[i+1], 1 / dt[i+1]])
    interior = d[:, 1:-1]
    path = np.zeros_like(target)
    path[1:-1] = np.linalg.solve(np.eye(n - 2) + .043 ** 4 * (interior.T @ interior), target[1:-1])
    # Smoothstep both ends; a short contact receives less translation. A single
    # scaling factor preserves its direction and bounds velocity and acceleration.
    blend = np.minimum(np.minimum(seconds, seconds[-1] - seconds) / .105, 1.)
    path *= (blend * blend * (3 - 2 * blend))[:, None]
    velocity = np.diff(path, axis=0) / dt[:, None]
    acc = np.max(np.linalg.norm(np.diff(np.vstack([np.zeros(3), velocity, np.zeros(3)]), axis=0)
                                / np.r_[dt[0], (dt[:-1] + dt[1:]) * .5, dt[-1]][:, None], axis=1))
    factor = min(1., .25 / max(np.max(np.linalg.norm(path, axis=1)), 1e-8),
                 1.30 / max(np.max(np.linalg.norm(velocity, axis=1)), 1e-8), 20. / max(acc, 1e-8))
    return path * factor


def unit(v):
    norm = np.linalg.norm(v)
    return v / norm if norm > 1e-8 else None


def spin(axis, angle):
    x, y, z = axis
    cross = np.array([[0., -z, y], [z, 0., -x], [-y, x, 0.]])
    return np.eye(3) + np.sin(angle) * cross + (1 - np.cos(angle)) * cross @ cross


def mix_rotation(a, b, t):
    """Shortest SO(3) interpolation, including half-turns."""
    delta = b @ a.T
    angle = np.arccos(np.clip((np.trace(delta) - 1) * .5, -1., 1.))
    if angle < 1e-6:
        return a
    axis = unit(np.array([delta[2, 1] - delta[1, 2], delta[0, 2] - delta[2, 0], delta[1, 0] - delta[0, 1]]))
    if axis is None or np.pi - angle < .0001:
        _, vectors = np.linalg.eigh((delta + delta.T) * .5)
        axis = vectors[:, -1]
    return spin(axis, angle * t) @ a


def aim(rotation, local, target):
    a, b = unit(rotation @ local), unit(target)
    if a is None or b is None:
        return rotation
    axis = unit(np.cross(a, b))
    dot = np.clip(a @ b, -1., 1.)
    if axis is None:
        if dot >= 0:
            return rotation
        axis = unit(np.cross(a, np.eye(3)[np.argmin(abs(a))]))
    return spin(axis, np.arccos(dot)) @ rotation


def solve_leg(hip, target, pole, thigh_len, shin_len):
    axis = unit(target - hip)
    if axis is None:
        return None
    bend = unit(pole - axis * (pole @ axis))
    if bend is None:
        return None
    def reach(flexion):
        return np.sqrt(thigh_len**2 + shin_len**2 + 2 * thigh_len * shin_len * np.cos(np.radians(flexion)))
    # Avoid singular straight knees, overfolding and an unreachable ankle target.
    dist = np.clip(np.linalg.norm(target - hip), reach(145.), reach(6.))
    along = (dist**2 + thigh_len**2 - shin_len**2) / (2 * dist)
    knee = hip + along * axis + np.sqrt(max(0., thigh_len**2 - along**2)) * bend
    return knee, hip + axis * dist


def stance_leg(frames, a, b, side, patch, anchor, report):
    """Constrain the sole on planted frames with a length-preserving hip/knee solve."""
    prefix = ("Left", "Right")[side]
    names = [prefix + k for k in ("Thigh", "Shin", "Foot")]
    glob, local = [], []
    for f in frames[a:b]:
        links = [np.array(f["rig"][k]).reshape(4, 4).T.copy() for k in ["Hips", *names]]
        local.append(links)
        world = [links[0]]
        for link in links[1:]:
            world.append(world[-1] @ link)
        glob.append(world)
    glob, local = np.asarray(glob), np.asarray(local)
    times = np.array([f["t"] for f in frames[a:b]])
    usable = np.array([not f["inferred"] and not r.get("inferred_support_input", False)
                       for f, r in zip(frames[a:b], report[a:b])])
    # A fixed sole has a fixed heading over this short stance. Select the horizontal
    # heading most consistent with the plausible observed orientations (circular medoid).
    heading = glob[:, 3, [0, 2], 2]
    good = usable & (np.linalg.norm(heading, axis=1) > .4)
    if not np.any(good):
        return
    directions = heading[good] / np.linalg.norm(heading[good], axis=1)[:, None]
    heading = directions[np.argmin(np.sum(np.arccos(np.clip(directions @ directions.T, -1, 1)), axis=1))]
    up = np.array([0., 1., 0.])
    forward = np.array([heading[0], 0., heading[1]])
    planted_rotation = np.column_stack([np.cross(up, forward), up, forward])
    poles = []
    for _, thigh, shin, foot in glob:
        axis = unit(foot[:3, 3] - thigh[:3, 3])
        offset = shin[:3, 3] - thigh[:3, 3]
        poles.append(offset - axis * (offset @ axis) if axis is not None else np.zeros(3))
    poles = np.array(poles)
    for i, (now, original) in enumerate(zip(times, glob)):
        edge = min(now - times[0], times[-1] - now)
        if edge <= 0:
            continue
        u = min(1., edge / 67_000)
        strength = u * u * (3 - 2 * u)
        pelvis, thigh, shin, foot = original
        hip = thigh[:3, 3]
        left = np.flatnonzero(usable & (times < now) & (now-times <= 140_000))
        right = np.flatnonzero(usable & (times > now) & (times-now <= 140_000))
        source = original[:, :3, :3].copy()
        pole = poles[i]
        if not usable[i]:
            if not len(left) or not len(right):
                continue
            l, r = left[-1], right[0]
            t = (now - times[l]) / (times[r] - times[l])
            pole = poles[l] * (1 - t) + poles[r] * t
            for j in range(1, 4):
                source[j] = mix_rotation(glob[l, j, :3, :3], glob[r, j, :3, :3], t)
        # During flat contact leave a small amount of observed shoe roll. Heading
        # and sole normal otherwise follow the observed stationary contact patch.
        target_foot = mix_rotation(planted_rotation, source[3], .08)
        # Ease from the unchanged boundary orientation, not a potentially flipped
        # intermediate shoe. The planted foot and its two boundary poses then
        # follow a single shortest arc along each transition.
        boundary = 0 if now - times[0] < times[-1] - now else -1
        angular_phase = min(1., edge / 110_000)
        angular_blend = angular_phase * angular_phase * (3 - 2 * angular_phase)
        foot_rot = mix_rotation(glob[boundary, 3, :3, :3], target_foot, angular_blend)
        target_ankle = anchor - foot_rot @ patch[:3]
        thigh_vector, shin_vector = local[i, 2, :3, 3], local[i, 3, :3, 3]
        solved = solve_leg(hip, target_ankle, pole, np.linalg.norm(thigh_vector), np.linalg.norm(shin_vector))
        if solved is None:
            continue
        knee, ankle = solved
        target_thigh = aim(source[1], thigh_vector, knee - hip)
        target_shin = aim(source[2], shin_vector, ankle - knee)
        # Reject an extreme change even with nominal contact evidence.
        correction = [np.arccos(np.clip((np.trace(target @ src.T) - 1) * .5, -1., 1.))
                      for target, src in ((target_thigh, source[1]), (target_shin, source[2]))]
        strength *= min(1., np.radians(70) / max(max(correction), 1e-8))
        thigh_rot = mix_rotation(thigh[:3, :3], target_thigh, strength)
        shin_rot = mix_rotation(shin[:3, :3], target_shin, strength)
        predecessor = pelvis[:3, :3]
        f = frames[a + i]
        for j, rotation in enumerate((thigh_rot, shin_rot, foot_rot), start=1):
            transform = local[i, j].copy()
            transform[:3, :3] = predecessor.T @ rotation
            f["rig"][names[j - 1]] = transform.T.flatten().tolist()
            predecessor = rotation
        new_ankle = hip + thigh_rot @ thigh_vector + shin_rot @ shin_vector
        f["endpoints"][names[-1]] = new_ankle.tolist()
        r = report[a + i]
        r["root_only_sole_xyz_m"] = r["sole_after_xyz_m"]
        r["sole_after_xyz_m"] = (new_ankle + foot_rot @ patch[:3]).tolist()
        r["ik_weight"] = float(strength)
        r["reach_clamp_error_m"] = float(np.linalg.norm(ankle - target_ankle))
        r["neighbor_bend_rotation"] = bool(not usable[i])


def ground(frames, raw, soles, parents, support=None, at_us=None, root_only=False):
    if (support is None) != (at_us is None):
        raise ValueError("Use a support foot and timestamp together")
    times = np.array([f["t"] for f in frames], dtype=np.int64)
    if not len(times) or np.any(np.diff(times) <= 0):
        raise ValueError("Expected increasing playback timestamps")
    labels, borrowed = support_labels(raw, times)
    matrices = foot_matrices(frames, parents)
    for i, side in enumerate(labels):
        if side >= 0 and not np.isfinite(matrices[i, side]).all():
            labels[i] = -1
    sections = []
    for a, b, side in runs(labels):
        if times[b-1] - times[a] < 100_000:
            continue
        name = FEET[side]
        shoe = soles[name]
        transforms = matrices[a:b, side]
        # Select one fixed patch (heel/forefoot depending on the pose). Its centroid
        # is computed from actual rigid outsole vertices and cannot jump as the shoe rolls.
        y = transforms[:, 1, :] @ shoe.T
        elevation = np.median(y - y.min(axis=1, keepdims=True), axis=0)
        selected = elevation <= np.quantile(elevation, .20) + .001
        patch = shoe[selected].mean(axis=0)
        track = (transforms @ patch)[:, :3]
        sections.append((a, b, side, track, patch))
    floor = float(np.median(np.concatenate([s[3][:, 1] for s in sections]))) if sections else None
    if support is not None:
        sections = [s for s in sections if FEET[s[2]] == support and times[s[0]] <= at_us <= times[s[1] - 1]]
        if not sections:
            raise ValueError("No detected support interval for that foot and timestamp")
    report = [dict(t=int(t), support=None, anchor_xyz_m=None, sole_before_xyz_m=None,
                   sole_after_xyz_m=None, root_offset_m=[0., 0., 0.]) for t in times]
    summary = []
    for a, b, side, track, patch in sections:
        anchor = np.median(track, axis=0)
        anchor[1] = floor
        offsets = bounded_translation(times[a:b], anchor - track)
        for i, delta in enumerate(offsets, start=a):
            f = frames[i]
            if np.any(delta):
                f["rig"]["Hips"][12:15] = (np.asarray(f["rig"]["Hips"][12:15]) + delta).tolist()
                f["endpoints"] = {k: (np.asarray(v) + delta).tolist() for k, v in f["endpoints"].items()}
            point = track[i - a]
            report[i].update(support=FEET[side], anchor_xyz_m=anchor.tolist(), sole_before_xyz_m=point.tolist(),
                             sole_after_xyz_m=(point + delta).tolist(), root_offset_m=delta.tolist(),
                             inferred_support_input=bool(borrowed[i, side]))
        summary.append(dict(start_us=int(times[a]), end_us=int(times[b - 1]), support=FEET[side],
                            local_sole_xyz_m=patch[:3].tolist(), anchor_xyz_m=anchor.tolist()))
        if not root_only:
            stance_leg(frames, a, b, side, patch, anchor, report)
    method = "single-view-stance-root-v1" if root_only else "single-view-stance-root-ik-v1"
    return dict(method=method, units="metres; athlete GLB Y up", ground_y_m=floor,
                sections=summary, frames=report)


def run(raw_path, playback, glb, output, support=None, at_us=None, root_only=False):
    if output.exists():
        raise ValueError("Select a new output directory")
    index = json.loads((raw_path / "index.json").read_text())
    raw = []
    for chunk in index["chunks"]:
        name = chunk["file_name"]
        if Path(name).name != name:
            raise ValueError("Expected a local recording chunk")
        data = json.loads((raw_path / name).read_text())
        if data["source_sha256"] != index["source_sha256"] or data["capture_id"] != index["capture_id"]:
            raise ValueError("Source metadata mismatch")
        raw.extend(data["frames"])
    frames = json.loads(playback.read_text())
    soles, parents = sole_geometry(glb)
    report = ground(frames, raw, soles, parents, support, at_us, root_only)
    report["source_sha256"] = index["source_sha256"]
    report["playback_sha256"] = hashlib.sha256(playback.read_bytes()).hexdigest()
    report["asset_sha256"] = hashlib.sha256(glb.read_bytes()).hexdigest()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        prepared = Path(tmp) / "finished"
        prepared.mkdir()
        for name, value in (("grounded-playback.json", frames), ("grounding-report.json", report)):
            (prepared / name).write_text(json.dumps(value, separators=(",", ":"), allow_nan=False))
        prepared.rename(output)
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ("raw", "playback", "glb", "output"):
        parser.add_argument(arg, type=Path)
    parser.add_argument("--support", choices=FEET, help="Restrict the comparison to one detected stance")
    parser.add_argument("--at-us", type=int, help="Playback timestamp inside that stance")
    parser.add_argument("--root-only", action="store_true", help="Compare the pelvis-only intermediate method")
    args = parser.parse_args()
    result = run(args.raw, args.playback, args.glb, args.output, args.support, args.at_us, args.root_only)
    print(f"{len(result['sections'])} support intervals; {len(result['frames'])} frames")
