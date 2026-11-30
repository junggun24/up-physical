"""Local video -> image-space observations only, using decoded presentation times.

No MediaPipe depth or world landmarks are read. Derived pelvis/spine/neck/head
points are explicit 2D proxies, not anatomical measurements or 3D supervision.
"""
from fractions import Fraction
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

import numpy as np

from .data import JOINT_NAMES

SCHEMA_VERSION = "motion-lab-observations-v1"
COORDINATE_SPACE = "image_normalized_x_right_y_down"
MAX_OBSERVATION_BYTES = 64 * 1024 * 1024
MAX_FRAMES = 3600
MAX_DECODED_FRAMES = 300_000
MAX_SOURCE_BYTES = 4 * 1024 ** 3
MAPPING_NAME = "mediapipe33_to_motionlab17-v1"


def _number(value, name, minimum=None, maximum=None):
    if type(value) not in {int, float} or not math.isfinite(value):
        raise ValueError(f"{name} must be a finite native number")
    if minimum is not None and value < minimum or maximum is not None and value > maximum:
        raise ValueError(f"{name} is outside its supported range")
    return value


def _integer(value, name, minimum=None, maximum=None):
    if type(value) is not int:
        raise ValueError(f"{name} must be a native integer")
    return int(_number(value, name, minimum, maximum))


def pts_to_us(pts, time_base):
    if type(pts) is not int or time_base is None:
        raise ValueError("decoded frame PTS and time base are required")
    base = Fraction(time_base)
    if base <= 0:
        raise ValueError("frame time base must be positive")
    return round(pts * base * 1_000_000)


class FrameSampler:
    """Keep actual PTS samples at most max_fps, never invent resampled timestamps."""
    def __init__(self, max_fps):
        self.max_fps = _number(max_fps, "max_fps", 1, 60)
        self.last_us = None
        self.previous_us = None

    def accept(self, timestamp_us):
        _integer(timestamp_us, "sample timestamp", 0)
        if self.previous_us is not None and timestamp_us <= self.previous_us:
            raise ValueError("decoded presentation times must strictly increase")
        self.previous_us = timestamp_us
        # PTS is rounded to integral microseconds: an exact 1/30s interval can
        # become 33,333us. A one-microsecond tolerance preserves those samples
        # rather than accidentally dropping every other nominal 30fps frame.
        if self.last_us is None or (timestamp_us - self.last_us + 1) * self.max_fps >= 1_000_000:
            self.last_us = timestamp_us
            return True
        return False


def map_landmarks(raw_landmarks, min_confidence=.5):
    """Map normalized image points to 17 joints; invalid coordinates are zero placeholders."""
    threshold = _number(min_confidence, "min_confidence", 0, 1)
    if not isinstance(raw_landmarks, list) or len(raw_landmarks) != 33:
        raise ValueError("exactly 33 image landmarks required")
    coordinates, scores, eligible = [], [], []
    for landmark in raw_landmarks:
        if not isinstance(landmark, dict) or set(landmark) != {"x", "y", "visibility", "presence"}:
            raise ValueError("raw image landmark fields must be x/y/visibility/presence only")
        x, y = _number(landmark["x"], "x"), _number(landmark["y"], "y")
        score = min(_number(landmark["visibility"], "visibility", 0, 1),
                    _number(landmark["presence"], "presence", 0, 1))
        coordinates.append(np.array([x, y]))
        scores.append(score)
        eligible.append(score >= threshold and 0 <= x <= 1 and 0 <= y <= 1)

    def weighted(ids, weights=None):
        if weights is None:
            weights = [1 / len(ids)] * len(ids)
        return (sum((coordinates[i] * weight for i, weight in zip(ids, weights)), np.zeros(2)),
                min(scores[i] for i in ids), all(eligible[i] for i in ids))

    head_ids = [7, 8] if eligible[7] and eligible[8] else [0]
    head, head_score, head_valid = weighted(head_ids)
    pelvis, pelvis_score, pelvis_valid = weighted([23, 24])
    thorax, thorax_score, thorax_valid = weighted([11, 12])
    derived = {
        0: (pelvis, pelvis_score, pelvis_valid),
        7: ((pelvis + thorax) / 2, min(pelvis_score, thorax_score), pelvis_valid and thorax_valid),
        8: (thorax, thorax_score, thorax_valid),
        9: (.75 * thorax + .25 * head, min(thorax_score, head_score), thorax_valid and head_valid),
        10: (head, head_score, head_valid),
    }
    direct = {1: 24, 2: 26, 3: 28, 4: 23, 5: 25, 6: 27,
              11: 11, 12: 13, 13: 15, 14: 12, 15: 14, 16: 16}
    xy, confidence, observed = [], [], []
    for index in range(17):
        point, score, valid = derived[index] if index in derived else weighted([direct[index]])
        valid = bool(valid and np.isfinite(point).all() and np.all((point >= 0) & (point <= 1)))
        xy.append(point.tolist() if valid else [0., 0.])
        confidence.append(float(score))
        observed.append(valid)
    return xy, confidence, observed


def resolve_rotation(stream_metadata):
    """Return quarter-turn degrees CCW to apply to decoded RGB pixels.

    ffprobe DISPLAYMATRIX rotation is CCW; legacy rotate tags use clockwise.
    Non-quarter rotations, mirrors, shear and display translation are rejected.
    """
    rotation = None
    matrix_rotation = None
    for side in stream_metadata.get("side_data_list", []):
        if "rotation" in side:
            value = _number(side["rotation"], "display rotation")
            if rotation is not None and not math.isclose(rotation, value, abs_tol=.01):
                raise ValueError("conflicting display rotation metadata")
            rotation = value
        if "displaymatrix" in side:
            values = []
            for line in side["displaymatrix"].strip().splitlines():
                if ":" in line:
                    values.extend(int(v) for v in re.findall(r"-?\d+", line.split(":", 1)[1]))
            if len(values) != 9:
                raise ValueError("unsupported display matrix")
            matrix = np.asarray(values, dtype=float).reshape(3, 3)
            axes = matrix[:2, :2] / 65536
            if (not np.allclose(axes @ axes.T, np.eye(2), atol=1e-4)
                    or not np.isclose(np.linalg.det(axes), 1, atol=1e-4)
                    or np.any(matrix[:2, 2] != 0) or np.any(matrix[2, :2] != 0)
                    or matrix[2, 2] != 1073741824):
                raise ValueError("mirrored/scaled/sheared display transforms are unsupported")
            matrix_rotation = math.degrees(math.atan2(axes[1, 0], axes[0, 0]))
    if matrix_rotation is not None:
        if rotation is not None and not math.isclose((rotation - matrix_rotation + 180) % 360 - 180, 0, abs_tol=.01):
            raise ValueError("rotation angle contradicts display matrix")
        rotation = matrix_rotation
    tag = stream_metadata.get("tags", {}).get("rotate")
    if rotation is None:
        try:
            rotation = -float(tag) if tag is not None else 0.
        except (ValueError, TypeError) as error:
            raise ValueError("invalid legacy rotation metadata") from error
    _number(rotation, "display rotation")
    quarter_turns = round(rotation / 90)
    if not math.isclose(rotation, quarter_turns * 90, abs_tol=.01):
        raise ValueError("only quarter-turn display rotation is supported")
    return int((quarter_turns * 90 + 180) % 360 - 180)


def _validate_parameters(start_seconds, duration_seconds, max_fps, max_side, min_confidence):
    _number(start_seconds, "start_seconds", 0, 3600)
    _number(duration_seconds, "duration_seconds", .01, 60)
    _number(max_fps, "max_fps", 1, 60)
    _integer(max_side, "max_side", 128, 1920)
    _number(min_confidence, "min_confidence", 0, 1)


def validate_requested_range(metadata, start_seconds, duration_seconds):
    """Fail before inference when a complete requested interval cannot be confirmed.

    This research extractor does not silently clip a request at EOF. It requires
    a positive video-stream duration reported by ffprobe. No PTS is invented to
    fill the tail; callers can explicitly request a shorter valid interval.
    """
    _number(start_seconds, "start_seconds", 0, 3600)
    _number(duration_seconds, "duration_seconds", .01, 60)
    try:
        if type(metadata.get("duration_ts")) is int and metadata.get("time_base"):
            duration = metadata["duration_ts"] * Fraction(metadata["time_base"])
        elif metadata.get("duration") not in {None, "N/A"}:
            duration = Fraction(str(metadata["duration"]))
        else:
            raise ValueError("video stream duration is unknown; use a source with explicit duration metadata")
    except (ValueError, TypeError, ZeroDivisionError) as error:
        raise ValueError("video stream duration must be explicit, positive and finite") from error
    if duration <= 0:
        raise ValueError("video stream duration must be positive")
    requested_end = Fraction(str(start_seconds)) + Fraction(str(duration_seconds))
    if requested_end > duration + Fraction(1, 1_000_000):
        raise ValueError(f"requested range ends at {float(requested_end):.6f}s, which exceeds video stream duration {float(duration):.6f}s; request a shorter duration")
    return round(duration * 1_000_000)


def validate_observations(wire):
    expected = {"schema_version", "joint_names", "coordinate_space", "source", "model", "decoder",
                "range", "parameters", "mapping", "frames"}
    if not isinstance(wire, dict) or set(wire) != expected:
        raise ValueError("unknown/missing observation fields")
    if (wire["schema_version"] != SCHEMA_VERSION or wire["joint_names"] != list(JOINT_NAMES)
            or wire["coordinate_space"] != COORDINATE_SPACE):
        raise ValueError("unsupported observation schema, joints or image coordinates")
    for key in ["source", "model", "decoder", "range", "parameters", "mapping"]:
        if not isinstance(wire[key], dict):
            raise ValueError(f"{key} must be an object")
    source, params, span = wire["source"], wire["parameters"], wire["range"]
    for owner in [source, wire["model"]]:
        digest = owner.get("sha256")
        if not isinstance(digest, str) or re.fullmatch(r"[0-9a-f]{64}", digest) is None:
            raise ValueError("source/model SHA256 required")
    for key in ["width", "height", "display_width", "display_height"]:
        _integer(source.get(key), key, 1, 8192)
    if source.get("rotation_degrees") not in {0, 90, -90, -180, 180} or type(source.get("rotation_degrees")) is not int:
        raise ValueError("explicit quarter-turn rotation required")
    if source.get("rotation_convention") != "counterclockwise_applied_to_decoded_rgb":
        raise ValueError("unknown rotation convention")
    swapped = abs(source["rotation_degrees"]) == 90
    expected_size = (source["height"], source["width"]) if swapped else (source["width"], source["height"])
    if (source["display_width"], source["display_height"]) != expected_size:
        raise ValueError("display dimensions do not match rotation")
    first_pts_us = _integer(source.get("first_video_pts_us"), "first_video_pts_us")
    start_us = _integer(span.get("start_us"), "start_us", 0, 3_600_000_000)
    duration_us = _integer(span.get("duration_us"), "duration_us", 10_000, 60_000_000)
    if span.get("origin_source_time_us") != start_us or type(span.get("origin_source_time_us")) is not int:
        raise ValueError("clip origin must equal requested video-relative start")
    _validate_parameters(start_us / 1e6, duration_us / 1e6, params.get("max_fps"),
                         params.get("max_side"), params.get("min_confidence"))
    if wire["mapping"].get("name") != MAPPING_NAME:
        raise ValueError("unsupported 33-to-17 mapping")
    frames = wire["frames"]
    if not isinstance(frames, list) or not 1 <= len(frames) <= MAX_FRAMES:
        raise ValueError("observation frame count outside bounds")
    previous = -1
    expected_frame_keys = {"timestamp_us", "source_time_us", "source_pts", "time_base", "status",
                           "detected_people", "xy", "confidence", "observed", "raw_landmarks"}
    for frame in frames:
        if not isinstance(frame, dict) or set(frame) != expected_frame_keys:
            raise ValueError("unknown/missing observation frame fields")
        timestamp = _integer(frame["timestamp_us"], "timestamp_us", 0, duration_us - 1)
        if timestamp <= previous:
            raise ValueError("frame times must strictly increase")
        previous = timestamp
        source_time = _integer(frame["source_time_us"], "source_time_us", start_us)
        if source_time != start_us + timestamp:
            raise ValueError("clip-local and video-relative timestamps disagree")
        base = frame["time_base"]
        if not isinstance(base, list) or len(base) != 2:
            raise ValueError("frame time_base must be [numerator,denominator]")
        numerator, denominator = [_integer(value, "time_base", 1) for value in base]
        if pts_to_us(frame["source_pts"], Fraction(numerator, denominator)) - first_pts_us != source_time:
            raise ValueError("decoded PTS was relabeled")
        count = _integer(frame["detected_people"], "detected_people", 0, 2)
        status = "missing" if count == 0 else "observed" if count == 1 else "ambiguous"
        if frame["status"] != status:
            raise ValueError("status contradicts detection count")
        xy, confidence, observed = frame["xy"], frame["confidence"], frame["observed"]
        if not all(isinstance(value, list) and len(value) == 17 for value in [xy, confidence, observed]):
            raise ValueError("17 image observations required")
        for point, score, valid in zip(xy, confidence, observed):
            if not isinstance(point, list) or len(point) != 2 or type(valid) is not bool:
                raise ValueError("invalid image point or observed mask")
            for value in point:
                _number(value, "normalized image coordinate", 0, 1)
            _number(score, "confidence", 0, 1)
        if count == 1:
            mapped = map_landmarks(frame["raw_landmarks"], params["min_confidence"])
        else:
            if frame["raw_landmarks"] is not None:
                raise ValueError("ambiguous/missing frames cannot select a pose")
            mapped = ([[0., 0.]] * 17, [0.] * 17, [False] * 17)
        if (not np.allclose(xy, mapped[0], atol=1e-10, rtol=0)
                or not np.allclose(confidence, mapped[1], atol=1e-10, rtol=0)
                or observed != mapped[2]):
            raise ValueError("mapped image observations do not match original landmarks")
    return wire


def save_observations(wire, output_path):
    validate_observations(wire)
    raw = (json.dumps(wire, allow_nan=False, separators=(",", ":")) + "\n").encode()
    if len(raw) > MAX_OBSERVATION_BYTES:
        raise ValueError("observation file exceeds 64 MiB")
    path = Path(output_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix=f".{path.name}.", suffix=".tmp", delete=False) as handle:
            temporary = Path(handle.name)
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        os.link(temporary, path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def load_observations(path):
    with Path(path).open("rb") as handle:
        raw = handle.read(MAX_OBSERVATION_BYTES + 1)
    if len(raw) > MAX_OBSERVATION_BYTES:
        raise ValueError("observation file exceeds 64 MiB")
    def reject_constant(value):
        raise ValueError(f"invalid JSON constant {value}")
    def unique_keys(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"duplicate JSON key {key}")
            result[key] = value
        return result
    wire = json.loads(raw, parse_constant=reject_constant, object_pairs_hook=unique_keys)
    return validate_observations(wire)


def _sha256(path, limit):
    if not path.is_file() or path.stat().st_size > limit:
        raise ValueError("source/model missing or outside local size bound")
    digest = hashlib.sha256()
    total = 0
    with path.open("rb") as handle:
        while block := handle.read(1024 * 1024):
            total += len(block)
            if total > limit:
                raise ValueError("source/model grew beyond the local size bound")
            digest.update(block)
    return digest.hexdigest()


def _probe_video(path):
    executable = shutil.which("ffprobe")
    if executable is None:
        raise RuntimeError("ffprobe is required to resolve video display orientation")
    result = subprocess.run([executable, "-v", "error", "-select_streams", "v:0", "-show_streams",
                             "-of", "json", str(path)], check=True, capture_output=True, text=True, timeout=30)
    streams = json.loads(result.stdout).get("streams", [])
    if len(streams) != 1:
        raise ValueError("one selected video stream is required")
    metadata = streams[0]
    if metadata.get("sample_aspect_ratio", "1:1") not in {"1:1", "0:1", "N/A"}:
        raise ValueError("non-square sample aspect ratios are not supported")
    if metadata.get("color_transfer") in {"smpte2084", "arib-std-b67"}:
        raise ValueError("HDR inputs require explicit SDR conversion before this research extractor")
    return metadata


def extract_video_2d(video_path, model_path, output_path, *, start_seconds=0,
                     duration_seconds=10, max_fps=30, max_side=960, min_confidence=.5):
    """Extract at most 60 seconds locally with a CPU Full PoseLandmarker.

    The output is image-space input for the independently trained 3D model,
    never a ground-truth label. At least one single-person frame must exist.
    """
    _validate_parameters(start_seconds, duration_seconds, max_fps, max_side, min_confidence)
    output_path = Path(output_path)
    if output_path.exists():
        raise FileExistsError(output_path)
    source, model = Path(video_path), Path(model_path)
    if not source.is_file() or not 0 < source.stat().st_size <= MAX_SOURCE_BYTES:
        raise ValueError("source missing or outside local size bound")
    metadata = _probe_video(source)
    stream_duration_us = validate_requested_range(metadata, start_seconds, duration_seconds)
    rotation = resolve_rotation(metadata)
    width = _integer(metadata.get("width"), "video width", 1, 8192)
    height = _integer(metadata.get("height"), "video height", 1, 8192)
    if width * height > 16_777_216:
        raise ValueError("decoded frame is outside the 16 megapixel local bound")
    source_hash = _sha256(source, MAX_SOURCE_BYTES)
    model_hash = _sha256(model, 64 * 1024 * 1024)
    display_width, display_height = (height, width) if abs(rotation) == 90 else (width, height)
    # Optional inference dependencies stay lazy so contract tests need neither library.
    import av
    import mediapipe as mp
    from mediapipe.tasks import python as mp_python
    from mediapipe.tasks.python import vision
    options = vision.PoseLandmarkerOptions(
        base_options=mp_python.BaseOptions(model_asset_path=str(model), delegate=mp_python.BaseOptions.Delegate.CPU),
        running_mode=vision.RunningMode.VIDEO, num_poses=2,
        min_pose_detection_confidence=.5, min_pose_presence_confidence=.5,
        min_tracking_confidence=.5, output_segmentation_masks=False)
    start_us, duration_us = round(start_seconds * 1_000_000), round(duration_seconds * 1_000_000)
    frames, first_pts_us, previous_pts_us = [], None, None
    sampler = FrameSampler(max_fps)
    decoded = 0
    with av.open(str(source)) as container, vision.PoseLandmarker.create_from_options(options) as detector:
        if not container.streams.video:
            raise ValueError("source contains no video")
        for frame in container.decode(container.streams.video[0]):
            decoded += 1
            if decoded > MAX_DECODED_FRAMES:
                raise ValueError("decode traversal exceeds the local frame limit")
            absolute_us = pts_to_us(frame.pts, frame.time_base)
            if previous_pts_us is not None and absolute_us <= previous_pts_us:
                raise ValueError("decoded presentation times do not strictly increase")
            previous_pts_us = absolute_us
            if first_pts_us is None:
                first_pts_us = absolute_us
            source_us = absolute_us - first_pts_us
            if source_us < start_us:
                continue
            if source_us >= start_us + duration_us:
                break
            if not sampler.accept(source_us):
                continue
            if len(frames) >= MAX_FRAMES:
                raise ValueError("too many sampled frames")
            if (frame.width, frame.height) != (width, height):
                raise ValueError("video resolution changed during extraction")
            scale = min(1., max_side / max(width, height))
            rgb = frame.reformat(width=max(1, round(width * scale)), height=max(1, round(height * scale)),
                                 format="rgb24").to_ndarray()
            if rotation:
                rgb = np.rot90(rgb, rotation // 90)
            image = mp.Image(image_format=mp.ImageFormat.SRGB, data=np.ascontiguousarray(rgb))
            result = detector.detect_for_video(image, (source_us - start_us) // 1000)
            people = len(result.pose_landmarks)
            if people > 2:
                raise ValueError("detector exceeded requested pose count")
            raw = None
            xy, confidence, observed = [[0., 0.] for _ in range(17)], [0.] * 17, [False] * 17
            if people == 1:
                raw = [{"x": float(point.x), "y": float(point.y),
                        "visibility": float(point.visibility) if point.visibility is not None else 0.,
                        "presence": float(point.presence) if point.presence is not None else 0.}
                       for point in result.pose_landmarks[0]]
                xy, confidence, observed = map_landmarks(raw, min_confidence)
            frames.append({
                "timestamp_us": source_us - start_us, "source_time_us": source_us,
                "source_pts": int(frame.pts), "time_base": [frame.time_base.numerator, frame.time_base.denominator],
                "status": "missing" if people == 0 else "observed" if people == 1 else "ambiguous",
                "detected_people": people, "xy": xy, "confidence": confidence,
                "observed": observed, "raw_landmarks": raw})
    if not frames or not any(frame["status"] == "observed" and any(frame["observed"]) for frame in frames):
        raise ValueError("no unambiguous image-space person observations in the requested range")
    wire = {
        "schema_version": SCHEMA_VERSION, "joint_names": list(JOINT_NAMES),
        "coordinate_space": COORDINATE_SPACE,
        "source": {"sha256": source_hash, "file_name": source.name, "width": width, "height": height,
                   "display_width": display_width, "display_height": display_height,
                   "rotation_degrees": rotation, "rotation_convention": "counterclockwise_applied_to_decoded_rgb",
                   "first_video_pts_us": first_pts_us, "sample_aspect_ratio": metadata.get("sample_aspect_ratio", "unknown_assumed_square"),
                   "stream_duration_us": stream_duration_us,
                   "color_transfer": metadata.get("color_transfer", "unspecified"),
                   "display_metadata": {key: metadata[key] for key in ["tags", "side_data_list"] if key in metadata}},
        "model": {"sha256": model_hash, "file_name": model.name, "name": "MediaPipe PoseLandmarker",
                  "mediapipe_version": mp.__version__, "delegate": "CPU", "num_poses": 2},
        "decoder": {"name": "PyAV", "version": av.__version__, "pts_policy": "frame.pts * frame.time_base"},
        "range": {"start_us": start_us, "duration_us": duration_us, "origin_source_time_us": start_us},
        "parameters": {"max_fps": max_fps, "max_side": max_side, "min_confidence": min_confidence},
        "mapping": {"name": MAPPING_NAME, "direct": {"right_hip": 24, "right_knee": 26,
                    "right_ankle": 28, "left_hip": 23, "left_knee": 25, "left_ankle": 27,
                    "left_shoulder": 11, "left_elbow": 13, "left_wrist": 15,
                    "right_shoulder": 12, "right_elbow": 14, "right_wrist": 16},
                    "derived": {"pelvis": "mean(image23,image24)", "thorax": "mean(image11,image12)",
                    "spine": "mean(pelvis,thorax)", "head": "mean(ears7,8) if eligible; otherwise nose0",
                    "neck": "0.75*thorax+0.25*head; display/input proxy, not anatomical measurement"},
                    "confidence": "minimum visibility and presence of all contributing landmarks",
                    "missing": "xy zero placeholders with observed=false; raw out-of-frame points retained unclamped",
                    "identity_policy": "single detected pose only; no cross-frame identity guarantee",
                    "label_role": "estimated 2D model input only; no 3D supervision"},
        "frames": frames}
    save_observations(wire, output_path)
    return wire
