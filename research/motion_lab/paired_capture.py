"""Explicit local RGB/3D correspondence audit, not an absolute 3D accuracy test.

Initial camera support is upright SDR, square pixels, a rectified pinhole and
fixed extrinsics. No camera/clock fitting or automatic policy tuning occurs.
Video times are absolute decoded PTS, never frame_index / assumed_fps.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
from fractions import Fraction
import hashlib
import json
import math
from pathlib import Path

import numpy as np

from .capture_manifest import audit_manifest, load_manifest, _asset_path, _hash_file
from .data import AXES, JOINT_NAMES, PoseSequence, load_sequence

SCHEMA = 'motion-lab-paired-capture-v1'
CORE_JOINTS = (1,2,3,4,5,6,7,8,11,12,13,14,15,16)
MAX_VIDEO_BYTES = 512 * 1024 * 1024
MAX_FRAMES = 6000


def _keys(value, expected, name):
    if not isinstance(value, dict) or set(value) != set(expected):
        raise ValueError(f'{name}: unknown or missing fields')


def _text(value):
    return isinstance(value, str) and bool(value.strip()) and value == value.strip()


def _number(value, name, low=None, high=None):
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ValueError(f'{name} must be finite numeric')
    if (low is not None and value < low) or (high is not None and value > high):
        raise ValueError(f'{name} outside supported range')
    return value


def _array(value, shape, name):
    array = np.asarray(value)
    if (array.shape != shape or array.dtype.kind not in 'fiu'
            or not np.isfinite(array).all()):
        raise ValueError(f'{name} must be finite numeric shape {shape}')
    # Reject booleans mixed with native numbers before float coercion.
    if any(isinstance(x, (bool, np.bool_)) for x in np.asarray(value, dtype=object).flat):
        raise ValueError(f'{name} cannot contain booleans')
    return array.astype(np.float64)


def _digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':'),
                                     allow_nan=False).encode()).hexdigest()


def validate_calibration(value):
    _keys(value, ('schema_version','image_size','world_axes','camera_axes','K',
                  'R_world_to_camera','t_world_to_camera_m','distortion'), 'calibration')
    if (value['schema_version'] != 'motion-lab-pinhole-calibration-v1'
            or value['world_axes'] != AXES
            or value['camera_axes'] != 'opencv_x_right_y_down_z_forward'
            or value['distortion'] != 'rectified_zero'):
        raise ValueError('unsupported calibration axes, schema or distortion; explicitly rectify first')
    size = value['image_size']
    if (not isinstance(size, list) or len(size) != 2
            or any(type(x) is not int or not 1 <= x <= 8192 for x in size)
            or size[0] * size[1] > 16777216):
        raise ValueError('image_size must be bounded integer [width,height]')
    k = _array(value['K'], (3,3), 'K')
    if (k[0,0] <= 0 or k[1,1] <= 0 or not np.allclose(k[2], [0,0,1], atol=1e-12)
            or abs(k[0,1]) > 1e-12 or abs(k[1,0]) > 1e-12):
        raise ValueError('K must be positive focal rectified zero-skew pinhole intrinsics')
    rotation = _array(value['R_world_to_camera'], (3,3), 'R_world_to_camera')
    if (not np.allclose(rotation @ rotation.T, np.eye(3), atol=1e-6, rtol=0)
            or not np.isclose(np.linalg.det(rotation), 1., atol=1e-6, rtol=0)):
        raise ValueError('camera rotation must be proper orthonormal, determinant +1')
    _array(value['t_world_to_camera_m'], (3,), 'camera translation')
    return value


def validate_synchronization(value):
    _keys(value, ('schema_version','video_time','pose_time','scale','offset_us',
                  'source_type','evidence','anchors'), 'synchronization')
    if (value['schema_version'] != 'motion-lab-affine-sync-v1'
            or value['video_time'] != 'absolute_decoded_pts_us'
            or value['pose_time'] != 'sequence_timestamps_us'):
        raise ValueError('synchronization must explicitly map absolute video PTS to pose times')
    _number(value['scale'], 'sync scale', 1e-6, 1e6)
    _number(value['offset_us'], 'sync offset', -1e15, 1e15)
    if (not isinstance(value['source_type'], str)
            or value['source_type'] not in {'manual_event','hardware','synthetic'}
            or not _text(value['evidence'])):
        raise ValueError('sync evidence and explicit event source required')
    anchors = value['anchors']
    if not isinstance(anchors, list) or not 2 <= len(anchors) <= 10000:
        raise ValueError('at least two distinct synchronization anchors required')
    previous = None
    residuals = []
    for anchor in anchors:
        _keys(anchor, ('video_timestamp_us','pose_timestamp_us'), 'sync anchor')
        a, b = anchor['video_timestamp_us'], anchor['pose_timestamp_us']
        if any(type(x) is not int or abs(x) > 1e15 for x in (a,b)):
            raise ValueError('anchor times must be bounded native integer microseconds')
        if previous is not None and (a <= previous[0] or b <= previous[1]):
            raise ValueError('sync anchors must strictly increase in both clocks')
        residuals.append(abs(a * value['scale'] + value['offset_us'] - b))
        previous = a, b
    return {'max_residual_us': max(residuals), 'anchor_count': len(anchors),
            'first_video_timestamp_us': anchors[0]['video_timestamp_us'],
            'last_video_timestamp_us': anchors[-1]['video_timestamp_us']}


def validate_policy(value):
    _keys(value, ('max_sync_residual_us','max_pose_gap_us','max_video_gap_us',
                  'max_reprojection_p95_px','min_frame_coverage','min_joint_coverage',
                  'min_annotated_frames'), 'frozen policy')
    for key in ('max_sync_residual_us','max_pose_gap_us','max_video_gap_us','max_reprojection_p95_px'):
        _number(value[key], key, 0, 1e9)
    if value['max_pose_gap_us'] <= 0 or value['max_video_gap_us'] <= 0:
        raise ValueError('maximum temporal gaps must be positive')
    for key in ('min_frame_coverage','min_joint_coverage'):
        _number(value[key], key, 1e-12, 1)
    if type(value['min_annotated_frames']) is not int or not 2 <= value['min_annotated_frames'] <= MAX_FRAMES:
        raise ValueError('min_annotated_frames must be 2..6000')
    return value


def map_video_times(times, synchronization):
    validate_synchronization(synchronization)
    times = np.asarray(times)
    if times.ndim != 1 or times.dtype.kind not in 'fiu' or not np.isfinite(times).all():
        raise ValueError('video times must be finite vector')
    result = times.astype(np.float64) * synchronization['scale'] + synchronization['offset_us']
    if not np.isfinite(result).all() or np.any(np.abs(result) > 1e15):
        raise ValueError('mapped clock outside supported numeric range')
    return result


def normalize_pose_at_times(sequence, times, max_gap_us):
    """Masked linear interpolation, never extrapolate or bridge long gaps.

    The name denotes temporal alignment, NOT root/scale spatial normalization.
    Original world coordinates and root travel are preserved.
    """
    sequence.validate()
    _number(max_gap_us, 'max_gap_us', 1e-12, 1e9)
    targets = np.asarray(times)
    if targets.ndim != 1 or targets.dtype.kind not in 'fiu' or not np.isfinite(targets).all():
        raise ValueError('pose times must be finite vector')
    if len(targets) > MAX_FRAMES or np.any(np.abs(targets) > 1e15):
        raise ValueError('too many or out-of-range pose times')
    source = sequence.timestamps_us
    points = np.zeros((len(targets),17,3), dtype=np.float64)
    valid = np.zeros((len(targets),17), dtype=bool)
    outside = gaps = 0
    for i, timestamp in enumerate(targets):
        right = int(np.searchsorted(source, timestamp))
        if right < len(source) and source[right] == timestamp:
            points[i] = sequence.joints_3d[right]
            valid[i] = sequence.valid_mask[right]
        elif right == 0 or right == len(source):
            outside += 1
        else:
            left = right - 1
            gap = int(source[right]) - int(source[left])
            if gap > max_gap_us:
                gaps += 1
                continue
            alpha = (float(timestamp) - int(source[left])) / gap
            points[i] = (1-alpha)*sequence.joints_3d[left] + alpha*sequence.joints_3d[right]
            valid[i] = sequence.valid_mask[left] & sequence.valid_mask[right]
    points[~valid] = 0
    return points, valid, {'outside_range_frames': outside, 'long_gap_frames': gaps}


def project_points(points, calibration):
    validate_calibration(calibration)
    points = np.asarray(points)
    if points.ndim < 2 or points.shape[-1] != 3 or points.dtype.kind not in 'fiu' or not np.isfinite(points).all():
        raise ValueError('points must be finite (...,3) array')
    camera = points @ np.asarray(calibration['R_world_to_camera']).T + calibration['t_world_to_camera_m']
    valid = camera[...,2] > 1e-6
    homogeneous = camera @ np.asarray(calibration['K']).T
    xy = np.zeros(points.shape[:-1] + (2,), dtype=np.float64)
    xy[valid] = homogeneous[valid,:2] / homogeneous[valid,2,None]
    if not np.isfinite(xy).all(): raise ValueError('projection overflow')
    return xy, valid


def _joint_definition(sequence):
    values = [sequence.provenance[key] for key in ('joint_definition','canonical_skeleton')
              if key in sequence.provenance]
    if not values or not all(_text(x) for x in values) or len(set(values)) != 1:
        raise ValueError('sequence requires one unambiguous explicit joint_definition/canonical_skeleton')
    return values[0]


def validate_annotations(value, definition, size):
    _keys(value, ('schema_version','joint_definition','joint_names','source_type','frames'), '2D annotations')
    if (value['schema_version'] != 'motion-lab-paired-2d-v1' or value['joint_names'] != list(JOINT_NAMES)
            or value['joint_definition'] != definition or not isinstance(value['source_type'], str)
            or value['source_type'] not in {'manual','synthetic','estimated'}):
        raise ValueError('annotation schema, source type or joint definition mismatch')
    frames = value['frames']
    if not isinstance(frames, list) or not 1 <= len(frames) <= MAX_FRAMES:
        raise ValueError('2D annotation frame count outside bound')
    previous = None
    result = {}
    for frame in frames:
        _keys(frame, ('video_timestamp_us','xy_px','valid_mask'), 'annotation frame')
        timestamp = frame['video_timestamp_us']
        if type(timestamp) is not int or abs(timestamp) > 1e15 or (previous is not None and timestamp <= previous):
            raise ValueError('annotation absolute PTS times must strictly increase')
        previous = timestamp
        xy = _array(frame['xy_px'], (17,2), 'annotation XY pixels')
        mask = np.asarray(frame['valid_mask'])
        if mask.shape != (17,) or mask.dtype != np.bool_:
            raise ValueError('annotation valid_mask must be native booleans')
        if ((xy[mask] < 0).any() or (xy[mask,0] >= size[0]).any() or (xy[mask,1] >= size[1]).any()):
            raise ValueError('valid annotation points must be inside calibrated image')
        result[timestamp] = xy, mask
    return result


def validate_frame_records(frames, size):
    if not isinstance(frames, list) or not 1 <= len(frames) <= MAX_FRAMES:
        raise ValueError('decoded frames must contain 1..6000 records')
    previous = None
    for i, frame in enumerate(frames):
        _keys(frame, ('index','pts','time_base','video_timestamp_us','rgb'), 'decoded frame')
        if type(frame['index']) is not int or frame['index'] != i or type(frame['pts']) is not int:
            raise ValueError('decoded original PTS/index required')
        base = frame['time_base']
        if not isinstance(base, list) or len(base) != 2 or any(type(x) is not int or x <= 0 for x in base):
            raise ValueError('decoded time_base must be positive integer fraction')
        timestamp = round(Fraction(frame['pts'] * base[0] * 1000000, base[1]))
        if (type(frame['video_timestamp_us']) is not int or timestamp != frame['video_timestamp_us']
                or abs(timestamp) > 1e15 or (previous is not None and timestamp <= previous)):
            raise ValueError('decoded PTS relabeling, duplicate or invalid clock')
        previous = timestamp
        rgb = frame['rgb']
        if not isinstance(rgb, np.ndarray) or rgb.shape != (size[1],size[0],3) or rgb.dtype != np.uint8:
            raise ValueError('decoded RGB must be native uint8 HWC calibrated dimensions')


def audit_correspondences(*, sequence, calibration, synchronization, annotations, frames, policy,
                          purpose='measured_training'):
    sequence.validate(); validate_calibration(calibration); validate_policy(policy)
    sync = validate_synchronization(synchronization)
    validate_frame_records(frames, calibration['image_size'])
    if purpose not in ('measured_training','synthetic_fixture'):
        raise ValueError('unknown paired audit purpose')
    definition = _joint_definition(sequence)
    annotation_index = {} if annotations is None else validate_annotations(annotations, definition, calibration['image_size'])
    times = [f['video_timestamp_us'] for f in frames]
    decoded_times = set(times)
    if not set(annotation_index).issubset(decoded_times):
        raise ValueError('annotation timestamps must name actual decoded frames exactly')
    targets, target_mask, temporal = normalize_pose_at_times(sequence, map_video_times(times, synchronization), policy['max_pose_gap_us'])
    xy, depth = project_points(targets, calibration)
    width, height = calibration['image_size']
    inside = (xy[...,0] >= 0) & (xy[...,0] < width) & (xy[...,1] >= 0) & (xy[...,1] < height)
    errors = []; matched_frames = 0; matched_joints = 0; annotated_core = 0
    for i, timestamp in enumerate(times):
        if timestamp not in annotation_index: continue
        observed, mask = annotation_index[timestamp]
        mask = mask[list(CORE_JOINTS)]
        annotated_core += int(mask.sum())
        valid = mask & target_mask[i,list(CORE_JOINTS)] & depth[i,list(CORE_JOINTS)] & inside[i,list(CORE_JOINTS)]
        if valid.any(): matched_frames += 1
        matched_joints += int(valid.sum())
        errors.extend(np.linalg.norm(xy[i,list(CORE_JOINTS)][valid] - observed[list(CORE_JOINTS)][valid], axis=-1).tolist())
    coverage = matched_joints / (len(times) * len(CORE_JOINTS))
    frame_coverage = matched_frames / len(times)
    p95 = float(np.percentile(errors,95)) if errors else None
    issues = []
    if sync['max_residual_us'] > policy['max_sync_residual_us']: issues.append('sync_anchor_residual')
    if sync['first_video_timestamp_us'] > times[0] or sync['last_video_timestamp_us'] < times[-1]:
        issues.append('sync_anchors_do_not_span_video')
    max_video_gap = max((b-a for a,b in zip(times,times[1:])), default=0)
    if max_video_gap > policy['max_video_gap_us']: issues.append('video_time_gap')
    if temporal['outside_range_frames'] or temporal['long_gap_frames']: issues.append('pose_time_coverage')
    if frame_coverage < policy['min_frame_coverage']: issues.append('frame_coverage')
    if coverage < policy['min_joint_coverage']: issues.append('joint_coverage')
    if matched_frames < policy['min_annotated_frames']: issues.append('too_few_annotated_frames')
    if p95 is None or p95 > policy['max_reprojection_p95_px']: issues.append('reprojection_error')
    annotation_type = None if annotations is None else annotations['source_type']
    if purpose == 'measured_training':
        if annotation_type != 'manual': issues.append('independent_manual_2d_required')
        if synchronization['source_type'] == 'synthetic': issues.append('measured_sync_evidence_required')
        if sequence.provenance['source_type'] != 'measured_mocap': issues.append('measured_3d_required')
    else:
        if annotation_type != 'synthetic' or sequence.provenance['source_type'] != 'synthetic':
            issues.append('synthetic_fixture_sources_required')
    passed = not issues
    return {'schema_version':'motion-lab-paired-audit-v1','purpose':purpose,
            'paired_gate_passed':passed,'measured_training_ready':passed and purpose == 'measured_training',
            'absolute_3d_accuracy_verified':False,'legal_rights_verified':False,
            'annotation_source_type':annotation_type,'joint_definition':definition,
            'policy':dict(policy),'policy_sha256':_digest(policy),'metric_joint_indices':list(CORE_JOINTS),
            'decoded_frames':len(times),'annotated_frames':len(annotation_index),
            'matched_frames':matched_frames,'matched_joints':matched_joints,
            'annotated_core_joints':annotated_core,'frame_coverage':frame_coverage,'joint_coverage':coverage,
            'negative_depth_core_joints':int((target_mask[:,CORE_JOINTS] & ~depth[:,CORE_JOINTS]).sum()),
            'out_of_image_core_joints':int((target_mask[:,CORE_JOINTS] & depth[:,CORE_JOINTS] & ~inside[:,CORE_JOINTS]).sum()),
            'max_video_gap_us':max_video_gap,'synchronization':sync,'temporal_alignment':temporal,
            'reprojection_px':{'p50':float(np.percentile(errors,50)) if errors else None,'p95':p95,
                               'max':max(errors) if errors else None},'failure_reasons':issues,
            'scope':'Fixed-policy clock and reprojection consistency only, not absolute 3D accuracy.'}


@dataclass
class PairedCapture:
    descriptor_path: Path
    descriptor: dict
    manifest_path: Path
    manifest: dict
    clip: dict
    sequence: PoseSequence
    calibration: dict
    synchronization: dict
    annotations: dict | None
    policy: dict
    video_path: Path
    asset_hashes: dict


def _verified_asset(base, asset, maximum):
    _keys(asset, ('path','sha256'), 'paired asset')
    digest = asset['sha256']
    if not isinstance(digest,str) or len(digest) != 64 or any(x not in '0123456789abcdef' for x in digest):
        raise ValueError('paired asset needs lowercase SHA256')
    path = _asset_path(base, asset['path'])
    if not path.is_file() or not 0 < path.stat().st_size <= maximum or _hash_file(path) != digest:
        raise ValueError('paired asset missing, oversized or hash mismatch')
    return path


def load_capture(descriptor_path, *, allow_synthetic=False):
    descriptor_path = Path(descriptor_path).resolve(strict=True)
    descriptor = load_manifest(descriptor_path)
    _keys(descriptor, ('schema_version','manifest','clip_id','purpose','annotations_2d','policy'), 'pair descriptor')
    if descriptor['schema_version'] != SCHEMA or not _text(descriptor['clip_id']):
        raise ValueError('unsupported pair schema or clip ID')
    purpose = descriptor['purpose']
    if purpose not in ('measured_training','synthetic_fixture'):
        raise ValueError('unknown pair purpose')
    if purpose == 'synthetic_fixture' and not allow_synthetic:
        raise ValueError('synthetic fixture requires explicit allow_synthetic=True')
    validate_policy(descriptor['policy'])
    manifest_path = _verified_asset(descriptor_path.parent, descriptor['manifest'], 8*1024*1024)
    manifest = load_manifest(manifest_path)
    # Validate ALL declared captures/people/raw hashes before selecting a clip.
    audit_manifest(manifest, manifest_path.parent, require_ready=False)
    matching = [clip for clip in manifest['clips'] if clip['clip_id'] == descriptor['clip_id']]
    if len(matching) != 1: raise ValueError('selected clip must occur exactly once in manifest')
    clip = matching[0]
    selected_metadata = audit_manifest({'schema_version':manifest['schema_version'], 'clips':[clip]},
                                       manifest_path.parent, require_ready=False)
    permitted_fixture_issue = f"{clip['clip_id']}: measured_rgb_3d required for paired RGB training"
    metadata_issues = [issue for issue in selected_metadata['readiness_issues']
                       if not (purpose == 'synthetic_fixture' and issue == permitted_fixture_issue)]
    if metadata_issues:
        raise ValueError('selected paired metadata incomplete: ' + '; '.join(metadata_issues))
    expected_kind = 'measured_rgb_3d' if purpose == 'measured_training' else 'mocap_projected'
    if clip['label_kind'] != expected_kind or clip['rights']['status'] != 'approved' or clip['split'] == 'unassigned':
        raise ValueError('selected clip needs appropriate labels, declared approved rights and assigned split')
    roles = {asset['role']:asset for asset in clip['assets']}
    if set(roles) != {'rgb','pose_3d','calibration','synchronization'}:
        raise ValueError('selected clip lacks actual paired assets')
    paths = {}; hashes = {str(descriptor_path):_hash_file(descriptor_path), str(manifest_path):_hash_file(manifest_path)}
    for role, asset in roles.items():
        paths[role] = _verified_asset(manifest_path.parent, {'path':asset['path'],'sha256':asset['sha256']},
                                      MAX_VIDEO_BYTES if role == 'rgb' else 64*1024*1024)
        hashes[str(paths[role])] = asset['sha256']
    sequence = load_sequence(paths['pose_3d'])
    if sequence.source_id != clip['capture_id'] or sequence.subject_id != clip['subject_group_id']:
        raise ValueError('3D source/subject IDs must match original capture/person groups')
    expected_source = 'measured_mocap' if purpose == 'measured_training' else 'synthetic'
    if sequence.provenance['source_type'] != expected_source:
        raise ValueError('3D source type incompatible with paired purpose')
    if _joint_definition(sequence) != clip['pairing'].get('joint_definition'):
        raise ValueError('manifest and 3D joint definitions differ')
    calibration = validate_calibration(load_manifest(paths['calibration']))
    synchronization = load_manifest(paths['synchronization'])
    sync_diagnostics = validate_synchronization(synchronization)
    if clip['pairing']['sync_max_residual_us'] + 1e-6 < sync_diagnostics['max_residual_us']:
        raise ValueError('declared sync metadata understates computed anchor residual')
    annotations = None
    if descriptor['annotations_2d'] is not None:
        path = _verified_asset(descriptor_path.parent, descriptor['annotations_2d'], 64*1024*1024)
        hashes[str(path)] = descriptor['annotations_2d']['sha256']
        annotations = load_manifest(path)
        validate_annotations(annotations, _joint_definition(sequence), calibration['image_size'])
    return PairedCapture(descriptor_path, descriptor, manifest_path, manifest, clip, sequence,
                         calibration, synchronization, annotations, descriptor['policy'], paths['rgb'], hashes)


def assert_capture_unchanged(capture):
    for name,digest in capture.asset_hashes.items():
        path = Path(name)
        if not path.is_file() or _hash_file(path) != digest:
            raise ValueError('paired source changed since capture preparation')
    original_descriptor = load_manifest(capture.descriptor_path)
    if (_digest(original_descriptor) != _digest(capture.descriptor)
            or _digest(original_descriptor['policy']) != _digest(capture.policy)):
        raise ValueError('paired descriptor or frozen policy changed in memory')


def _decode_video_records(capture, *, include_rgb):
    from .video import _probe_video, resolve_rotation, pts_to_us
    import av
    assert_capture_unchanged(capture)
    metadata = _probe_video(capture.video_path)
    if resolve_rotation(metadata) != 0:
        raise ValueError('paired capture currently requires upright video; recalibrate after rectification')
    expected = tuple(capture.calibration['image_size'])
    if (metadata.get('width'),metadata.get('height')) != expected:
        raise ValueError('video and calibration dimensions disagree')
    previous = None
    with av.open(str(capture.video_path)) as container:
        if len(container.streams.video) != 1: raise ValueError('one video stream required')
        for i,frame in enumerate(container.decode(container.streams.video[0])):
            if i >= MAX_FRAMES: raise ValueError('video exceeds 6000 frame local traversal bound')
            if (frame.width,frame.height) != expected: raise ValueError('video resolution changed')
            timestamp = pts_to_us(frame.pts,frame.time_base)
            if previous is not None and timestamp <= previous: raise ValueError('decoded PTS must strictly increase')
            previous = timestamp
            yield {'index':i,'pts':int(frame.pts),
                   'time_base':[frame.time_base.numerator,frame.time_base.denominator],
                   'video_timestamp_us':timestamp,
                   'rgb':frame.to_ndarray(format='rgb24') if include_rgb else None}
    assert_capture_unchanged(capture)


def decode_video_frames(capture):
    """Yield original decoded RGB/PTS. Caller must cap retained RGB memory."""
    yield from _decode_video_records(capture, include_rgb=True)


def audit_capture(capture, *, frames=None):
    """Audit complete video; supplied RGB caches must preserve its full timeline.

    Cached-frame mode traverses the actual video again without RGB conversion
    or pixel retention, so a truncated cache cannot shrink audit denominators.
    """
    assert_capture_unchanged(capture)
    # Keep this initial implementation bounded while loader may reuse decoded RGB.
    if frames is None:
        frames = []; retained = 0
        for frame in decode_video_frames(capture):
            retained += frame['rgb'].nbytes
            if retained > 256*1024*1024: raise ValueError('paired audit RGB exceeds 256 MiB local bound')
            frames.append(frame)
    else:
        validate_frame_records(frames, capture.calibration['image_size'])
        count = 0
        for actual in _decode_video_records(capture, include_rgb=False):
            if count >= len(frames) or any(actual[key] != frames[count][key]
                                          for key in ('index','pts','time_base','video_timestamp_us')):
                raise ValueError('cached frames must preserve the complete original decoded timeline')
            count += 1
        if count != len(frames):
            raise ValueError('cached frames must preserve the complete original decoded timeline')
    result = audit_correspondences(sequence=capture.sequence, calibration=capture.calibration,
        synchronization=capture.synchronization, annotations=capture.annotations, frames=frames,
        policy=capture.policy, purpose=capture.descriptor['purpose'])
    result.update({'clip_id':capture.clip['clip_id'],'capture_id':capture.clip['capture_id'],
                   'subject_group_id':capture.clip['subject_group_id'],'split':capture.clip['split'],
                   'asset_hashes':dict(capture.asset_hashes),'descriptor_sha256':_digest(capture.descriptor),
                   'code_sha256':_hash_file(Path(__file__))})
    assert_capture_unchanged(capture)
    return result


def main(argv=None):
    from .structured_fit import publish_json
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('descriptor', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--allow-synthetic', action='store_true')
    args = parser.parse_args(argv)
    if args.output.exists(): raise FileExistsError(args.output)
    result = audit_capture(load_capture(args.descriptor, allow_synthetic=args.allow_synthetic))
    publish_json(result,args.output)
    print(json.dumps(result,allow_nan=False,indent=2))
    return 0 if result['paired_gate_passed'] else 1


if __name__ == '__main__': raise SystemExit(main())
