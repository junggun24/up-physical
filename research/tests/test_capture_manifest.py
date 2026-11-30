"""Manifest tests use temporary authored bytes, never personal footage."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from research.motion_lab.capture_manifest import audit_manifest, load_manifest


class CaptureManifestTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def asset(self, role, stem):
        path = self.root / (stem + '.dat')
        path.write_bytes(stem.encode())
        return {'role': role, 'path': path.name,
                'sha256': hashlib.sha256(path.read_bytes()).hexdigest()}

    def clip(self, suffix='a', split='train'):
        return {'clip_id': suffix, 'capture_id': 'capture-' + suffix,
                'subject_group_id': 'person-' + suffix, 'scene_id': 'scene-' + suffix,
                'camera_id': 'camera-' + suffix, 'split': split,
                'source_hashes': [],
                'label_kind': 'measured_rgb_3d',
                'rights': {'status': 'approved', 'basis': 'fixture author review, test only'},
                'pairing': {'joint_definition': 'fixture-rig-v1', 'units': 'meters',
                            'axes': 'right_handed_x_right_y_up_z_forward',
                            'original_pts_preserved': True,
                            'sync_method': 'fixture test', 'sync_max_residual_us': 100,
                            'calibration_review': 'fixture intrinsics/extrinsics/ground reviewed'},
                'assets': [self.asset(role, suffix + '-' + role) for role in
                           ('rgb', 'pose_3d', 'calibration', 'synchronization')]}

    def manifest(self, clips):
        return {'schema_version': 'motion-lab-capture-manifest-v1', 'clips': clips}

    def test_paired_metadata_gate_verifies_actual_files(self):
        result = audit_manifest(self.manifest([self.clip()]), self.root, require_ready=True)
        self.assertTrue(result['metadata_ready'])
        self.assertEqual(result['verified_assets'], 4)
        self.assertFalse(result['physical_alignment_verified'])
        self.assertFalse(result['legal_rights_verified'])

    def test_empty_draft_is_honest_not_ready(self):
        result = audit_manifest(self.manifest([]), self.root)
        self.assertFalse(result['metadata_ready'])
        with self.assertRaisesRegex(ValueError, 'no clips'):
            audit_manifest(self.manifest([]), self.root, require_ready=True)

    def test_mocap_draft_does_not_become_rgb_truth(self):
        clip = self.clip()
        clip.update(label_kind='mocap_projected', assets=clip['assets'][1:2], pairing={})
        clip['rights']['status'] = 'pending'
        result = audit_manifest(self.manifest([clip]), self.root)
        self.assertFalse(result['metadata_ready'])
        with self.assertRaisesRegex(ValueError, 'measured_rgb_3d'):
            audit_manifest(self.manifest([clip]), self.root, require_ready=True)

    def test_estimated_cannot_pass_paired_gate(self):
        clip = self.clip()
        clip['label_kind'] = 'estimated'
        with self.assertRaisesRegex(ValueError, 'measured_rgb_3d'):
            audit_manifest(self.manifest([clip]), self.root, require_ready=True)

    def test_capture_and_person_leakage_rejected_even_draft(self):
        for field in ('capture_id', 'subject_group_id'):
            with self.subTest(field=field):
                a, b = self.clip('a'), self.clip('b', 'test')
                b[field] = a[field]
                with self.assertRaisesRegex(ValueError, 'leaks across'):
                    audit_manifest(self.manifest([a, b]), self.root)

    def test_renamed_rgb_and_pose_bytes_cannot_cross_splits(self):
        for role in ('rgb', 'pose_3d'):
            a, b = self.clip('a'), self.clip('b', 'test')
            old = next(x for x in a['assets'] if x['role'] == role)
            new = next(x for x in b['assets'] if x['role'] == role)
            (self.root / new['path']).write_bytes((self.root / old['path']).read_bytes())
            new['sha256'] = old['sha256']
            with self.assertRaisesRegex(ValueError, 'leaks across'):
                audit_manifest(self.manifest([a, b]), self.root)

    def test_declared_raw_source_hash_catches_reprocessed_labels(self):
        a, b = self.clip('a'), self.clip('b', 'test')
        a['source_hashes'] = b['source_hashes'] = [hashlib.sha256(b'original AMC').hexdigest()]
        with self.assertRaisesRegex(ValueError, 'leaks across'):
            audit_manifest(self.manifest([a, b]), self.root)

    def test_shared_scene_camera_reports_nonindependence(self):
        a, b = self.clip('a'), self.clip('b', 'test')
        b['scene_id'], b['camera_id'] = a['scene_id'], a['camera_id']
        result = audit_manifest(self.manifest([a, b]), self.root, require_ready=True)
        self.assertEqual(len(result['overlap_warnings']), 2)

    def test_pending_rights_missing_pairing_and_missing_assets_fail(self):
        for edit in ('rights', 'sync', 'calibration', 'rgb'):
            clip = self.clip()
            if edit == 'rights': clip['rights']['status'] = 'pending'
            if edit == 'sync': clip['pairing']['sync_max_residual_us'] = None
            if edit == 'calibration': clip['pairing']['calibration_review'] = ''
            if edit == 'rgb': clip['assets'] = clip['assets'][1:]
            with self.subTest(edit=edit), self.assertRaises(ValueError):
                audit_manifest(self.manifest([clip]), self.root, require_ready=True)

    def test_tamper_and_missing_file_fail_ready_gate(self):
        for remove in (False, True):
            clip = self.clip()
            path = self.root / clip['assets'][0]['path']
            path.unlink() if remove else path.write_bytes(b'tampered')
            with self.subTest(remove=remove), self.assertRaises(ValueError):
                audit_manifest(self.manifest([clip]), self.root, require_ready=True)

    def test_absolute_traversal_and_symlink_escape_rejected(self):
        outside = self.root.parent / (self.root.name + '-outside')
        outside.write_bytes(b'outside')
        self.addCleanup(lambda: outside.unlink(missing_ok=True))
        (self.root / 'link').symlink_to(outside)
        for bad in (str(outside), '../' + outside.name, 'link', 'https://example.com/a'):
            clip = self.clip()
            clip['assets'][0]['path'] = bad
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                audit_manifest(self.manifest([clip]), self.root)

    def test_unknown_duplicate_bad_hash_and_nonfinite_metadata_rejected(self):
        for edit in ('unknown', 'duplicate', 'hash', 'nan', 'bool_sync'):
            clip = self.clip()
            if edit == 'unknown': clip['hidden'] = True
            if edit == 'duplicate': clip['assets'].append(copy.deepcopy(clip['assets'][0]))
            if edit == 'hash': clip['assets'][0]['sha256'] = 'z' * 64
            if edit == 'nan': clip['pairing']['sync_max_residual_us'] = float('nan')
            if edit == 'bool_sync': clip['pairing']['sync_max_residual_us'] = True
            with self.subTest(edit=edit), self.assertRaises(ValueError):
                audit_manifest(self.manifest([clip]), self.root)

    def test_duplicate_json_keys_rejected(self):
        path = self.root / 'manifest.json'
        path.write_text('{"schema_version":"x","schema_version":"y","clips":[]}')
        with self.assertRaisesRegex(ValueError, 'duplicate'):
            load_manifest(path)

    def test_malformed_enum_scalars_and_padded_group_ids_rejected(self):
        for field in ('split', 'label_kind', 'rights_status', 'asset_role',
                      'subject_group_id', 'capture_id', 'scene_id', 'camera_id'):
            clip = self.clip()
            if field == 'rights_status': clip['rights']['status'] = []
            elif field == 'asset_role': clip['assets'][0]['role'] = {}
            elif field in ('split', 'label_kind'): clip[field] = []
            else: clip[field] = ' ' + clip[field] + ' '
            with self.subTest(field=field), self.assertRaises(ValueError):
                audit_manifest(self.manifest([clip]), self.root)


if __name__ == '__main__':
    unittest.main()
