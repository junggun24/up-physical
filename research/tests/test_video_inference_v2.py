"""Frozen learned-v2 video inference plumbing, not real-3D accuracy tests."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np
import torch

from research.motion_lab.data import JOINT_NAMES
from research.motion_lab.model_v2 import TemporalPoseModelV2
from research.motion_lab.training_v2 import VERSION
from research.motion_lab.video import save_observations
from research.motion_lab.video_inference_v2 import normalize_frame_v2, infer_frames_v2, reconstruct
from research.tests.test_video import observation_wire


def observations(n=40):
    wire=observation_wire();first=wire['frames'][0];frames=[]
    wire['range']['duration_us']=max(100000,round(n*1e6/30))
    for i in range(n):
        f=copy.deepcopy(first);f.update(timestamp_us=round(i*1e6/30),source_time_us=round(i*1e6/30),source_pts=30+i)
        frames.append(f)
    wire['frames']=frames
    return wire


def checkpoint(path):
    model=TemporalPoseModelV2(channels=16,blocks=1)
    root=Path(__file__).resolve().parents[1]/'motion_lab'
    identity={'model':model.config,'canonical_skeleton':'motion-lab-canonical-body-v2','fps':30,
        'context_frames':model.receptive_field,'initialization':'random diagnostic, no accuracy claim',
        'implementation_sha256':{n:hashlib.sha256((root/n).read_bytes()).hexdigest()
            for n in ['model_v2.py','training_v2.py','skeleton_v2.py','dataset_v2.py']},
        'sources':[{'source_id':'self-authored-test','source_type':'synthetic','sha256':'c'*64}]}
    torch.save({'version':VERSION,'joint_names':list(JOINT_NAMES),'step':0,
                'identity':identity,'model_state':model.state_dict()},path)


class VideoInferenceV2Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):torch.set_num_threads(1)

    def test_canonical_pixel_adapter_masks_head_and_preserves_original(self):
        f=observations(1)['frames'][0];before=copy.deepcopy(f)
        # The adapter derives pelvis/thorax from their contributing endpoints.
        f['xy'][0]=[.1,.1];f['xy'][8]=[.2,.2]
        f['confidence'][1]=.7;f['confidence'][4]=.8
        f['confidence'][11]=.6;f['confidence'][14]=.9
        x=normalize_frame_v2(f,width=640,height=480,focal_px=480,delta_seconds=1/30)
        pelvis=(np.array(f['xy'][1])+f['xy'][4])/2
        expected=(np.array(f['xy'][3])-pelvis)*[640/480,-1]
        np.testing.assert_allclose(x[3,:2],expected,atol=1e-6)
        np.testing.assert_array_equal(x[[9,10],:4],0)
        self.assertAlmostEqual(float(x[0,2]),.7,places=6)
        self.assertAlmostEqual(float(x[8,2]),.6,places=6)
        np.testing.assert_allclose(x[0,:2],0,atol=1e-7)
        self.assertEqual(f['raw_landmarks'],before['raw_landmarks'])

    def test_missing_torso_and_non30_cadence_are_null_context_barriers(self):
        a=observations(16);a['frames'][4]['observed'][1]=False
        a['frames'][8].update(status='missing',observed=[False]*17)
        # One 66,667us interval must not become an invented 30Hz sample.
        for f in a['frames'][12:]:f['timestamp_us']+=33333;f['source_time_us']+=33333
        model=TemporalPoseModelV2(channels=16,blocks=1)
        out,meta=infer_frames_v2(a,model,torch.device('cpu'))
        for i in [4,8,12]:self.assertIsNone(out[i]['joints_3d'])
        self.assertEqual(out[12]['inference_exclusion'],'cadence_not_30hz')
        b=copy.deepcopy(a)
        for f in b['frames'][:8]:f['xy'][13][0]+=.3
        out2,_=infer_frames_v2(b,model,torch.device('cpu'))
        for i in range(9,16):self.assertEqual(out[i]['joints_3d'],out2[i]['joints_3d'])
        self.assertFalse(meta['retimed'])

    def test_batch_sizes_keep_pts_raw_observations_and_predictions(self):
        a=observations(35);model=TemporalPoseModelV2(channels=16,blocks=2)
        one,meta=infer_frames_v2(a,model,torch.device('cpu'),batch_size=1)
        many,_=infer_frames_v2(a,model,torch.device('cpu'),batch_size=11)
        self.assertEqual(meta['focal_origin'],'assumed_display_height')
        for f,p,q in zip(a['frames'],one,many):
            for key in ['timestamp_us','source_time_us','source_pts','time_base']:self.assertEqual(p[key],f[key])
            self.assertEqual(p['observation_xy'],f['xy']);self.assertEqual(p['observed'],f['observed'])
            self.assertFalse(p['model_observed'][9]);self.assertFalse(p['model_observed'][10])
            np.testing.assert_allclose(p['joints_3d'],q['joints_3d'],atol=1e-6)

    def test_ntsc_cadence_is_not_retimed_and_24fps_is_not_inferred(self):
        model=TemporalPoseModelV2(channels=16,blocks=1)
        for rate,expected in [(30000/1001,True),(24,False)]:
            with self.subTest(rate=rate):
                wire=observations(12)
                for i,f in enumerate(wire['frames']):
                    f['timestamp_us']=round(i*1e6/rate);f['source_time_us']=f['timestamp_us']
                out,meta=infer_frames_v2(wire,model,torch.device('cpu'))
                self.assertEqual(all(f['joints_3d'] is not None for f in out),expected)
                if not expected:self.assertTrue(all(f['joints_3d'] is None for f in out))
                self.assertEqual([f['timestamp_us'] for f in out],[f['timestamp_us'] for f in wire['frames']])
                self.assertFalse(meta['retimed'])
                self.assertAlmostEqual(meta['cadence']['original_median_fps'],rate,places=2)

    def test_frozen_checkpoint_identity_and_atomic_publication(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);op=root/'obs.json';cp=root/'cp.pt';out=root/'result.json'
            save_observations(observations(8),op);checkpoint(cp)
            d=reconstruct(op,cp,out,device='cpu')
            self.assertEqual(d['reconstruction_method'],'canonical_tcn_v2')
            self.assertEqual(d['summary']['inferred_frames'],8)
            self.assertEqual(d['checkpoint']['sha256'],hashlib.sha256(cp.read_bytes()).hexdigest())
            self.assertEqual(d['runtime']['parameter_device'],'cpu')
            with self.assertRaises(FileExistsError):reconstruct(op,cp,out,device='cpu')
            state=torch.load(cp,weights_only=True,map_location='cpu')
            state['identity']['implementation_sha256']['model_v2.py']='0'*64;torch.save(state,cp)
            with self.assertRaisesRegex(ValueError,'implementation identity'):reconstruct(op,cp,root/'bad.json',device='cpu')
            self.assertFalse((root/'bad.json').exists())

    def test_replaced_input_or_checkpoint_never_publishes_wrong_identity(self):
        for which in ['observations','checkpoint']:
            with self.subTest(which=which),tempfile.TemporaryDirectory() as td:
                root=Path(td);op=root/'obs.json';cp=root/'cp.pt';out=root/'result.json'
                save_observations(observations(8),op);checkpoint(cp)
                def replace(*args,**kwargs):
                    frames,meta=infer_frames_v2(*args,**kwargs)
                    (op if which=='observations' else cp).write_bytes(b'replaced during forward')
                    return frames,meta
                with patch('research.motion_lab.video_inference_v2.infer_frames_v2',side_effect=replace):
                    with self.assertRaisesRegex(ValueError,'input changed'):reconstruct(op,cp,out,device='cpu')
                self.assertFalse(out.exists())

    def test_world_coordinates_and_nonfinite_or_missing_gpu_are_not_accepted(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);op=root/'obs.json';cp=root/'cp.pt';out=root/'result.json';checkpoint(cp)
            wire=observations(5);wire['frames'][0]['world_landmarks']=[[1,2,3]]*33
            op.write_text(json.dumps(wire))
            with self.assertRaisesRegex(ValueError,'observation frame'):reconstruct(op,cp,out,device='cpu')
            save_observations(observations(5),root/'valid.json')
            with patch('torch.cuda.is_available',return_value=False):
                with self.assertRaisesRegex(RuntimeError,'CUDA'):reconstruct(root/'valid.json',cp,out,device='cuda')
            self.assertFalse(out.exists())
            with self.assertRaises(ValueError):infer_frames_v2(observations(5),TemporalPoseModelV2(),torch.device('cpu'),focal_px=float('nan'))


if __name__=='__main__':unittest.main()
