"""Authored file fixtures validate Thermal-IM loading, not real pose accuracy."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import av
import numpy as np

from research.motion_lab.thermal_im import (
    ThermalIMDataset, map_body25, project_camera_points,
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class ThermalIMTests(unittest.TestCase):
    def fixture(self, root, *, pose_count=8, video_count=8, bad_projection=False):
        clip = '20220613_1_split1'
        K = np.array([[120., 0, 64], [0, 120, 36], [0, 0, 1]])
        points = np.zeros((pose_count, 25, 3), np.float64)
        points[..., 2] = 3.
        points[..., 0] = np.linspace(-.4, .4, 25)
        points[..., 1] = np.linspace(-.7, .7, 25)
        points[:, :, 0] += np.arange(pose_count)[:, None] * .01
        xy = project_camera_points(points, K)
        if bad_projection: xy[0, 4, 0] += 20
        info = io.BytesIO()
        np.savez(info, pose_3d=points, pose_2d=xy, RGBT_R=np.eye(3),
                 RGBT_T=np.zeros((3,1)), RGBD_R=np.eye(3), RGBD_T=np.zeros((3,1)))
        video = root/'authored.mp4'
        with av.open(str(video), 'w') as out:
            stream = out.add_stream('mpeg4', rate=15)
            stream.width, stream.height, stream.pix_fmt = 128, 72, 'yuv420p'
            for i in range(video_count):
                frame = av.VideoFrame.from_ndarray(np.full((72,128,3), i*10, np.uint8), format='rgb24')
                for packet in stream.encode(frame): out.mux(packet)
            for packet in stream.encode(): out.mux(packet)
        archive = root/'clip.zip'
        with zipfile.ZipFile(archive, 'w') as z:
            z.writestr(clip+'/info.npz', info.getvalue())
            z.writestr(clip+'/RGBT_RGB.mp4', video.read_bytes())
        np.savez(root/'intri.npz', RGBT_K=K, RGBT_distortion=np.zeros(5),
                 RGBD_K=K, RGBD_distortion=np.zeros(5))
        (root/'meta.csv').write_text('file_name,actor,room,scene,split\n'+clip+',1,1,1,train\n')
        (root/'LICENSE').write_text('Authored test fixture; not a dataset license grant.')
        (root/'README.md').write_text('Authored synthetic fixture, not downloaded RGB.')
        assets = {}
        for key,name in [('archive','clip.zip'),('intrinsics','intri.npz'),('meta','meta.csv'),
                         ('license','LICENSE'),('readme','README.md')]:
            assets[key] = {'path': name, 'sha256': digest(root/name)}
        wire = {'schema_version': 'motion-lab-thermal-im-subset-v1', 'dataset': 'Thermal-IM',
                'source_url': 'https://github.com/ZitianTang/Thermal-IM', 'license_id': 'BSD-3-Clause',
                'clip_id': clip, 'assets': assets, 'start_frame': 0, 'stop_frame': 8,
                'units_status': 'source_unit_assumed_meter_not_publisher_declared',
                'synthetic_fixture': True}
        path = root/'subset.json'; path.write_text(json.dumps(wire)); return path, wire

    def test_body25_mapping_is_proper_rotation_and_excludes_proxies(self):
        points = np.arange(2*25*3, dtype=float).reshape(2,25,3)
        mapped, mask = map_body25(points)
        transform = np.array([1., -1., -1.])
        np.testing.assert_allclose(mapped[:,1], points[:,9]*transform)
        np.testing.assert_allclose(mapped[:,4], points[:,12]*transform)
        np.testing.assert_allclose(mapped[:,11], points[:,5]*transform)
        np.testing.assert_allclose(mapped[:,0], (points[:,9]+points[:,12])/2*transform)
        self.assertFalse(mask[:,9:11].any())
        self.assertGreater(np.linalg.det(np.diag(transform)), 0)

    def test_actual_video_pts_are_preserved_and_estimated_scope_is_explicit(self):
        with tempfile.TemporaryDirectory() as t:
            path,_ = self.fixture(Path(t))
            data = ThermalIMDataset(path, allow_estimated_labels=True, allow_synthetic_fixture=True,
                                    window_size=3, image_size=(16,16))
            self.assertEqual(len(data), 6)
            item = data[0]
            self.assertEqual(tuple(item['rgb'].shape), (3,3,16,16))
            self.assertEqual(item['video_timestamps_us'].tolist(), [0,66667,133333])
            self.assertFalse(item['measured_training_ready'])
            self.assertTrue(item['synthetic_fixture'])
            self.assertFalse(data.audits[0]['paired_gate_passed'])
            self.assertTrue(data.audits[0]['source_projection_consistency_passed'])
            self.assertFalse(data.audits[0]['independent_3d_accuracy_verified'])

    def test_estimated_labels_and_fixture_require_explicit_opt_in(self):
        with tempfile.TemporaryDirectory() as t:
            path,_ = self.fixture(Path(t))
            for kwargs in ({}, {'allow_estimated_labels': True}):
                with self.assertRaises(ValueError): ThermalIMDataset(path, **kwargs)

    def test_wrong_projection_and_video_count_rejected(self):
        for kwargs in ({'bad_projection': True}, {'video_count': 7}):
            with self.subTest(kwargs=kwargs), tempfile.TemporaryDirectory() as t:
                path,_ = self.fixture(Path(t), **kwargs)
                with self.assertRaises(ValueError):
                    ThermalIMDataset(path, allow_estimated_labels=True, allow_synthetic_fixture=True)

    def test_changed_source_and_silent_unit_claim_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            path,wire = self.fixture(Path(t))
            wire['units_status'] = 'publisher_declared_meters'
            path.write_text(json.dumps(wire))
            with self.assertRaises(ValueError):
                ThermalIMDataset(path, allow_estimated_labels=True, allow_synthetic_fixture=True)
            wire['units_status'] = 'source_unit_assumed_meter_not_publisher_declared'
            path.write_text(json.dumps(wire)); (path.parent/'intri.npz').write_bytes(b'changed')
            with self.assertRaises(ValueError):
                ThermalIMDataset(path, allow_estimated_labels=True, allow_synthetic_fixture=True)

    def test_wrong_camera_and_unsafe_object_arrays_are_rejected(self):
        for object_array in (False,True):
            with self.subTest(object_array=object_array), tempfile.TemporaryDirectory() as t:
                path,wire = self.fixture(Path(t)); p=path.parent/'intri.npz'
                K=np.eye(3,dtype=object if object_array else float)
                np.savez(p,RGBT_K=K,RGBT_distortion=np.zeros(5))
                wire['assets']['intrinsics']['sha256']=digest(p);path.write_text(json.dumps(wire))
                with patch('pickle.loads',side_effect=AssertionError('pickle executed')):
                    with self.assertRaises(ValueError):
                        ThermalIMDataset(path,allow_estimated_labels=True,allow_synthetic_fixture=True)

    def test_source_change_during_decode_is_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            path,_=self.fixture(Path(t)); original=av.open
            def changed(*args,**kwargs):
                container=original(*args,**kwargs)
                (path.parent/'README.md').write_text('changed after the initial hash')
                return container
            with patch('research.motion_lab.thermal_im.av.open',side_effect=changed):
                with self.assertRaisesRegex(ValueError,'source changed during decode'):
                    ThermalIMDataset(path,allow_estimated_labels=True,allow_synthetic_fixture=True)


if __name__ == '__main__': unittest.main()
