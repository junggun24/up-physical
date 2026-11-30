"""Explicit SI-unit motion records and leakage-safe source grouping.

Camera projection uses column vectors: p_camera = R @ p_world + t. Both
coordinate systems are right handed; world is X-right/Y-up/Z-forward, and
camera optical depth is +Z. Image y is positive up in this research format.
"""
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import tempfile

import numpy as np

JOINT_NAMES = (
    "pelvis", "right_hip", "right_knee", "right_ankle", "left_hip", "left_knee",
    "left_ankle", "spine", "thorax", "neck", "head", "left_shoulder",
    "left_elbow", "left_wrist", "right_shoulder", "right_elbow", "right_wrist",
)
SCHEMA_VERSION = "motion-lab-sequence-v1"
AXES = "right_handed_x_right_y_up_z_forward"
MAX_SEQUENCE_BYTES = 64 * 1024 * 1024
MAX_SEQUENCE_FRAMES = 100_000


@dataclass
class PoseSequence:
    source_id: str
    subject_id: str
    timestamps_us: np.ndarray
    joints_3d: np.ndarray
    valid_mask: np.ndarray
    provenance: dict

    def validate(self):
        if not isinstance(self.source_id, str) or not self.source_id.strip():
            raise ValueError("source_id must identify the original trial")
        if not isinstance(self.subject_id, str) or not self.subject_id.strip():
            raise ValueError("subject_id is required; do not invent a measured identity")
        times = np.asarray(self.timestamps_us)
        if times.ndim != 1 or not 1 <= len(times) <= MAX_SEQUENCE_FRAMES or times.dtype.kind not in "iu":
            raise ValueError("timestamps_us must be a nonempty integer vector")
        # Python int comparisons avoid unsigned overflow in np.diff.
        if any(int(t) < 0 or int(t) > np.iinfo(np.int64).max for t in times):
            raise ValueError("timestamps must fit nonnegative signed microseconds")
        if any(int(b) <= int(a) for a, b in zip(times, times[1:])):
            raise ValueError("timestamps must strictly increase")
        points = np.asarray(self.joints_3d)
        mask = np.asarray(self.valid_mask)
        if points.shape != (len(times), len(JOINT_NAMES), 3) or points.dtype.kind not in "fiu":
            raise ValueError("joints_3d must have shape (T,17,3)")
        if not np.isfinite(points).all():
            raise ValueError("coordinates must be finite; use valid_mask for missing observations")
        if mask.shape != (len(times), len(JOINT_NAMES)) or mask.dtype != np.bool_:
            raise ValueError("valid_mask must be boolean with shape (T,17)")
        if not isinstance(self.provenance, dict):
            raise ValueError("provenance must be explicit")
        if self.provenance.get("source_type") not in {"synthetic", "measured_mocap", "estimated"}:
            raise ValueError("source_type must identify synthetic, measured_mocap or estimated data")
        if not isinstance(self.provenance.get("rights_basis"), str) or not self.provenance["rights_basis"].strip():
            raise ValueError("rights_basis is required")
        try:
            json.dumps(self.provenance, allow_nan=False)
        except (TypeError, ValueError) as error:
            raise ValueError("provenance must contain finite JSON data") from error
        return self


def save_sequence(sequence: PoseSequence, path):
    """Publish a complete sequence atomically without overwriting any result.

    Missing points have finite placeholders; valid_mask=False means the stored
    coordinate is not an observed/supervised location and must be ignored.
    """
    sequence.validate()
    wire = {
        "schema_version": SCHEMA_VERSION, "joint_names": list(JOINT_NAMES),
        "units": "meters", "axes": AXES, "source_id": sequence.source_id,
        "subject_id": sequence.subject_id, "timestamps_us": sequence.timestamps_us.tolist(),
        "joints_3d": sequence.joints_3d.tolist(), "valid_mask": sequence.valid_mask.tolist(),
        "provenance": sequence.provenance,
    }
    destination = Path(path)
    destination.parent.mkdir(parents=True, exist_ok=True)
    raw = (json.dumps(wire, allow_nan=False, separators=(",", ":")) + "\n").encode()
    if len(raw) > MAX_SEQUENCE_BYTES:
        raise ValueError("sequence exceeds the 64 MiB local publication limit")
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=destination.parent, prefix=f".{destination.name}.",
                                         suffix=".tmp", delete=False) as handle:
            temporary = Path(handle.name)
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        # A hard link publishes a fully written file and fails if destination
        # exists; unlike check-then-replace it cannot overwrite a concurrent run.
        os.link(temporary, destination)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def load_sequence(path) -> PoseSequence:
    def reject_constant(value):
        raise ValueError(f"invalid JSON numeric constant {value}")
    def unique_keys(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"duplicate JSON key {key}")
            result[key] = value
        return result
    with Path(path).open("rb") as handle:
        raw = handle.read(MAX_SEQUENCE_BYTES + 1)
    if len(raw) > MAX_SEQUENCE_BYTES:
        raise ValueError("motion sequence exceeds the 64 MiB local import limit")
    wire = json.loads(raw, parse_constant=reject_constant,
                      object_pairs_hook=unique_keys)
    expected = {"schema_version", "joint_names", "units", "axes", "source_id", "subject_id",
                "timestamps_us", "joints_3d", "valid_mask", "provenance"}
    if not isinstance(wire, dict) or set(wire) != expected:
        raise ValueError("unknown or missing sequence fields")
    if (wire["schema_version"] != SCHEMA_VERSION or wire["joint_names"] != list(JOINT_NAMES)
            or wire["units"] != "meters" or wire["axes"] != AXES):
        raise ValueError("unsupported schema, skeleton, units or axes")
    # Validate native integer/boolean types before conversion can silently coerce them.
    if not isinstance(wire["timestamps_us"], list) or any(type(t) is not int for t in wire["timestamps_us"]):
        raise ValueError("timestamps must be JSON integers")
    masks = wire["valid_mask"]
    if not isinstance(masks, list) or any(not isinstance(row, list) or
            any(type(value) is not bool for value in row) for row in masks):
        raise ValueError("valid_mask must contain JSON booleans")
    positions = wire["joints_3d"]
    if not isinstance(positions, list) or any(
            not isinstance(frame, list) or len(frame) != 17 or any(
                not isinstance(point, list) or len(point) != 3 or any(
                    type(value) not in {int, float} for value in point)
                for point in frame) for frame in positions):
        raise ValueError("joints_3d must contain native JSON numbers with shape (T,17,3)")
    try:
        sequence = PoseSequence(wire["source_id"], wire["subject_id"],
                                np.asarray(wire["timestamps_us"], dtype=np.int64),
                                np.asarray(wire["joints_3d"], dtype=np.float64),
                                np.asarray(masks, dtype=bool), wire["provenance"])
    except (TypeError, OverflowError) as error:
        raise ValueError("invalid sequence arrays") from error
    return sequence.validate()


def project_sequence(sequence, camera_rotation, camera_translation, focal_length=1.0):
    sequence.validate()
    rotation = np.asarray(camera_rotation, dtype=float)
    translation = np.asarray(camera_translation, dtype=float)
    if (rotation.shape != (3, 3) or not np.isfinite(rotation).all()
            or not np.allclose(rotation @ rotation.T, np.eye(3), atol=1e-6)
            or not np.isclose(np.linalg.det(rotation), 1.0, atol=1e-6)):
        raise ValueError("camera_rotation must be a proper orthonormal rotation")
    if translation.shape != (3,) or not np.isfinite(translation).all():
        raise ValueError("camera_translation must be a finite 3-vector in meters")
    if not np.isfinite(focal_length) or focal_length <= 0:
        raise ValueError("focal_length must be positive and finite")
    camera = np.asarray(sequence.joints_3d) @ rotation.T + translation
    valid = sequence.valid_mask & (camera[:, :, 2] > 1e-6)
    xy = np.zeros(camera.shape[:-1] + (2,), dtype=np.float64)
    xy[valid] = focal_length * camera[valid, :2] / camera[valid, 2, None]
    return xy, valid


def _source_tokens(sequence):
    tokens = ["source:" + sequence.source_id]
    raw_hash = sequence.provenance.get("amc_sha256")
    if raw_hash is not None:
        if (not isinstance(raw_hash, str) or len(raw_hash) != 64
                or any(c not in "0123456789abcdefABCDEF" for c in raw_hash)):
            raise ValueError("amc_sha256 must identify a raw source with 64 hexadecimal digits")
        tokens.append("amc:" + raw_hash.lower())
    return tokens


def validate_disjoint_splits(splits):
    seen = {}
    for name, sequences in splits.items():
        for sequence in sequences:
            sequence.validate()
            for token in _source_tokens(sequence):
                previous = seen.setdefault(token, name)
                if previous != name:
                    raise ValueError(f"original source {token!r} leaks across {previous}/{name}")


def split_sources(sequences, train_fraction=.8, validation_fraction=.1, seed=0):
    """Group all windows/views sharing original source_id before assigning a split.

    This is trial-independent, not a claim of person-independent evaluation.
    Small collections may have empty validation/test groups; callers must not
    silently present those as measured validation quality.
    """
    if not (0 < train_fraction < 1 and 0 <= validation_fraction < 1
            and train_fraction + validation_fraction < 1):
        raise ValueError("fractions must leave a positive held-out test fraction")
    sequences = list(sequences)
    parents = {}

    def representative(token):
        parents.setdefault(token, token)
        while parents[token] != token:
            parents[token] = parents[parents[token]]
            token = parents[token]
        return token

    # Union both caller IDs and immutable raw AMC hashes. Renaming an import or
    # making several projected views cannot place the same trial into a test set.
    for sequence in sequences:
        sequence.validate()
        tokens = _source_tokens(sequence)
        for token in tokens[1:]:
            roots = sorted([representative(tokens[0]), representative(token)])
            parents[roots[1]] = roots[0]
    grouped = {}
    for sequence in sequences:
        key = representative(_source_tokens(sequence)[0])
        grouped.setdefault(key, []).append(sequence)
    sources = sorted(grouped, key=lambda key: hashlib.sha256(f"{seed}:{key}".encode()).hexdigest())
    train_end = int(len(sources) * train_fraction)
    validation_end = train_end + int(len(sources) * validation_fraction)
    partitions = {"train": sources[:train_end], "validation": sources[train_end:validation_end],
                  "test": sources[validation_end:]}
    result = {name: [sequence for source in ids for sequence in grouped[source]]
              for name, ids in partitions.items()}
    validate_disjoint_splits(result)
    return result
