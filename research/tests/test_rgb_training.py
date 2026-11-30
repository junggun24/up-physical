"""Own authored RGB fixtures exercise learning mechanics, not real accuracy."""
import json
from pathlib import Path
import tempfile
import unittest

import torch
from torch.utils.data import Dataset

from research.motion_lab.rgb_training import (
    TinyRGBMotionModel, infer_training_offsets, train_rgb, load_rgb_checkpoint,
    _evaluate, _samples,
)
from research.motion_lab.structured_body import default_offsets, forward_kinematics, identity_6d, PARENTS


class Fixture(Dataset):
    def __init__(self, split='train', capture='a', subject='a', scale=1.):
        self.split, self.capture, self.subject, self.scale = split, capture, subject, scale
        self.audits = [{'paired_gate_passed': True, 'measured_training_ready': False,
                        'purpose': 'synthetic_fixture'}]
    def __len__(self): return 4
    def __getitem__(self, index):
        rgb = torch.zeros(3, 3, 24, 24)
        rgb[:, index % 2] = .7
        rotations = identity_6d((3, 17))
        # Two colored images encode distinct, temporally constant arm poses.
        if index % 2:
            rotations[:, 11] = torch.tensor([0., 1., 0., -1., 0., 0.])
        points = forward_kinematics(rotations, torch.zeros(3, 3), default_offsets()*self.scale)
        mask = torch.ones(3, 17, dtype=torch.bool); mask[:, 9:11] = False
        return {'rgb': rgb, 'joints_3d_root_relative': points, 'root_relative_mask': mask,
                'video_timestamps_us': torch.tensor([0, 33333, 66667])+index*100000, 'split': self.split,
                'capture_id': self.capture, 'subject_group_id': self.subject,
                'joint_definition': 'authored-rgb-training-fixture-v1',
                'synthetic_fixture': True, 'measured_training_ready': False,
                'raw_source_hashes_json': json.dumps([self.capture.encode().hex().ljust(64, '0')])}


class RGBTrainingTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.threads = torch.get_num_threads(); torch.set_num_threads(1)
    @classmethod
    def tearDownClass(cls): torch.set_num_threads(cls.threads)

    def test_model_predicts_rotations_and_fixed_body_with_rgb_gradients(self):
        model = TinyRGBMotionModel(channels=8)
        images = torch.rand(2, 3, 3, 24, 24, requires_grad=True)
        points = model(images, default_offsets())
        self.assertEqual(tuple(points.shape), (2, 3, 17, 3))
        torch.testing.assert_close(points[:, :, 0], torch.zeros(2, 3, 3))
        for j, p in enumerate(PARENTS[1:], 1):
            torch.testing.assert_close((points[:, :, j]-points[:, :, p]).norm(dim=-1),
                                       default_offsets()[j].norm().expand(2,3), atol=1e-6, rtol=1e-5)
        points[..., 13, 1].sum().backward()
        self.assertTrue(torch.isfinite(images.grad).all())
        self.assertGreater(images.grad.abs().sum().item(), 0.)

    def test_only_supplied_training_targets_determine_body(self):
        inferred = infer_training_offsets([Fixture(scale=1.)[i] for i in range(4)])
        doubled = infer_training_offsets([Fixture(scale=2.)[i] for i in range(4)])
        torch.testing.assert_close(doubled[[2,3,5,6,12,13,15,16]],
                                   inferred[[2,3,5,6,12,13,15,16]]*2)

    def test_real_optimize_reload_and_baselines(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/'run'
            report = train_rgb(Fixture(), Fixture('validation','b','b'), path,
                               device='cpu', steps=60, max_seconds=15, batch_size=4,
                               channels=8, allow_synthetic=True)
            self.assertEqual(report['completed_steps'], 60)
            self.assertLess(report['final_train']['mpjpe_m'], report['initial_train']['mpjpe_m'])
            self.assertFalse(report['real_video_quality_verified'])
            self.assertTrue(report['checkpoint_replay']['passed'])
            model, offsets, meta = load_rgb_checkpoint(path/'checkpoint.pt', device='cpu')
            self.assertEqual(meta['body_source'], 'training_labels_only_shared_reference_body')
            self.assertEqual(tuple(model(Fixture()[0]['rgb'][None], offsets).shape), (1,3,17,3))
            self.assertIn('train_mean_pose', report['validation_baselines'])
            with self.assertRaises(FileExistsError):
                train_rgb(Fixture(), Fixture('validation','b','b'), path, device='cpu',
                          steps=1, max_seconds=10, allow_synthetic=True)

    def test_split_and_fixture_guards(self):
        with tempfile.TemporaryDirectory() as folder:
            for train, val, kwargs in (
                (Fixture(), Fixture('validation','b','b'), {}),
                (Fixture(), Fixture('validation','a','b'), {'allow_synthetic':True}),
                (Fixture(), Fixture('validation','b','a'), {'allow_synthetic':True}),
            ):
                with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                    train_rgb(train,val,Path(folder)/'no', device='cpu', steps=1,
                              max_seconds=10, **kwargs)
        with self.assertRaises(ValueError): TinyRGBMotionModel(channels=0)

    def test_reproduction_only_reports_absent_held_out_evaluation(self):
        with tempfile.TemporaryDirectory() as folder:
            report = train_rgb(Fixture(),None,Path(folder)/'reproduction',device='cpu',steps=2,
                               max_seconds=10,channels=8,allow_synthetic=True,
                               evaluation_protocol='reproduction_only')
            self.assertFalse(report['held_out_evaluation'])
            self.assertIsNone(report['final_validation'])
            self.assertEqual(report['validation_baselines'],{})
            with self.assertRaises(ValueError):
                train_rgb(Fixture(),None,Path(folder)/'invalid',device='cpu',steps=1,
                          max_seconds=10,allow_synthetic=True)

    def test_published_gate_requires_explicit_opt_in_and_real_source_hashes(self):
        class Published(Fixture):
            def __getitem__(self,index):
                item = super().__getitem__(index)
                item.update(synthetic_fixture=False,published_dataset_training_ready=True)
                return item
        class MissingHash(Published):
            def __getitem__(self,index):
                item=super().__getitem__(index); item['raw_source_hashes_json']='[]'; return item
        with tempfile.TemporaryDirectory() as folder:
            for data, kwargs in ((Published(),{}),(MissingHash(),{'allow_published_dataset':True})):
                with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                    train_rgb(data,None,Path(folder)/'invalid',steps=1,max_seconds=10,
                              evaluation_protocol='reproduction_only',**kwargs)
            report=train_rgb(Published(),None,Path(folder)/'approved',device='cpu',steps=1,
                             max_seconds=10,channels=8,allow_published_dataset=True,
                             evaluation_protocol='reproduction_only')
            self.assertTrue(report['published_dataset_opt_in'])
            self.assertFalse(report['synthetic_fixture_used'])

    def test_temporal_only_audit_never_becomes_full_geometry_or_held_out(self):
        class Temporal(Fixture):
            def __init__(self,*args):
                super().__init__(*args)
                self.audits=[{'paired_gate_passed':False,'published_temporal_pair_passed':True,
                              'geometric_alignment_verified':False}]
            def __getitem__(self,index):
                item=super().__getitem__(index)
                item.update(synthetic_fixture=False,published_dataset_training_ready=True)
                return item
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                train_rgb(Temporal(),Temporal('validation','b','b'),Path(folder)/'invalid',
                          device='cpu',steps=1,max_seconds=10,allow_published_dataset=True)
            with self.assertRaises(ValueError):
                train_rgb(Fixture(),Temporal('validation','b','b'),Path(folder)/'mixed',
                          device='cpu',steps=1,max_seconds=10,allow_synthetic=True,
                          allow_published_dataset=True)
            report=train_rgb(Temporal(),None,Path(folder)/'diagnostic',device='cpu',steps=1,
                             max_seconds=10,channels=8,allow_published_dataset=True,
                             evaluation_protocol='reproduction_only')
            self.assertFalse(report['geometric_alignment_verified'])
            self.assertFalse(report['held_out_evaluation'])
            self.assertEqual(report['training_data_scope'],'published_temporal_only_diagnostic')

    def test_overlap_selects_one_rotation_pose_instead_of_averaging_xyz(self):
        class Overlap(Fixture):
            def __len__(self): return 2
            def __getitem__(self,index):
                item=super().__getitem__(0)
                item['rgb']=torch.full_like(item['rgb'],float(index))
                item['video_timestamps_us']+=index*33333
                # Use exact regular times so repeated original targets agree.
                item['video_timestamps_us']=torch.arange(3)*33333+index*33333
                return item
        class Context(torch.nn.Module):
            def forward(self,rgb,offsets):
                angle=rgb[:,0,0,0,0]*torch.pi/2
                rotations=identity_6d((len(rgb),3,17))
                rotations[:,:,0,0]=angle.cos()[:,None]
                rotations[:,:,0,1]=angle.sin()[:,None]
                rotations[:,:,0,3]=-angle.sin()[:,None]
                rotations[:,:,0,4]=angle.cos()[:,None]
                return forward_kinematics(rotations,torch.zeros(len(rgb),3,3),offsets)
        samples=_samples(Overlap(),allow_synthetic=True)
        result=_evaluate(Context(),default_offsets(),samples,torch.device('cpu'),2)
        self.assertLess(result['fixed_bone_length_max_error_m'],1e-6)
        self.assertEqual(result['unique_capture_frames'],4)

    def test_velocity_weight_is_explicit_bounded_and_reported(self):
        with tempfile.TemporaryDirectory() as folder:
            for bad in (-1,float('nan'),True):
                with self.subTest(weight=bad), self.assertRaises(ValueError):
                    train_rgb(Fixture(),None,Path(folder)/'invalid',device='cpu',steps=1,
                              max_seconds=10,allow_synthetic=True,evaluation_protocol='reproduction_only',
                              velocity_loss_weight=bad)
            report=train_rgb(Fixture(),None,Path(folder)/'weighted',device='cpu',steps=1,
                             max_seconds=10,channels=8,allow_synthetic=True,
                             evaluation_protocol='reproduction_only',velocity_loss_weight=.03)
            self.assertEqual(report['loss_weights']['velocity_m_per_s_mse'],.03)


if __name__ == '__main__': unittest.main()
