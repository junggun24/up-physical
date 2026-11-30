"""Actual-source pairing logic on tiny authored file fixtures; not pose accuracy."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import cv2
import numpy as np

from research.motion_lab.public_rgb_data import (
    PublicRGBDataset, extract_published_imgnames, map_smpl24_midpoints, audit_public_subset,
)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class PublicRGBDataTests(unittest.TestCase):
    def fixture(self, root):
        names = [f'/publisher/cam_123/color/20241120_124241_Color_{1732128164725+i*67}.png' for i in range(4)]
        joints = np.zeros((4,24,3),np.float32)
        joints[:,:,1] = np.linspace(0,1,24)
        joints[:,1,0] = -.1; joints[:,2,0] = .1
        joints[:,16,0] = .2; joints[:,17,0] = -.2
        np.savez(root/'pose.npz', joints24=joints, fps=15, imgname=np.array(names,dtype=object))
        frames=[]
        for i,name in enumerate(names):
            p=root/Path(name).name; cv2.imwrite(str(p),np.full((12,16,3),i*30,np.uint8))
            frames.append({'label_index':i,'path':p.name,'sha256':digest(p),
                           'published_basename':p.name,'timestamp_us':(1732128164725+i*67)*1000,
                           'source_url':'https://example.invalid/authored.png'})
        wire={'schema_version':'motion-lab-hum4d-subset-v1',
              'dataset':'HUM4D','license_id':'CC-BY-4.0',
              'source_url':'https://parkyeeun23.github.io/HUM4D/',
              'clips':[{'capture_id':'authored-trial','subject_group_id':'authored-person',
                        'split':'train','pose_path':'pose.npz','pose_sha256':digest(root/'pose.npz'),
                        'label_origin':'publisher_smpl_retargeted_mocap', 'frames':frames}]}
        p=root/'subset.json';p.write_text(json.dumps(wire));return p,wire

    def test_object_imgname_is_read_without_unpickling(self):
        with tempfile.TemporaryDirectory() as t:
            p,_=self.fixture(Path(t))
            with patch('pickle.loads',side_effect=AssertionError('unsafe pickle execution')):
                names=extract_published_imgnames(p.parent/'pose.npz')
            self.assertEqual(len(names),4)
            self.assertIn('cam_123/color/',names[0])

    def test_midpoint_definition_and_proxy_mask(self):
        x=np.arange(2*24*3,dtype=float).reshape(2,24,3)
        out,mask=map_smpl24_midpoints(x)
        np.testing.assert_allclose(out[:,0],(x[:,1]+x[:,2])/2)
        np.testing.assert_allclose(out[:,8],(x[:,16]+x[:,17])/2)
        np.testing.assert_allclose(out[:,7],(out[:,0]+out[:,8])/2)
        self.assertFalse(mask[:,9:11].any())

    def test_explicit_partial_opt_in_and_actual_batch(self):
        with tempfile.TemporaryDirectory() as t:
            p,_=self.fixture(Path(t))
            with self.assertRaises(ValueError):PublicRGBDataset(p)
            data=PublicRGBDataset(p,allow_temporal_only=True,window_size=3,image_size=(8,8))
            self.assertEqual(len(data),2); item=data[0]
            self.assertEqual(tuple(item['rgb'].shape),(3,3,8,8))
            self.assertFalse(item['root_relative_mask'][:,9:11].any())
            self.assertFalse(item['measured_training_ready'])
            self.assertFalse(data.audits[0]['geometric_alignment_verified'])
            self.assertEqual(item['video_timestamps_us'][0].item(),1732128164725000)

    def test_wrong_published_name_or_clock_is_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            p,wire=self.fixture(Path(t))
            wire['clips'][0]['frames'][0]['timestamp_us']+=1
            p.write_text(json.dumps(wire))
            with self.assertRaises(ValueError):audit_public_subset(p)

    def test_changed_rgb_bytes_are_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            p,wire=self.fixture(Path(t))
            (p.parent/wire['clips'][0]['frames'][0]['path']).write_bytes(b'not original')
            with self.assertRaises(ValueError):audit_public_subset(p)

    def test_declared_person_split_leak_is_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            p,wire=self.fixture(Path(t)); other=dict(wire['clips'][0]);other['capture_id']='renamed'
            other['split']='test';wire['clips'].append(other);p.write_text(json.dumps(wire))
            with self.assertRaises(ValueError):audit_public_subset(p)

    def test_rgb_change_during_decode_is_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            p,wire=self.fixture(Path(t));original=cv2.imread;changed=False
            def mutate_after_read(path,*args):
                nonlocal changed
                image=original(path,*args)
                if not changed:
                    Path(path).write_bytes(b'changed after validated read');changed=True
                return image
            with patch('cv2.imread',side_effect=mutate_after_read):
                with self.assertRaises(ValueError):
                    PublicRGBDataset(p,allow_temporal_only=True,window_size=3,image_size=(8,8))

    def test_oversized_fps_member_rejected_before_numpy_load(self):
        with tempfile.TemporaryDirectory() as t:
            p,wire=self.fixture(Path(t));pose=p.parent/'pose.npz'
            with zipfile.ZipFile(pose) as archive:
                members={name:archive.read(name) for name in archive.namelist()}
            members['fps.npy']=b'0'*10000
            with zipfile.ZipFile(pose,'w',compression=zipfile.ZIP_DEFLATED) as archive:
                for name,value in members.items():archive.writestr(name,value)
            wire['clips'][0]['pose_sha256']=digest(pose);p.write_text(json.dumps(wire))
            with patch('numpy.load',side_effect=AssertionError('oversized member reached NumPy')):
                with self.assertRaisesRegex(ValueError,'fps scalar exceeds'):
                    audit_public_subset(p)


if __name__=='__main__':unittest.main()
