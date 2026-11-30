"""Independent temporal/geometric correspondence checks on authored fixtures."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import numpy as np

from research.motion_lab.data import AXES, JOINT_NAMES, PoseSequence, save_sequence
from research.motion_lab.paired_capture import (
    validate_calibration, validate_synchronization, validate_policy,
    normalize_pose_at_times, map_video_times, project_points, audit_correspondences,
    load_capture, assert_capture_unchanged,
)


def calibration():
    return {'schema_version': 'motion-lab-pinhole-calibration-v1', 'image_size': [100, 80],
            'world_axes': AXES, 'camera_axes': 'opencv_x_right_y_down_z_forward',
            'K': [[100, 0, 50], [0, 100, 40], [0, 0, 1]],
            'R_world_to_camera': [[1, 0, 0], [0, 1, 0], [0, 0, 1]],
            't_world_to_camera_m': [0, 0, 4], 'distortion': 'rectified_zero'}


def sync():
    return {'schema_version': 'motion-lab-affine-sync-v1', 'video_time': 'absolute_decoded_pts_us',
            'pose_time': 'sequence_timestamps_us', 'scale': 1., 'offset_us': -1000000,
            'source_type': 'manual_event', 'evidence': 'authored fixture event times',
            'anchors': [{'video_timestamp_us': 1000000, 'pose_timestamp_us': 0},
                        {'video_timestamp_us': 1100000, 'pose_timestamp_us': 100000}]}


def policy():
    return {'max_sync_residual_us': 1000, 'max_pose_gap_us': 60000,
            'max_video_gap_us': 60000, 'max_reprojection_p95_px': 2.,
            'min_frame_coverage': 1., 'min_joint_coverage': 1., 'min_annotated_frames': 3}


def sequence():
    points = np.zeros((3, 17, 3)); points[:, :, 0] = np.arange(3)[:, None] * .1
    mask = np.ones((3, 17), dtype=bool); mask[:, 9:11] = False
    return PoseSequence('capture-a', 'subject-a', np.array([0, 50000, 100000]), points, mask,
                        {'source_type': 'measured_mocap', 'rights_basis': 'authored fixture',
                         'joint_definition': 'fixture-joints-v1'}).validate()


def frames():
    return [{'index': i, 'pts': 1000 + i * 50, 'time_base': [1, 1000],
             'video_timestamp_us': 1000000 + i * 50000,
             'rgb': np.zeros((80, 100, 3), dtype=np.uint8)} for i in range(3)]


def annotations():
    xy, _ = project_points(sequence().joints_3d, calibration())
    return {'schema_version': 'motion-lab-paired-2d-v1', 'joint_definition': 'fixture-joints-v1',
            'joint_names': list(JOINT_NAMES), 'source_type': 'manual',
            'frames': [{'video_timestamp_us': frame['video_timestamp_us'], 'xy_px': xy[i].tolist(),
                        'valid_mask': sequence().valid_mask[i].tolist()} for i, frame in enumerate(frames())]}


class PairedCaptureTests(unittest.TestCase):
    def audit(self, **changes):
        args = dict(sequence=sequence(), calibration=calibration(), synchronization=sync(),
                    annotations=annotations(), frames=frames(), policy=policy(), purpose='measured_training')
        args.update(changes)
        return audit_correspondences(**args)

    def test_projection_uses_calibrated_translation_and_pixel_intrinsics(self):
        xy, visible = project_points(np.array([[.4, .2, 0], [0, 0, -5]]), calibration())
        np.testing.assert_allclose(xy[0], [60, 45])
        self.assertEqual(visible.tolist(), [True, False])

    def test_improper_camera_rotation_and_unsupported_distortion_rejected(self):
        for edit in ('reflection', 'distortion', 'focal', 'nan'):
            c = calibration()
            if edit == 'reflection': c['R_world_to_camera'][2][2] = -1
            if edit == 'distortion': c['distortion'] = [0., .1]
            if edit == 'focal': c['K'][0][0] = -100
            if edit == 'nan': c['t_world_to_camera_m'][0] = float('nan')
            with self.subTest(edit=edit), self.assertRaises(ValueError): validate_calibration(c)

    def test_absolute_pts_offset_and_drift_mapping(self):
        s = sync(); s['scale'] = 1.01
        np.testing.assert_allclose(map_video_times([1000000, 1100000], s), [10000, 111000])
        self.assertEqual(validate_synchronization(s)['max_residual_us'], 11000)

    def test_sync_requires_distinct_events_and_rejects_negative_scale(self):
        for edit in ('single', 'duplicate', 'negative'):
            s = sync()
            if edit == 'single': s['anchors'] = s['anchors'][:1]
            if edit == 'duplicate': s['anchors'][1] = copy.deepcopy(s['anchors'][0])
            if edit == 'negative': s['scale'] = -1
            with self.subTest(edit=edit), self.assertRaises(ValueError): validate_synchronization(s)

    def test_interpolation_masks_both_endpoints_no_extrapolation_or_gap_bridge(self):
        seq = sequence(); seq.valid_mask[1, 3] = False
        xyz, mask, details = normalize_pose_at_times(seq, [-1, 0, 25000, 100000, 100001], 60000)
        np.testing.assert_allclose(xyz[2, 0], [.05, 0, 0])
        self.assertFalse(mask[2, 3]); self.assertTrue(mask[1, 3])
        self.assertFalse(mask[[0, 4]].any()); self.assertTrue(mask[3, 0])
        _, gapmask, _ = normalize_pose_at_times(seq, [25000], 10000)
        self.assertFalse(gapmask.any())
        self.assertEqual(details['outside_range_frames'], 2)

    def test_aligned_fixture_passes_and_excludes_headneck(self):
        result = self.audit()
        self.assertTrue(result['paired_gate_passed'])
        self.assertEqual(result['reprojection_px']['p95'], 0.)
        self.assertEqual(result['metric_joint_indices'], [1,2,3,4,5,6,7,8,11,12,13,14,15,16])
        self.assertFalse(result['absolute_3d_accuracy_verified'])

    def test_offset_error_negative_depth_and_insufficient_coverage_fail(self):
        s = sync(); s['offset_us'] += 20000
        self.assertFalse(self.audit(synchronization=s)['paired_gate_passed'])
        c = calibration(); c['t_world_to_camera_m'][2] = -4
        self.assertFalse(self.audit(calibration=c)['paired_gate_passed'])
        ann = annotations(); ann['frames'] = ann['frames'][:1]
        self.assertFalse(self.audit(annotations=ann)['paired_gate_passed'])

    def test_estimated_2d_cannot_approve_measured_pair(self):
        ann = annotations(); ann['source_type'] = 'estimated'
        self.assertFalse(self.audit(annotations=ann)['paired_gate_passed'])

    def test_video_pts_relabel_and_time_gap_rejected(self):
        f = frames(); f[0]['video_timestamp_us'] = 0
        with self.assertRaises(ValueError): self.audit(frames=f)
        p = policy(); p['max_video_gap_us'] = 40000
        self.assertFalse(self.audit(policy=p)['paired_gate_passed'])

    def test_bad_annotation_mask_and_joint_definition_rejected(self):
        ann = annotations(); ann['frames'][0]['valid_mask'][0] = 1
        with self.assertRaises(ValueError): self.audit(annotations=ann)
        ann = annotations(); ann['joint_definition'] = 'other-rig'
        with self.assertRaises(ValueError): self.audit(annotations=ann)

    def test_policy_is_explicit_finite_and_hashed(self):
        p = policy(); p['max_sync_residual_us'] = float('inf')
        with self.assertRaises(ValueError): validate_policy(p)
        self.assertEqual(len(self.audit()['policy_sha256']), 64)

    def test_selected_clip_metadata_gate_cannot_be_bypassed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            def write(name, value):
                path = root / name
                path.write_text(json.dumps(value))
                return {'path': name, 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}
            (root / 'video.dat').write_bytes(b'fixture only: decoder is not called')
            save_sequence(sequence(), root / 'pose.json')
            assets = [{'role':role, **asset} for role,asset in (
                ('rgb', {'path':'video.dat','sha256':hashlib.sha256((root/'video.dat').read_bytes()).hexdigest()}),
                ('pose_3d', {'path':'pose.json','sha256':hashlib.sha256((root/'pose.json').read_bytes()).hexdigest()}),
                ('calibration', write('camera.json', calibration())),
                ('synchronization', write('sync.json', sync())))]
            original = {'clip_id':'clip-a','capture_id':'capture-a','subject_group_id':'subject-a',
                        'scene_id':'scene-a','camera_id':'camera-a','split':'train','label_kind':'measured_rgb_3d',
                        'source_hashes': [], 'assets':assets,
                        'rights':{'status':'approved','basis':'authored fixture only'},
                        'pairing':{'joint_definition':'fixture-joints-v1','units':'meters','axes':AXES,
                                   'original_pts_preserved':True,'sync_method':'fixture event',
                                   'sync_max_residual_us':0,'calibration_review':'authored calibrated fixture'}}
            def descriptor(clip):
                manifest = write('manifest.json', {'schema_version':'motion-lab-capture-manifest-v1','clips':[clip]})
                write('pair.json', {'schema_version':'motion-lab-paired-capture-v1','manifest':manifest,
                                   'clip_id':'clip-a','purpose':'measured_training','annotations_2d':None,
                                   'policy':policy()})
                return root / 'pair.json'
            load_capture(descriptor(original))
            for edit in ('units','axes','pts','sync','camera','scene'):
                clip = copy.deepcopy(original)
                if edit == 'units': clip['pairing']['units'] = 'millimeters'
                if edit == 'axes': clip['pairing']['axes'] = 'unknown'
                if edit == 'pts': clip['pairing']['original_pts_preserved'] = False
                if edit == 'sync': del clip['pairing']['sync_method']
                if edit == 'camera': clip['camera_id'] = None
                if edit == 'scene': clip['scene_id'] = None
                with self.subTest(edit=edit), self.assertRaisesRegex(ValueError, 'metadata'):
                    load_capture(descriptor(clip))
            capture = load_capture(descriptor(original))
            capture.policy['max_reprojection_p95_px'] = 100000
            with self.assertRaisesRegex(ValueError, 'policy|descriptor'):
                assert_capture_unchanged(capture)


if __name__ == '__main__': unittest.main()
