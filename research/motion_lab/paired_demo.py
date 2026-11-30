"""Authored stick-figure RGB/3D round trip, NOT captured human training data.

The video and labels come from the same mathematical scene. A clean pass proves
pipeline consistency only, never real-video calibration or motion accuracy.
"""
from __future__ import annotations

import argparse
from fractions import Fraction
import hashlib
import json
from pathlib import Path

import numpy as np
import torch

from .data import AXES, JOINT_NAMES, PoseSequence, save_sequence
from .structured_body import default_offsets, forward_kinematics, identity_6d, PARENTS
from .structured_fit import publish_json

DEMO_JOINT_DEFINITION = 'motion-lab-authored-synthetic-points-v1'


def _asset(path, role=None):
    value = {'path': path.name, 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}
    if role is not None:
        value['role'] = role
    return value


def build_fixture(output_directory):
    """Create a new contained, explicitly synthetic paired capture descriptor."""
    import av
    import cv2
    directory = Path(output_directory)
    directory.mkdir(parents=True, exist_ok=False)
    count, width, height = 12, 96, 96
    # Variable frame intervals and a nonzero original PTS exercise real clocks.
    frame_ms = np.array([5000, 5031, 5067, 5099, 5134, 5166,
                         5201, 5233, 5268, 5300, 5335, 5367], dtype=np.int64)
    rotation = np.diag([1., -1., -1.])
    translation = np.array([0., 0., 3.])
    intrinsic = np.array([[90., 0, 47.5], [0, 90., 47.5], [0, 0, 1.]])
    points = forward_kinematics(identity_6d((count, 17)), torch.zeros(count, 3),
                                default_offsets()).numpy().astype(np.float64)
    phase = np.linspace(0, 2 * np.pi, count)
    points[:, :, 0] += .12 * np.sin(phase[:, None])
    points[:, 13, 1] += .12 * np.sin(phase)
    points[:, 16, 1] -= .12 * np.sin(phase)
    camera = points @ rotation.T + translation
    homogeneous = camera @ intrinsic.T
    xy = homogeneous[..., :2] / homogeneous[..., 2:]
    video = directory / 'authored-synthetic.mkv'
    with av.open(str(video), mode='w') as container:
        stream = container.add_stream('ffv1', rate=30)
        stream.width, stream.height, stream.pix_fmt = width, height, 'bgr0'
        stream.time_base = Fraction(1, 1000)
        stream.codec_context.time_base = Fraction(1, 1000)
        for index in range(count):
            rgb = np.full((height, width, 3), 245, dtype=np.uint8)
            pixels = np.round(xy[index]).astype(int)
            for joint, parent in enumerate(PARENTS[1:], 1):
                cv2.line(rgb, tuple(pixels[parent]), tuple(pixels[joint]), (65, 65, 65), 1)
            for joint, point in enumerate(pixels):
                cv2.circle(rgb, tuple(point), 2, (20, 140, 210), -1)
            # The red right wrist is useful for independent pixel/label checks.
            cv2.circle(rgb, tuple(pixels[16]), 2, (240, 30, 30), -1)
            cv2.putText(rgb, 'SYNTHETIC', (3, 9), cv2.FONT_HERSHEY_PLAIN, .55, (0, 0, 0), 1)
            frame = av.VideoFrame.from_ndarray(rgb, format='rgb24')
            frame.pts, frame.time_base = int(frame_ms[index]), Fraction(1, 1000)
            for packet in stream.encode(frame):
                container.mux(packet)
        for packet in stream.encode():
            container.mux(packet)
    # Use the actual muxed timestamps, never an assumed FPS, for the roundtrip.
    with av.open(str(video)) as container:
        decoded = list(container.decode(video=0))
    if len(decoded) != count:
        raise RuntimeError('fixture encoder did not preserve the authored frame count')
    times = np.array([round(Fraction(frame.pts) * frame.time_base * 1_000_000)
                      for frame in decoded], dtype=np.int64)
    if not np.array_equal(times, frame_ms * 1000):
        raise RuntimeError('fixture muxer changed authored presentation timestamps')
    source_id, subject_id = 'authored-synthetic-capture-1', 'authored-synthetic-person-1'
    provenance = {'source_type': 'synthetic', 'rights_basis': 'Authored mathematical stick-figure fixture; no human footage.',
                  'joint_definition': DEMO_JOINT_DEFINITION,
                  'note': 'Not measured RGB/3D, anatomy or neural-model quality evidence.'}
    sequence = PoseSequence(source_id, subject_id, times - times[0], points,
                            np.ones((count, 17), dtype=bool), provenance)
    pose_path = directory / 'pose.json'; save_sequence(sequence, pose_path)
    calibration = {'schema_version': 'motion-lab-pinhole-calibration-v1',
                   'image_size': [width, height], 'world_axes': AXES,
                   'camera_axes': 'opencv_x_right_y_down_z_forward',
                   'K': intrinsic.tolist(), 'R_world_to_camera': rotation.tolist(),
                   't_world_to_camera_m': translation.tolist(), 'distortion': 'rectified_zero'}
    sync = {'schema_version': 'motion-lab-affine-sync-v1',
            'video_time': 'absolute_decoded_pts_us', 'pose_time': 'sequence_timestamps_us',
            'scale': 1., 'offset_us': -int(times[0]), 'source_type': 'synthetic',
            'evidence': 'Authored scene and original muxed PTS, not a measured event.',
            'anchors': [{'video_timestamp_us': int(times[index]),
                         'pose_timestamp_us': int(times[index] - times[0])} for index in (0, count - 1)]}
    annotations = {'schema_version': 'motion-lab-paired-2d-v1',
                   'joint_definition': DEMO_JOINT_DEFINITION, 'joint_names': list(JOINT_NAMES),
                   'source_type': 'synthetic',
                   'frames': [{'video_timestamp_us': int(times[index]), 'xy_px': xy[index].tolist(),
                               'valid_mask': [True] * 17} for index in range(count)]}
    calibration_path, sync_path = directory / 'calibration.json', directory / 'synchronization.json'
    annotation_path = directory / 'annotations-2d.json'
    for value, path in ((calibration, calibration_path), (sync, sync_path), (annotations, annotation_path)):
        publish_json(value, path)
    clip = {'clip_id': 'synthetic-clip-1', 'capture_id': source_id, 'subject_group_id': subject_id,
            'scene_id': 'authored-scene', 'camera_id': 'authored-camera', 'split': 'train',
            'label_kind': 'mocap_projected', 'source_hashes': [],
            'rights': {'status': 'approved', 'basis': 'Self-authored fixture assets only; not capture consent.'},
            'pairing': {'joint_definition': DEMO_JOINT_DEFINITION, 'units': 'meters', 'axes': AXES,
                        'original_pts_preserved': True, 'sync_method': 'authored synthetic scene',
                        'sync_max_residual_us': 0, 'calibration_review': 'Exact authored pinhole scene, not measured calibration.'},
            'assets': [_asset(video, 'rgb'), _asset(pose_path, 'pose_3d'),
                       _asset(calibration_path, 'calibration'), _asset(sync_path, 'synchronization')]}
    manifest_path = directory / 'manifest.json'
    publish_json({'schema_version': 'motion-lab-capture-manifest-v1', 'clips': [clip]}, manifest_path)
    descriptor = {'schema_version': 'motion-lab-paired-capture-v1', 'manifest': _asset(manifest_path),
                  'clip_id': clip['clip_id'], 'purpose': 'synthetic_fixture',
                  'annotations_2d': _asset(annotation_path),
                  'policy': {'max_sync_residual_us': 2000, 'max_pose_gap_us': 40000,
                             'max_video_gap_us': 40000, 'max_reprojection_p95_px': .25,
                             'min_frame_coverage': .95, 'min_joint_coverage': .95,
                             'min_annotated_frames': 8}}
    descriptor_path = directory / 'paired-capture.json'; publish_json(descriptor, descriptor_path)
    return descriptor_path


def _corrupt_descriptor(clean_path, output_directory, kind):
    """Copy contained authored assets, change one physical parameter, rehash.

    The diagnostic must reject inconsistent calibration even when file-integrity
    hashes have correctly been updated by the author.
    """
    import shutil
    destination = Path(output_directory)
    shutil.copytree(Path(clean_path).parent, destination)
    descriptor_path = destination / Path(clean_path).name
    descriptor = json.loads(descriptor_path.read_text())
    manifest_path = destination / descriptor['manifest']['path']
    manifest = json.loads(manifest_path.read_text())
    role = 'synchronization' if kind == 'sync' else 'calibration'
    asset = next(asset for asset in manifest['clips'][0]['assets'] if asset['role'] == role)
    path = destination / asset['path']; value = json.loads(path.read_text())
    if kind == 'sync':
        value['offset_us'] += 100000
    else:
        value['t_world_to_camera_m'][0] += .5
    path.write_text(json.dumps(value, allow_nan=False) + '\n')
    asset['sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
    manifest_path.write_text(json.dumps(manifest, allow_nan=False) + '\n')
    descriptor['manifest'] = _asset(manifest_path)
    descriptor_path.write_text(json.dumps(descriptor, allow_nan=False) + '\n')
    return descriptor_path


def run_demo(output_directory):
    from .paired_capture import load_capture, audit_capture, decode_video_frames, project_points
    from .rgb_dataset import RGBPoseDataset
    output = Path(output_directory)
    if output.exists():
        raise FileExistsError(output)
    output.mkdir(parents=True)
    descriptor = build_fixture(output / 'clean')
    capture = load_capture(descriptor, allow_synthetic=True)
    audit = audit_capture(capture)
    publish_json(audit, output / 'clean-audit.json')
    dataset = RGBPoseDataset([descriptor], split='train', window_size=3,
                             image_size=(48, 48), allow_synthetic=True)
    batch = next(iter(torch.utils.data.DataLoader(dataset, batch_size=2)))
    corrupted = {}
    for kind in ('sync', 'extrinsic'):
        path = _corrupt_descriptor(descriptor, output / ('wrong-' + kind), kind)
        try:
            bad_capture = load_capture(path, allow_synthetic=True)
            bad_audit = audit_capture(bad_capture)
            corrupted[kind] = {'rejected': not bad_audit['paired_gate_passed'], 'audit': bad_audit}
        except ValueError as error:
            corrupted[kind] = {'rejected': True, 'error': str(error)}
        if not corrupted[kind]['rejected']:
            raise RuntimeError('authored wrong alignment was incorrectly accepted: ' + kind)
    # A visibly labelled overlay is useful for reviewing coordinate conventions.
    import cv2
    frame = next(iter(decode_video_frames(capture)))
    preview = frame['rgb'].copy()
    annotation = capture.annotations['frames'][0]
    for point in annotation['xy_px']:
        cv2.circle(preview, tuple(np.round(point).astype(int)), 3, (0, 190, 0), 1)
    projected, _ = project_points(capture.sequence.joints_3d[:1], capture.calibration)
    for point in projected[0]:
        x, y = np.round(point).astype(int)
        cv2.line(preview, (x - 2, y), (x + 2, y), (210, 0, 210), 1)
        cv2.line(preview, (x, y - 2), (x, y + 2), (210, 0, 210), 1)
    preview = cv2.resize(preview, (384, 384), interpolation=cv2.INTER_NEAREST)
    if not cv2.imwrite(str(output / 'synthetic-alignment-preview.png'), cv2.cvtColor(preview, cv2.COLOR_RGB2BGR)):
        raise RuntimeError('could not write synthetic preview')
    result = {'experiment_kind': 'authored_synthetic_rgb_3d_pipeline_only',
              'clean_paired_gate_passed': audit['paired_gate_passed'],
              'measured_training_ready': False, 'real_rgb_3d_pairs_verified': 0,
              'window_count': len(dataset), 'batch_rgb_shape': list(batch['rgb'].shape),
              'batch_world3d_shape': list(batch['joints_3d_world'].shape),
              'first_original_video_pts_us': int(batch['video_timestamps_us'][0, 0]),
              'last_original_video_pts_us': int(dataset[len(dataset) - 1]['video_timestamps_us'][-1]),
              'corrupted_cases': corrupted,
              'code_sha256': {name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
                              for name in ('paired_demo.py', 'rgb_dataset.py', 'paired_capture.py')},
              'limitations': ['Synthetic rendered stick figures and corresponding labels share authored geometry.',
                              'No measured capture calibration, learned video model, or real-video quality claim.',
                              'CPU loading proof only; no training, neural inference, or GPU benchmark.']}
    publish_json(result, output / 'summary.json')
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(run_demo(args.output), allow_nan=False, indent=2))


if __name__ == '__main__':
    main()
