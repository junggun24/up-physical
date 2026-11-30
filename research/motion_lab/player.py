"""Build an offline, local-only video / inferred 3D character review package.

This does not change learned coordinates or claim calibrated anatomy. The neutral
GLB is retargeted only for display. No uploads, network requests or paid services.
"""
from __future__ import annotations

import hashlib
import json
import math
import os
from fractions import Fraction
from pathlib import Path
import shutil
import struct
import tempfile

from .data import JOINT_NAMES
from .video import validate_observations

MAX_JSON_BYTES = 32 * 1024 * 1024
MAX_FRAMES = 20_000
MAX_VIDEO_BYTES = 2 * 1024 * 1024 * 1024
MAX_DURATION_US = 600_000_000
THREE_FILES = ('build/three.module.js', 'build/three.core.js',
               'examples/jsm/loaders/GLTFLoader.js', 'examples/jsm/controls/OrbitControls.js',
               'examples/jsm/utils/BufferGeometryUtils.js', 'LICENSE', 'package.json')


def _diagnostic_summary(value, fields):
    """Bounded scalar summaries; per-frame reports stay in reconstruction.json."""
    if not isinstance(value, dict):
        return None

    def compact(item, depth=0):
        if item is None or type(item) in (bool, int, float):
            return item
        if isinstance(item, str):
            return item[:512]
        if isinstance(item, dict) and depth < 4:
            return {str(k)[:128]: compact(v, depth+1) for k, v in list(item.items())[:32]
                    if not str(k).startswith('per_frame') and not isinstance(v, list)}
        return None

    result = {key: compact(value[key]) for key in fields if key in value}
    if isinstance(value.get('segments'), list):
        result['segment_count'] = len(value['segments'])
    # Unknown/deep metadata must not make an otherwise valid player unservable.
    # Full provenance is retained unchanged in the separately copied source JSON.
    if len(json.dumps(result, ensure_ascii=False).encode()) > 8*1024:
        return {'summary_omitted': 'metadata exceeds compact manifest bound; see reconstruction.json'}
    return result


def _hash(path):
    digest = hashlib.sha256()
    total = 0
    with Path(path).open('rb') as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b''):
            total += len(block)
            if total > MAX_VIDEO_BYTES:
                raise ValueError('file grew beyond the 2 GiB hashing bound')
            digest.update(block)
    return digest.hexdigest()


def _read_json(path):
    with Path(path).open('rb') as handle:
        raw = handle.read(MAX_JSON_BYTES + 1)
    if len(raw) > MAX_JSON_BYTES:
        raise ValueError('player input exceeds 32 MiB')
    def reject(value):
        raise ValueError('nonfinite JSON is not permitted')
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError('duplicate JSON key')
            result[key] = value
        return result
    result = json.loads(raw, parse_constant=reject, object_pairs_hook=unique)
    if not isinstance(result, dict):
        raise ValueError('input must be a JSON object')
    return result, hashlib.sha256(raw).hexdigest()


def _integer(value, description, minimum=0):
    if type(value) is not int or value < minimum:
        raise ValueError(description + ' must be an integer in range')
    return value


def _points(value, width, name):
    if (not isinstance(value, list) or len(value) != len(JOINT_NAMES) or
        any(not isinstance(row, list) or len(row) != width or any(
            type(v) not in (int, float) or not math.isfinite(v) for v in row) for row in value)):
        raise ValueError(name + ' has invalid shape or nonfinite coordinates')


def _validate(reconstruction, observations, observations_sha256, video_path):
    validate_observations(observations)
    if reconstruction.get('schema_version') != 'motion-lab-reconstruction-v1':
        raise ValueError('unsupported reconstruction schema')
    method = reconstruction.get('reconstruction_method', 'tcn_only')
    if method not in {'tcn_only', 'tcn_2d_bone_constraints'}:
        raise ValueError('unknown reconstruction method; result provenance is required')
    if method == 'tcn_2d_bone_constraints' and not isinstance(reconstruction.get('constraints'), dict):
        raise ValueError('constraint-assisted result must describe its non-TCN constraints')
    if observations.get('coordinate_space') != 'image_normalized_x_right_y_down':
        raise ValueError('unknown image observation coordinate convention')
    if observations.get('schema_version') != 'motion-lab-observations-v1':
        raise ValueError('unsupported observation schema')
    for doc in (reconstruction, observations):
        if doc.get('joint_names') != list(JOINT_NAMES):
            raise ValueError('player requires the exact 17-joint research skeleton')
    if reconstruction.get('coordinate_space') != 'root_relative_camera_x_right_y_up_z_toward_scene' or reconstruction.get('units') != 'meters_estimated':
        raise ValueError('unknown reconstruction coordinates or units')
    source = observations.get('source')
    if not isinstance(source, dict) or reconstruction.get('source') != source:
        raise ValueError('reconstruction and observations refer to different sources')
    if source.get('sha256') != _hash(video_path):
        raise ValueError('video SHA-256 does not match observations')
    if type(source.get('first_video_pts_us')) is not int:
        raise ValueError('source PTS origin is required')
    for key in ('display_width', 'display_height'):
        _integer(source.get(key), key, 1)
    if reconstruction.get('observations_sha256') != observations_sha256:
        raise ValueError('reconstruction does not match observation file SHA-256')
    span = observations.get('range')
    if not isinstance(span, dict) or reconstruction.get('range') != span:
        raise ValueError('reconstruction and observation ranges differ')
    start = _integer(span.get('start_us'), 'range.start_us')
    duration = _integer(span.get('duration_us'), 'range.duration_us', 1)
    if duration > MAX_DURATION_US or reconstruction.get('duration_us') != duration:
        raise ValueError('duration differs or exceeds ten-minute review bound')
    if span.get('origin_source_time_us') != start:
        raise ValueError('unsupported clip-to-source clock mapping')
    frames, original = reconstruction.get('frames'), observations.get('frames')
    if (not isinstance(frames, list) or not 1 <= len(frames) <= MAX_FRAMES or
            not isinstance(original, list) or len(frames) != len(original)):
        raise ValueError('frame count differs or exceeds review bound')
    last = -1
    for frame, observed_frame in zip(frames, original):
        if not isinstance(frame, dict) or not isinstance(observed_frame, dict):
            raise ValueError('invalid frame')
        time = _integer(frame.get('timestamp_us'), 'timestamp_us')
        source_time = _integer(frame.get('source_time_us'), 'source_time_us')
        pts = frame.get('source_pts')
        base = frame.get('time_base')
        if (type(pts) is not int or not isinstance(base, list) or len(base) != 2
                or any(type(x) is not int or x <= 0 for x in base)):
            raise ValueError('original source PTS / time base required')
        normalized_pts = round(Fraction(pts * base[0] * 1_000_000, base[1])) - source['first_video_pts_us']
        if abs(normalized_pts - source_time) > 1:
            raise ValueError('source PTS and video-relative source time disagree')
        if time <= last or time >= duration or source_time != start + time:
            raise ValueError('nonmonotonic, out-of-range or misaligned source time')
        last = time
        for key in ('timestamp_us', 'source_time_us', 'source_pts', 'time_base'):
            if frame.get(key) != observed_frame.get(key):
                raise ValueError('reconstruction and observation PTS differ')
        for reconstruction_key, observation_key in (('observation_xy', 'xy'), ('observation_confidence', 'confidence'), ('observed', 'observed')):
            if frame.get(reconstruction_key) != observed_frame.get(observation_key):
                raise ValueError('reconstruction and original 2D observations differ')
        status = frame.get('status')
        if status not in {'inferred', 'missing', 'insufficient_observations'}:
            raise ValueError('unknown inference status')
        if frame.get('observation_status') != observed_frame['status']:
            raise ValueError('reconstruction changed the original observation status')
        if status == 'inferred':
            original_mask = observed_frame['observed']
            if not (observed_frame['status'] == 'observed' and original_mask[0] and original_mask[8]
                    and sum(original_mask) >= 6):
                raise ValueError('inferred 3D pose lacks eligible original torso observations')
            _points(frame.get('joints_3d'), 3, 'joints_3d')
        elif frame.get('joints_3d') is not None:
            raise ValueError('missing frames must not contain a substitute 3D pose')
        _points(frame.get('observation_xy'), 2, 'observation_xy')
        mask, confidence = frame.get('observed'), frame.get('observation_confidence')
        if not isinstance(mask, list) or len(mask) != 17 or any(type(x) is not bool for x in mask):
            raise ValueError('observed must contain 17 booleans')
        if (not isinstance(confidence, list) or len(confidence) != 17 or
            any(type(x) not in (float, int) or not math.isfinite(x) or not 0 <= x <= 1 for x in confidence)):
            raise ValueError('observation confidence must be finite in [0,1]')


def _check_glb(path):
    with path.open('rb') as handle:
        header = handle.read(20)
        if len(header) != 20:
            raise ValueError('invalid GLB header')
        magic, version, total, size, kind = struct.unpack('<IIIII', header)
        if magic != 0x46546c67 or version != 2 or total != path.stat().st_size or kind != 0x4e4f534a or size > 8*1024*1024:
            raise ValueError('unsupported GLB container')
        document = json.loads(handle.read(size))
    if document.get('extensionsRequired'):
        raise ValueError('GLB requires optional runtime decoders')
    for collection in ('buffers', 'images'):
        if any('uri' in item for item in document.get(collection, [])):
            raise ValueError('GLB must embed all buffers and images; external URIs rejected')


def build_player(reconstruction_path, observations_path, video_path, output_dir, *, three_root, athlete_path):
    """Publish a new package directory and return its index.html; never overwrite.

    Serve this directory on loopback HTTP; ES modules and video should not be
    opened via file://. Copies immutable inputs, including the source video.
    """
    reconstruction_path, observations_path, video_path = map(Path, (reconstruction_path, observations_path, video_path))
    output_dir, three_root, athlete_path = map(Path, (output_dir, three_root, athlete_path))
    if output_dir.exists() or output_dir.is_symlink():
        raise FileExistsError('player output directory already exists')
    if not video_path.is_file() or not 0 < video_path.stat().st_size <= MAX_VIDEO_BYTES:
        raise ValueError('video must be a local file no larger than 2 GiB')
    if not athlete_path.is_file() or not 0 < athlete_path.stat().st_size <= 32*1024*1024:
        raise ValueError('athlete GLB must be a local file no larger than 32 MiB')
    for name in THREE_FILES:
        if not (three_root/name).is_file() or (three_root/name).stat().st_size > 8*1024*1024:
            raise ValueError('missing or oversized local three.js dependency: ' + name)
    reconstructed, reconstruction_sha256 = _read_json(reconstruction_path)
    observations, observations_sha256 = _read_json(observations_path)
    _validate(reconstructed, observations, observations_sha256, video_path)
    _check_glb(athlete_path)
    payload = json.dumps(reconstructed, allow_nan=False, ensure_ascii=True, separators=(',', ':'))
    payload = payload.replace('&', r'\u0026').replace('<', r'\u003c').replace('>', r'\u003e')
    template = Path(__file__).with_suffix('.html').read_text()
    if template.count('__RECONSTRUCTION_JSON__') != 1:
        raise RuntimeError('player template placeholder is invalid')
    html = template.replace('__RECONSTRUCTION_JSON__', payload)
    output_dir.parent.mkdir(parents=True, exist_ok=True)
    temporary = Path(tempfile.mkdtemp(prefix='.' + output_dir.name + '-', dir=output_dir.parent))
    try:
        for name in THREE_FILES:
            target = temporary/'vendor/three'/name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(three_root/name, target)
        for source, name in ((reconstruction_path, 'reconstruction.json'), (observations_path, 'observations.json'),
                             (video_path, 'video.mp4'), (athlete_path, 'athlete.glb')):
            shutil.copyfile(source, temporary/name)
        if (_hash(temporary/'video.mp4') != reconstructed['source']['sha256'] or
                _hash(temporary/'observations.json') != reconstructed['observations_sha256'] or
                _hash(temporary/'reconstruction.json') != reconstruction_sha256):
            raise ValueError('input changed while copying; package not published')
        manifest = {'schema_version': 'motion-lab-player-v1', 'source_sha256': reconstructed['source']['sha256'],
                    'reconstruction_method': reconstructed.get('reconstruction_method', 'tcn_only'),
                    'constraints': _diagnostic_summary(reconstructed.get('constraints'), (
                        'method', 'camera', 'metric_scale_known', 'depth_accuracy_validated',
                        'diagnostic_gates', 'diagnostic_gates_pass', 'gate_scope', 'before', 'after',
                        'world_translation_recovered', 'missing_frames_filled',
                        'raw_reconstruction_sha256', 'implementation_sha256')),
                    'quality_diagnostics': _diagnostic_summary(reconstructed.get('quality_diagnostics'), (
                        'schema_version', 'status', 'passed', 'accuracy_certified', 'thresholds',
                        'gates', 'motion', 'reprojection', 'anatomy', 'camera_assumptions')),
                    'full_diagnostics': 'reconstruction.json',
                    'quality_scope': 'observation and anatomy consistency only; independent 3D accuracy unvalidated',
                    'observations_sha256': reconstructed['observations_sha256'],
                    'reconstruction_sha256': _hash(temporary/'reconstruction.json'),
                    'athlete_sha256': _hash(temporary/'athlete.glb'),
                    'three_version': json.loads((three_root/'package.json').read_text()).get('version'),
                    'runtime_network': 'local package files only; serve over loopback HTTP',
                    'character': 'MakeHuman CC0 base / Court Athlete neutral display rig',
                    'display_fit_changes_raw_reconstruction': False,
                    'display_fit': {'torso_basis': 'trunk-up prioritized; lateral projected perpendicular',
                                    'minimum_projected_lateral_length': 0.004,
                                    'limbs': 'authored lengths with model-directed bone axes',
                                    'joint_twist': 'display convention, not measured'},
                    'limitations': ['3D positions are learned estimates, not measurements',
                                    'Authored body proportions and joint twist are display conventions',
                                    'Hands, shoes, ground contact and world travel are not reconstructed'],
                    'files': {name: _hash(temporary/name) for name in ('index.html',) if (temporary/name).exists()}}
        (temporary/'index.html').write_text(html)
        manifest['files']['index.html'] = _hash(temporary/'index.html')
        manifest_json = json.dumps(manifest, indent=2, ensure_ascii=False) + '\n'
        if len(manifest_json.encode()) > 64*1024:
            raise ValueError('player manifest exceeds the local server 64 KiB bound')
        (temporary/'manifest.json').write_text(manifest_json)
        (temporary/'NOTICE.txt').write_text('three.js: bundled MIT license in vendor/three/LICENSE.\n'
            'Court Athlete: MakeHuman hm08 CC0 base mesh, skeleton and weights; authored sports clothing and display corrective shapes.\n'
            'Source asset documentation: up-physical/pipeline/athlete.md. Source video rights remain with their owner; no upload occurs.\n')
        if output_dir.exists() or output_dir.is_symlink():
            raise FileExistsError('output appeared during packaging')
        os.rename(temporary, output_dir)
    finally:
        if temporary.exists():
            shutil.rmtree(temporary)
    return output_dir/'index.html'
