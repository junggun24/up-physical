"""Actual authored-tensor optimization checks; no benchmark success fixtures."""
from pathlib import Path
import tempfile
import unittest

import torch
from research.motion_lab.structured_body import default_offsets
from research.motion_lab.tracked_motion_model import TrackedMotionModel
from research.motion_lab.tracked_motion_training import (
    masked_training_loss,augment_training_inputs,save_training_checkpoint,load_training_checkpoint,select_validation_checkpoint,validation_input_coverage,train_tracked_model,
    _code_hashes,
)


class TrackedTrainingTests(unittest.TestCase):
    def test_joint_perturbations_are_constant_across_time_without_changing_source_inputs(self):
        source=self.inputs();source['image_xy'].zero_();original={k:v.clone() for k,v in source.items()}
        noisy=augment_training_inputs(source,torch.Generator().manual_seed(17))
        for key in ('valid_mask','confidence','image_xy'):
            self.assertTrue(torch.equal(noisy[key],noisy[key][:,:1].expand_as(noisy[key])))
        self.assertTrue((~noisy['valid_mask']).any());self.assertTrue(noisy['image_xy'].abs().sum()>0)
        for key in source:torch.testing.assert_close(source[key],original[key])
        torch.testing.assert_close(noisy['relative_dt'],source['relative_dt'])

    def test_checkpoint_pins_camera_label_mapping_dependencies(self):
        hashes=_code_hashes()
        self.assertIn('mpi_inf_3dhp.py',hashes)
        self.assertIn('rgb_dataset.py',hashes)

    def inputs(self):
        return {'rgb':torch.rand(2,9,3,96,96),'image_xy':torch.rand(2,9,33,2)*2-1,
            'confidence':torch.ones(2,9,33),'valid_mask':torch.ones(2,9,33,dtype=torch.bool),
            'frame_valid':torch.ones(2,9,dtype=torch.bool),'relative_dt':torch.full((2,9),.04)}

    def test_invalid_gt_placeholders_never_affect_position_or_velocity_loss(self):
        pred=torch.randn(2,9,17,3,requires_grad=True);target=torch.randn_like(pred)
        mask=torch.ones(2,9,17,dtype=torch.bool);mask[:,4]=False;mask[:,:,9:11]=False
        output={'joints_3d':pred,'direct_joints_3d':pred*.5};dt=torch.full((2,9),.04)
        a=masked_training_loss(output,target,mask,dt)
        changed=target.clone();changed[:,4]=1e7
        b=masked_training_loss(output,changed,mask,dt)
        torch.testing.assert_close(a['total'],b['total']);a['total'].backward()
        self.assertTrue(torch.isfinite(pred.grad).all())

    def test_augmentation_changes_only_RGB_IMAGE_features_with_replayable_rng(self):
        inputs=self.inputs();original={k:v.clone() for k,v in inputs.items()}
        generator=torch.Generator().manual_seed(17);state=generator.get_state()
        out=augment_training_inputs(inputs,generator)
        generator.set_state(state);again=augment_training_inputs(inputs,generator)
        for key in out:torch.testing.assert_close(out[key],again[key])
        for key in inputs:torch.testing.assert_close(inputs[key],original[key])
        self.assertTrue((out['rgb']>=0).all() and (out['rgb']<=1).all())
        torch.testing.assert_close(out['relative_dt'],original['relative_dt'])
        self.assertTrue(torch.equal(out['frame_valid'],original['frame_valid']))
        self.assertFalse(torch.equal(out['valid_mask'],original['valid_mask']))

    def test_optimizer_and_rng_resume_continue_instead_of_reinitializing(self):
        torch.manual_seed(17);inputs=self.inputs();model=TrackedMotionModel(default_offsets())
        optimizer=torch.optim.Adam(model.parameters(),lr=.0025,weight_decay=1e-5)
        generator=torch.Generator().manual_seed(71)
        target=torch.zeros(2,9,17,3);mask=torch.ones(2,9,17,dtype=torch.bool)
        def step(m,o,g):
            m.train();o.zero_grad();result=m(**augment_training_inputs(inputs,g))
            loss=masked_training_loss(result,target,mask,inputs['relative_dt'])['total'];loss.backward();o.step()
        step(model,optimizer,generator)
        with tempfile.TemporaryDirectory() as t:
            path=Path(t)/'own.pt'
            save_training_checkpoint(path,model,optimizer,generator,step=1,metadata={'fixture':True},statistics={})
            step(model,optimizer,generator)
            resumed,resumed_optimizer,resumed_generator,wire=load_training_checkpoint(path,device='cpu',resume=True)
            self.assertEqual(wire['completed_steps'],1)
            step(resumed,resumed_optimizer,resumed_generator)
            for a,b in zip(model.parameters(),resumed.parameters()):torch.testing.assert_close(a,b,atol=1e-7,rtol=1e-6)
            torch.testing.assert_close(generator.get_state(),resumed_generator.get_state())

    def test_feasible_validation_checkpoint_wins_over_lower_infeasible_error(self):
        records=[{'step':1000,'macro_mpjpe_m':.3,'feasible':True,'checkpoint':'a'},
                 {'step':2000,'macro_mpjpe_m':.2,'feasible':False,'checkpoint':'b'}]
        self.assertEqual(select_validation_checkpoint(records)['checkpoint'],'a')
        records[0]['feasible']=False
        selected=select_validation_checkpoint(records)
        self.assertEqual(selected['checkpoint'],'b');self.assertFalse(selected['feasible'])

    def test_legacy_pointwise_checkpoint_keeps_its_original_stochastic_contract(self):
        model=TrackedMotionModel(default_offsets());optimizer=torch.optim.Adam(model.parameters())
        with tempfile.TemporaryDirectory() as t:
            path=Path(t)/'new.pt';old=Path(t)/'legacy.pt'
            wire=save_training_checkpoint(path,model,optimizer,torch.Generator().manual_seed(17),
                step=0,metadata={'authored_legacy_wire_fixture':True},statistics={})
            wire['model_schema']='motion-lab-tracked-image-rgb-fk-v1'
            wire['model_config'].pop('temporal_dropout',None);torch.save(wire,old)
            restored,_,_,_=load_training_checkpoint(old,device='cpu')
            self.assertEqual(restored.config['temporal_dropout'],'pointwise')
            self.assertIs(type(restored.temporal[0].dropout),torch.nn.Dropout)

    def test_input_coverage_preflight_never_uses_gt_and_rejects_known_frontend_failure(self):
        class Dataset:pass
        data=Dataset();data.segments=[{'segment_id':'source-only',
            'arrays':{'frame_valid':torch.ones(20,dtype=torch.bool).numpy()},'target':'MUST NOT READ'}]
        data.windows=[(0,0,9),(0,4,13),(0,8,17),(0,11,20)]
        self.assertTrue(validation_input_coverage(data)['passes_all_clips'])
        summary=validation_input_coverage(data)['clips'][0]
        self.assertEqual(summary['native_frames'],20)
        self.assertEqual(summary['emittable_current_frames'],20)
        self.assertEqual(summary['window_count'],4)
        data.segments[0]['arrays']['frame_valid'][:10]=False
        self.assertFalse(validation_input_coverage(data)['passes_all_clips'])
        self.assertEqual(validation_input_coverage(data)['clips'][0]['tracking_missing_frames'],10)
        train=Dataset();train.split='train';train.manifest_sha256='a'*64
        data.split='validation';data.manifest_sha256='a'*64
        with tempfile.TemporaryDirectory() as t:
            output=Path(t)/'must-not-start'
            with self.assertRaisesRegex(ValueError,'coverage'):
                train_tracked_model(train,data,output,device='mps')
            self.assertFalse(output.exists())


if __name__=='__main__':unittest.main()
