"""Strict importer for the rotational CMU ASF/AMC subset.

CMU length values conventionally represent 0.45 units per inch. The default
conversion is therefore 0.0254 / 0.45 meters per stored length, not 0.45m.
The original ASF unit field and selected conversion are retained in provenance.
References: mocap.cs.cmu.edu/info.php and the public Acclaim format description
at research.cs.wisc.edu/graphics/Courses/cs-838-1999/Jeff/ASF-AMC.html.
"""
from dataclasses import dataclass
import hashlib
from pathlib import Path

import numpy as np

from .data import JOINT_NAMES, PoseSequence

MAX_ASF_BYTES = 1024 * 1024
MAX_AMC_BYTES = 64 * 1024 * 1024
MAX_AMC_FRAMES = 100_000


@dataclass
class Bone:
    name: str
    direction: np.ndarray
    length: float
    axis: np.ndarray
    dof: tuple


@dataclass
class Skeleton:
    bones: dict
    parents: dict
    traversal: tuple
    root_order: tuple
    root_position: np.ndarray
    units_length: float
    length_to_meters: float


def _clean(text):
    return [line.split("#", 1)[0].strip() for line in text.splitlines()
            if line.split("#", 1)[0].strip()]


def _vector(tokens, count, description):
    try:
        result = np.asarray(tokens, dtype=float)
    except (ValueError, TypeError) as error:
        raise ValueError(f"invalid {description}") from error
    if result.shape != (count,) or not np.isfinite(result).all():
        raise ValueError(f"invalid {description}")
    return result


def _euler(channels, angles):
    """Extrinsic rotations applied in declared left-to-right ASF/AMC order."""
    result = np.eye(3)
    for channel, degrees in zip(channels, angles):
        theta = np.deg2rad(degrees)
        c, s = np.cos(theta), np.sin(theta)
        axis = channel.lower()[-1]
        if axis == "x":
            matrix = np.array([[1, 0, 0], [0, c, -s], [0, s, c]])
        elif axis == "y":
            matrix = np.array([[c, 0, s], [0, 1, 0], [-s, 0, c]])
        elif axis == "z":
            matrix = np.array([[c, -s, 0], [s, c, 0], [0, 0, 1]])
        else:
            raise ValueError(f"unsupported rotation {channel}")
        result = matrix @ result
    return result


def parse_asf(text, *, length_to_meters=None):
    if len(text.encode()) > MAX_ASF_BYTES:
        raise ValueError("ASF exceeds the 1 MiB local import limit")
    sections = {}
    current = None
    for line in _clean(text):
        if line.startswith(":"):
            current = line.split()[0][1:]
            sections.setdefault(current, [])
        elif current:
            sections[current].append(line)
    for name in ["units", "root", "bonedata", "hierarchy"]:
        if name not in sections:
            raise ValueError(f"missing ASF section {name}")
    units = dict(line.split(None, 1) for line in sections["units"])
    if units.get("angle") != "deg":
        raise ValueError("only degree-valued ASF files are supported")
    try:
        unit_length = float(units["length"])
    except (KeyError, ValueError) as error:
        raise ValueError("ASF length units required") from error
    if not np.isfinite(unit_length) or unit_length <= 0:
        raise ValueError("invalid ASF length units")
    if length_to_meters is None:
        if not np.isclose(unit_length, .45, atol=1e-12):
            raise ValueError("non-CMU length units need explicit length_to_meters")
        length_to_meters = .0254 / .45
    if not np.isfinite(length_to_meters) or length_to_meters <= 0:
        raise ValueError("length_to_meters must be finite and positive")
    root = dict(line.split(None, 1) for line in sections["root"])
    if root.get("axis") != "XYZ":
        raise ValueError("only XYZ root axes supported")
    orientation = _vector(root.get("orientation", "").split(), 3, "root orientation")
    if not np.allclose(orientation, 0):
        raise ValueError("nonzero root bind orientation is not supported")
    root_position = _vector(root.get("position", "").split(), 3, "root position")
    root_order = tuple(root.get("order", "").lower().split())
    if len(root_order) != 6 or set(root_order) != {"tx", "ty", "tz", "rx", "ry", "rz"}:
        raise ValueError("root order must contain each translation and rotation once")
    bones = {}
    block = None
    for line in sections["bonedata"]:
        if line == "begin":
            if block is not None:
                raise ValueError("nested ASF bone")
            block = {}
        elif line == "end":
            if block is None:
                raise ValueError("unexpected bone end")
            try:
                name = block["name"]
                direction = _vector(block["direction"].split(), 3, "bone direction")
                length = float(block["length"])
                axis_parts = block["axis"].split()
            except (KeyError, ValueError) as error:
                raise ValueError("incomplete bone") from error
            if name in bones or name == "root":
                raise ValueError("duplicate or reserved bone name")
            if len(axis_parts) != 4 or axis_parts[-1] != "XYZ":
                raise ValueError("only XYZ bone axes supported")
            axis = _vector(axis_parts[:3], 3, "bone axis")
            if not np.isfinite(length) or length < 0:
                raise ValueError("invalid bone length")
            if length > 0 and not np.isclose(np.linalg.norm(direction), 1.0, atol=1e-3):
                raise ValueError("nonzero bone must have a unit direction")
            dof = tuple(block.get("dof", "").split())
            if len(set(dof)) != len(dof) or any(d not in {"rx", "ry", "rz"} for d in dof):
                raise ValueError("only unique rotational bone channels supported")
            bones[name] = Bone(name, direction, length, axis, dof)
            block = None
        elif block is not None:
            tokens = line.split(None, 1)
            # limits may continue over several lines and do not constrain playback.
            if tokens[0] in {"id", "name", "direction", "length", "axis", "dof"}:
                if len(tokens) != 2 or tokens[0] in block:
                    raise ValueError("invalid or duplicate bone field")
                block[tokens[0]] = tokens[1]
        else:
            raise ValueError("bone data outside begin/end")
    if block is not None or not bones:
        raise ValueError("unterminated or empty bone data")
    parents = {}
    for line in sections["hierarchy"]:
        if line in {"begin", "end"}:
            continue
        tokens = line.split()
        parent = tokens[0]
        if parent != "root" and parent not in bones:
            raise ValueError("unknown hierarchy parent")
        for child in tokens[1:]:
            if child not in bones or child in parents or child == parent:
                raise ValueError("invalid or duplicate hierarchy child")
            parents[child] = parent
    if set(parents) != set(bones):
        raise ValueError("every bone needs exactly one parent")
    traversal = []
    remaining = set(bones)
    while remaining:
        ready = sorted(name for name in remaining if parents[name] == "root" or parents[name] in traversal)
        if not ready:
            raise ValueError("disconnected or cyclic skeleton")
        traversal.extend(ready)
        remaining.difference_update(ready)
    return Skeleton(bones, parents, tuple(traversal), root_order, root_position,
                    unit_length, float(length_to_meters))


def parse_amc(text, skeleton):
    if len(text.encode()) > MAX_AMC_BYTES:
        raise ValueError("AMC exceeds the 64 MiB local import limit")
    frames = []
    current = None
    channels = None
    degrees = False
    expected = {"root"} | {name for name, bone in skeleton.bones.items() if bone.dof}

    def finish():
        if current is None:
            return
        if set(channels) != expected:
            raise ValueError("fully specified AMC frame has missing/unknown bone channels")
        if len(frames) >= MAX_AMC_FRAMES:
            raise ValueError("AMC exceeds the 100,000-frame local import limit")
        frames.append((current, channels))

    for line in _clean(text):
        if line.startswith(":"):
            if line == ":DEGREES":
                degrees = True
            elif line != ":FULLY-SPECIFIED":
                raise ValueError(f"unsupported AMC directive {line}")
            continue
        tokens = line.split()
        if len(tokens) == 1 and tokens[0].isdigit():
            finish()
            index = int(tokens[0])
            if index < 1 or (frames and index <= frames[-1][0]):
                raise ValueError("AMC frame numbers must strictly increase from 1 or later")
            current, channels = index, {}
            continue
        if current is None:
            raise ValueError("AMC bone data before frame number")
        name = tokens[0]
        if name not in expected or name in channels:
            raise ValueError("unexpected or duplicate AMC channel")
        count = len(skeleton.root_order) if name == "root" else len(skeleton.bones[name].dof)
        channels[name] = _vector(tokens[1:], count, f"AMC {name} channels")
    finish()
    if not degrees or not frames:
        raise ValueError("degree-valued nonempty AMC required")
    return frames


def forward_kinematics(skeleton, channels):
    root_values = dict(zip(skeleton.root_order, channels["root"]))
    root_channels = [channel for channel in skeleton.root_order if channel.startswith("r")]
    matrices = {"root": _euler(root_channels, [root_values[c] for c in root_channels])}
    points = {"root": (skeleton.root_position + np.array([root_values["tx"], root_values["ty"], root_values["tz"]]))
              * skeleton.length_to_meters}
    for name in skeleton.traversal:
        bone = skeleton.bones[name]
        parent = skeleton.parents[name]
        basis = _euler(("rx", "ry", "rz"), bone.axis)
        motion = _euler(bone.dof, channels.get(name, np.zeros(len(bone.dof))))
        matrices[name] = matrices[parent] @ basis @ motion @ basis.T
        points[name] = points[parent] + matrices[name] @ bone.direction * bone.length * skeleton.length_to_meters
    return points


CMU_JOINTS = (
    "root", "rhipjoint", "rfemur", "rtibia", "lhipjoint", "lfemur", "ltibia",
    "lowerback", "thorax", "upperneck", "head", "lclavicle", "lhumerus", "lradius",
    "rclavicle", "rhumerus", "rradius",
)


def import_cmu(asf_path, amc_path, *, frame_rate, source_id, subject_id,
               source_url="", rights_basis="", length_to_meters=None):
    if not isinstance(frame_rate, (int, float)) or not np.isfinite(frame_rate) or not 0 < frame_rate <= 1_000_000:
        raise ValueError("explicit finite positive frame_rate is required")
    def bounded_read(path, limit):
        with Path(path).open("rb") as handle:
            result = handle.read(limit + 1)
        if len(result) > limit:
            raise ValueError("source exceeds the local import limit")
        return result
    asf_bytes = bounded_read(asf_path, MAX_ASF_BYTES)
    amc_bytes = bounded_read(amc_path, MAX_AMC_BYTES)
    skeleton = parse_asf(asf_bytes.decode(), length_to_meters=length_to_meters)
    missing = set(CMU_JOINTS) - {"root"} - set(skeleton.bones)
    if missing:
        raise ValueError(f"unsupported skeleton; missing joints: {sorted(missing)}")
    frames = parse_amc(amc_bytes.decode(), skeleton)
    timestamps = np.array([round((index - frames[0][0]) * 1_000_000 / frame_rate)
                           for index, _ in frames], dtype=np.int64)
    poses = []
    for _, channels in frames:
        points = forward_kinematics(skeleton, channels)
        poses.append([points[name] for name in CMU_JOINTS])
    poses = np.asarray(poses)
    provenance = {
        "source_type": "measured_mocap", "source_url": source_url,
        "rights_basis": rights_basis, "asf_sha256": hashlib.sha256(asf_bytes).hexdigest(),
        "amc_sha256": hashlib.sha256(amc_bytes).hexdigest(), "frame_rate": frame_rate,
        "timing_source": "AMC frame index / explicitly supplied frame rate",
        "first_source_frame": frames[0][0], "asf_length_unit": skeleton.units_length,
        "source_length_to_meters": skeleton.length_to_meters,
        "joint_mapping": dict(zip(JOINT_NAMES, CMU_JOINTS)),
        "label_note": "ASF/AMC fitted mocap skeleton; not exact anatomical ground truth",
    }
    return PoseSequence(source_id, subject_id, timestamps, poses,
                        np.ones(poses.shape[:2], dtype=bool), provenance).validate()
