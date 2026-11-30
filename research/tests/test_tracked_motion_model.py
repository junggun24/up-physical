"""Authored tensor fixtures verify own 3D model contracts, not pose quality."""
import unittest
import torch

from research.motion_lab.structured_body import default_offsets,PARENTS
from research.motion_lab.tracked_motion_model import TrackedMotionModel, map_image33_to_body17


class TrackedMotionModelTests(unittest.TestCase):
    def test_temporal_dropout_shares_channel_mask_across_all_time_positions(self):
        model=TrackedMotionModel(default_offsets()).train();torch.manual_seed(17)
        for block in model.temporal:
            dropped=block.dropout(torch.ones(32,128,9))
            self.assertTrue(torch.equal(dropped,dropped[:,:,:1].expand_as(dropped)))
            self.assertTrue((dropped==0).any());self.assertTrue((dropped>0).any())

    def inputs(self):
        return {'rgb':torch.rand(2,9,3,96,96),
            'image_xy':torch.rand(2,9,33,2)*2-1,
            'confidence':torch.full((2,9,33),.9),'valid_mask':torch.ones(2,9,33,dtype=torch.bool),
            'frame_valid':torch.ones(2,9,dtype=torch.bool),'relative_dt':torch.full((2,9),.04)}

    def test_image_only_mapping_keeps_anatomical_sides_and_midpoints(self):
        x=torch.arange(33*2,dtype=torch.float32).reshape(1,1,33,2)
        c=torch.ones(1,1,33);m=torch.ones(1,1,33,dtype=torch.bool)
        q,confidence,valid=map_image33_to_body17(x,c,m)
        torch.testing.assert_close(q[...,1,:],x[...,24,:]);torch.testing.assert_close(q[...,4,:],x[...,23,:])
        torch.testing.assert_close(q[...,11,:],x[...,11,:]);torch.testing.assert_close(q[...,14,:],x[...,12,:])
        torch.testing.assert_close(q[...,0,:],(x[...,23,:]+x[...,24,:])/2)
        self.assertFalse(valid[...,9:11].any())

    def test_actual_model_has_learned_3d_heads_and_frozen_body(self):
        model=TrackedMotionModel(default_offsets());data=self.inputs();out=model(**data)
        self.assertEqual(tuple(out['joints_3d'].shape),(2,9,17,3))
        self.assertEqual(tuple(out['direct_joints_3d'].shape),(2,9,17,3))
        self.assertTrue(torch.isfinite(out['joints_3d']).all())
        self.assertTrue(torch.equal(out['joints_3d'][:,:,0],torch.zeros(2,9,3)))
        for j,p in enumerate(PARENTS[1:],1):
            torch.testing.assert_close((out['joints_3d'][:,:,j]-out['joints_3d'][:,:,p]).norm(dim=-1),
                model.fixed_offsets_m[j].norm().expand(2,9),atol=1e-5,rtol=1e-5)
        self.assertFalse(model.fixed_offsets_m.requires_grad)
        loss=out['joints_3d'].square().mean()+out['direct_joints_3d'].square().mean();loss.backward()
        self.assertGreater(float(model.direct_head.weight.grad.abs().sum()),0)
        self.assertGreater(float(model.rotation_head.weight.grad.abs().sum()),0)
        self.assertTrue(all(torch.isfinite(p.grad).all() for p in model.parameters() if p.grad is not None))
        self.assertTrue(200000<=sum(p.numel() for p in model.parameters())<=800000)

    def test_missing_detection_remains_explicit_and_nonfinite_missing_xy_is_masked(self):
        data=self.inputs();data['frame_valid'][:,4]=False;data['valid_mask'][:,4]=False
        data['confidence'][:,4]=0;data['image_xy'][:,4]=float('nan')
        out=TrackedMotionModel(default_offsets())(**data)
        self.assertTrue(torch.isfinite(out['joints_3d']).all())
        self.assertFalse(out['tracking_frame_valid'][:,4].any())
        self.assertFalse(out['observed_joint_mask17'][:,4].any())

    def test_gt_world_camera_person_and_absolute_ids_cannot_enter_forward(self):
        model=TrackedMotionModel(default_offsets());data=self.inputs()
        for key in ('world_landmarks','target_3d','camera_K','subject_id','source_frame_indices'):
            with self.assertRaises(TypeError):model(**data,**{key:torch.zeros(1)})
        data['relative_dt'][:]=0
        with self.assertRaises(ValueError):model(**data)

    def test_present_person_with_occluded_joints_keeps_presence_without_fabricated_2d(self):
        data=self.inputs();data['valid_mask'][:]=False;data['confidence'][:]=0
        data['image_xy'][:]=float('nan')
        out=TrackedMotionModel(default_offsets())(**data)
        self.assertTrue(out['tracking_frame_valid'].all())
        self.assertFalse(out['observed_joint_mask17'].any())
        self.assertTrue(torch.isfinite(out['joints_3d']).all())


if __name__=='__main__':unittest.main()
