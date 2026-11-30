"""Small, explicit training reproduction diagnostics, not video accuracy tests."""
import tempfile
from pathlib import Path
import unittest

import numpy as np
import torch

from research.motion_lab.data import PoseSequence, save_sequence
from research.motion_lab.model_v2 import TemporalPoseModelV2
from research.motion_lab.training_v2 import (fit_overfit, predict_checkpoint, make_sample,
                                             structured_loss, predict_features)


def sequence(source='authored', n=45):
    p=np.array([[0,0,0],[-.12,0,0],[-.12,-.42,0],[-.12,-.84,0],
        [.12,0,0],[.12,-.42,0],[.12,-.84,0],[0,.23,0],[0,.46,0],
        [0,.52,0],[0,.70,0],[.18,.46,0],[.46,.46,0],[.72,.46,0],
        [-.18,.46,0],[-.46,.46,0],[-.72,.46,0]],dtype=np.float32)
    p=np.broadcast_to(p,(n,17,3)).copy()
    phase=np.linspace(0,2*np.pi,n)
    p[:,12,1]+=.14*np.sin(phase);p[:,13,1]+=.28*np.sin(phase)
    p[:,12,2]+=.09*np.cos(phase);p[:,13,2]+=.18*np.cos(phase)
    mask=np.ones((n,17),bool);mask[:,9:11]=False
    return PoseSequence(source,source,np.rint(np.arange(n)*1e6/30).astype(np.int64),p,mask,
        {'source_type':'synthetic','rights_basis':'self-authored moving diagnostic, not measured motion',
         'canonical_skeleton':'motion-lab-canonical-body-v2','resampling':{'target_fps':30}})


class TrainingV2Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):torch.set_num_threads(1)

    def test_decoder_canonical_centers_and_real_gradient(self):
        model=TemporalPoseModelV2(channels=24,blocks=2)
        x=torch.randn(2,19,17,5);p=model(x)
        self.assertEqual(p.shape,(2,19,17,3))
        torch.testing.assert_close(p[:,:,0],torch.zeros_like(p[:,:,0]))
        torch.testing.assert_close((p[:,:,1]+p[:,:,4])/2,p[:,:,0],atol=1e-6,rtol=0)
        torch.testing.assert_close((p[:,:,11]+p[:,:,14])/2,p[:,:,8])
        torch.testing.assert_close(p[:,:,7],p[:,:,8]/2)
        p.square().mean().backward()
        self.assertTrue(any(v.grad is not None and v.grad.abs().sum()>0 for v in model.parameters()))
        self.assertTrue(torch.isfinite(p).all())

    def test_projection_corruption_and_head_exclusion(self):
        seq=sequence();x,y,mask=make_sample(seq,yaw=.5,noise_std=.003,dropout=.2,rng=np.random.default_rng(4))
        self.assertEqual(x.shape,(45,17,5));self.assertFalse(mask[:,9:11].any())
        self.assertTrue(np.any(x[:,:,3]==0));self.assertTrue(np.isfinite(x).all())
        self.assertTrue(mask[:,0].all())
        np.testing.assert_allclose(y[:,0],0,atol=1e-6)
        np.testing.assert_allclose(y[:,0],(y[:,1]+y[:,4])/2,atol=1e-6)
        np.testing.assert_allclose(x[:,0,:2],0,atol=1e-6)

    def test_velocity_and_bone_terms_detect_static_or_collapsed_pose(self):
        _,y,mask=make_sample(sequence(n=9));target=torch.tensor(y)[None];m=torch.tensor(mask)[None]
        exact=structured_loss(target,target,m)
        frozen=target[:,4:5].expand_as(target)
        error=structured_loss(frozen,target,m)
        collapsed=target.clone();collapsed[:,:,11]=collapsed[:,:,14]
        body=structured_loss(collapsed,target,m)
        self.assertAlmostEqual(float(exact['total']),0,places=7)
        self.assertGreater(float(error['velocity']),0)
        self.assertGreater(float(body['bone']),0)

    def test_centered_window_predictions_are_batch_independent(self):
        torch.manual_seed(5);model=TemporalPoseModelV2(channels=16,blocks=2)
        x,_,_=make_sample(sequence(n=25))
        a=predict_features(model,x,torch.device('cpu'),batch_size=1)
        b=predict_features(model,x,torch.device('cpu'),batch_size=9)
        np.testing.assert_allclose(a,b,atol=1e-6)
        # The contract repeats RAW endpoints before temporal convolutions;
        # padding intermediate activations at the unpadded clip is different.
        half=model.receptive_field//2
        padded=x[np.clip(np.arange(-half,len(x)+half),0,len(x)-1)]
        with torch.no_grad():full=model(torch.tensor(padded)[None])[0,half:-half].numpy()
        np.testing.assert_allclose(a,full,atol=1e-6)

    def test_overfit_and_exact_cpu_resume_have_honest_scope(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);path=root/'source.json';save_sequence(sequence(),path)
            opts=dict(device='cpu',channels=24,blocks=2,batch_size=8,learning_rate=.003,
                      seed=9,noise_std=0,dropout=0,random_yaw=False,max_seconds=20)
            full=fit_overfit([path],root/'full',steps=240,**opts)
            self.assertLess(full['final']['mean_mpjpe_m'],full['initial']['mean_mpjpe_m']*.6)
            self.assertEqual(full['scope'],'training-source reproduction; no held-out generalization claim')
            fit_overfit([path],root/'part',steps=30,**opts)
            resumed=fit_overfit([path],root/'resumed',steps=240,resume=root/'part/checkpoint.pt',**opts)
            a=torch.load(root/'full/checkpoint.pt',weights_only=True,map_location='cpu')
            b=torch.load(root/'resumed/checkpoint.pt',weights_only=True,map_location='cpu')
            self.assertEqual(resumed['completed_steps'],240)
            for k in a['model_state']:torch.testing.assert_close(a['model_state'][k],b['model_state'][k],rtol=0,atol=0)
            export=predict_checkpoint(root/'full/checkpoint.pt',[path],device='cpu')
            self.assertEqual(export['clips'][0]['source_id'],'authored')
            self.assertTrue(export['clips'][0]['training_source_reused'])
            # Valid root is retained for consumers; zero-root exclusion belongs
            # inside each loss/metric, not the exported validity contract.
            from research.motion_lab.reproduction import reproduction_metrics
            c=export['clips'][0]
            independent=reproduction_metrics(c['reference'],c['prediction'],c['timestamps_us'],c['valid_mask'])
            self.assertGreater(independent['counts']['pose_joint_samples'],0)
            a['identity']['implementation_sha256']['model_v2.py']='0'*64
            torch.save(a,root/'changed-identity.pt')
            with self.assertRaisesRegex(ValueError,'implementation identity'):
                predict_checkpoint(root/'changed-identity.pt',[path],device='cpu')

    def test_legacy_estimated_duplicate_and_tiny_deadline_fail(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);p=root/'x.json';s=sequence();s.provenance.pop('canonical_skeleton');save_sequence(s,p)
            with self.assertRaisesRegex(ValueError,'canonical'):fit_overfit([p],root/'bad',steps=1,device='cpu')
            s=sequence();s.provenance['source_type']='estimated';p2=root/'e.json';save_sequence(s,p2)
            with self.assertRaisesRegex(ValueError,'estimated'):fit_overfit([p2],root/'bad2',steps=1,device='cpu')
            p3=root/'good.json';save_sequence(sequence(),p3)
            with self.assertRaisesRegex(ValueError,'duplicate'):fit_overfit([p3,p3],root/'bad3',steps=1,device='cpu')
            with self.assertRaises(TimeoutError):fit_overfit([p3],root/'bad4',steps=1,device='cpu',max_seconds=1e-12)
            self.assertFalse((root/'bad4/report.json').exists())


if __name__=='__main__':unittest.main()
