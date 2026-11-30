"""Authored fixtures verify split, sampling and train-only statistic invariants."""
import unittest
import json,tempfile
from pathlib import Path
import numpy as np
import torch

from research.motion_lab.structured_body import default_offsets,forward_kinematics,identity_6d
from research.motion_lab.tracked_motion_data import (
    validate_registry,window_spans,balanced_training_statistics,BalancedWindowSampler,_targets_from_camera_points,TrackedPoseDataset,
    fit_planar_baseline,planar_predictions,image_relative17,tracking_window_spans,
)


class TrackedMotionDataTests(unittest.TestCase):
    def spec(self,subject,split,video_hash,annotation_hash):
        return {'segment_id':subject+'-q0','subject_id':subject,'capture_id':subject+'-Seq1',
            'split':split,'source_video_sha256':video_hash*64,'annotation_sha256':annotation_hash*64,
            'camera_id':0,'fps':25,'frame_start':10,'frame_stop':30,'source_video_frame_count':100}

    def segment(self,subject,scale,count=20):
        pose=forward_kinematics(identity_6d((17,)),torch.zeros(3),default_offsets()*scale)
        target=pose.repeat(count,1,1);mask=torch.ones(count,17,dtype=torch.bool);mask[:,9:11]=False
        return {'segment_id':subject+'-q0','subject_id':subject,'capture_id':subject+'-Seq1','split':'train',
            'target':target,'target_mask':mask,'source_frame_indices':np.arange(count)}

    def test_subject_capture_or_original_source_cannot_cross_splits(self):
        a=self.spec('S1','train','a','b');b=self.spec('S4','validation','c','d')
        self.assertEqual(validate_registry([a,b])['subjects']['train'],['S1'])
        for key in ('subject_id','capture_id','source_video_sha256','annotation_sha256'):
            bad=dict(b);bad[key]=a[key]
            with self.assertRaises(ValueError):validate_registry([a,bad])
        bad=dict(a);bad['segment_id']='other';bad['frame_start']=20;bad['frame_stop']=40
        with self.assertRaises(ValueError):validate_registry([a,bad])

    def test_windows_do_not_bridge_gap_and_tail_covers_last_frame(self):
        ids=np.r_[np.arange(11),np.arange(20,31)]
        times=ids*40000
        spans=window_spans(ids,times,window_size=9,stride=4,max_gap_us=60000)
        self.assertEqual(spans,[(0,9),(2,11),(11,20),(13,22)])
        for start,end in spans:self.assertTrue((np.diff(ids[start:end])==1).all())
        with self.assertRaises(ValueError):window_spans(np.array([4,2,1],dtype=np.uint64),np.arange(3),9,4,60000)

    def test_body_and_mean_balance_people_segments_not_video_fps_or_window_overlap(self):
        segments=[self.segment('S1',1,10),self.segment('S2',2,200),self.segment('S3',4,10)]
        stats=balanced_training_statistics(segments)
        reference=self.segment('ref',7/3,1)['target'][0]
        keep=[i for i in range(17) if i not in (9,10)]
        torch.testing.assert_close(stats['mean_pose'][keep],reference[keep])
        torch.testing.assert_close(stats['fixed_offsets_m'][1:9].norm(dim=-1),default_offsets()[1:9].norm(dim=-1)*2)
        self.assertEqual(stats['unique_training_frames'],220)
        self.assertEqual(stats['subject_ids'],['S1','S2','S3'])
        bad=self.segment('S5',4);bad['split']='test'
        with self.assertRaises(ValueError):balanced_training_statistics(segments+[bad])
        duplicate=dict(segments[0]);duplicate['segment_id']='overlap'
        with self.assertRaises(ValueError):balanced_training_statistics(segments+[duplicate])

    def test_person_segment_sampler_is_reproducible_and_not_fps_weighted(self):
        segments=[self.segment('S1',1),self.segment('S2',2),self.segment('S3',3)]
        windows=[(0,0,9)]+[(1,i,i+9) for i in range(50)]+[(2,i,i+9) for i in range(100)]
        sampler=BalancedWindowSampler(segments,windows);generator=torch.Generator().manual_seed(17)
        state=generator.get_state();first=sampler.draw(6000,generator)
        generator.set_state(state);self.assertEqual(first,sampler.draw(6000,generator))
        counts=np.bincount([windows[i][0] for i in first],minlength=3)
        self.assertTrue(np.all(np.abs(counts-2000)<180),counts)

    def test_invalid_source_hip_masks_gt_without_removing_native_frame(self):
        raw=np.ones((3,28,3));raw[:,:,2]=3.;raw[1,23,2]=0
        target,mask=_targets_from_camera_points(raw)
        self.assertEqual(target.shape,(3,17,3))
        self.assertFalse(mask[1].any())
        self.assertTrue(mask[0,0] and mask[2,0])
        self.assertTrue(torch.isfinite(target).all())
        self.assertTrue((target[1]==0).all()) # masked storage placeholders, never a scored pose.

    def test_final_test_labels_cannot_be_loaded_before_validation_selection_freeze(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/'registry.json';p.write_text(json.dumps({'schema_version':'motion-lab-tracked-supervised-manifest-v1',
                'segments':[self.spec('S5','test','a','b')]}))
            with self.assertRaisesRegex(ValueError,'selection'):
                TrackedPoseDataset(p,split='test',allow_research_only=True)

    def test_planar_reference_fits_train_only_global_matrix_and_never_depth(self):
        rng=np.random.default_rng(17);segments=[]
        matrix=np.array([[2.,.1],[-.2,3.]])
        for subject in ('S1','S2'):
            a={'image_joints_xy':rng.normal(0,.3,(12,33,2)).astype(np.float32),
                'confidence':np.ones((12,33),np.float32),'valid_mask':np.ones((12,33),bool),
                'frame_valid':np.ones(12,bool)}
            xy,valid=image_relative17(a)
            target=torch.zeros(12,17,3);target[:,:,:2]=torch.tensor(xy@matrix,dtype=torch.float32)
            target[:,:,2]=.5;target[:,0]=0
            segments.append({'split':'train','subject_id':subject,'arrays':a,'target':target,
                'target_mask':torch.tensor(valid),'segment_id':subject+'q1'})
        fit=fit_planar_baseline(segments)
        np.testing.assert_allclose(fit['xy_matrix'],matrix,atol=1e-6)
        prediction=planar_predictions(segments[0],fit['xy_matrix'],torch.zeros(17,3))
        self.assertTrue((prediction[:,:,2]==0).all())
        bad=dict(segments[0]);bad['split']='validation'
        with self.assertRaises(ValueError):fit_planar_baseline([bad])

    def test_temporal_missing_context_rules_are_input_only_and_shared(self):
        ids=np.arange(20);times=ids*40000;valid=np.ones(20,bool);state=np.ones(20,np.int8)
        valid[8]=False;state[8]=0
        spans=tracking_window_spans(ids,times,valid,state)
        self.assertTrue(any(s<=8<e for s,e in spans)) # short masked context is permitted.
        emitted=np.zeros(20,bool)
        for s,e in spans:emitted[s:e]|=valid[s:e]
        self.assertFalse(emitted[8]);self.assertTrue(emitted[7] and emitted[9])
        valid[7:13]=False;state[7:13]=0;state[13]=2
        spans=tracking_window_spans(ids,times,valid,state)
        self.assertFalse(any(s<13<e for s,e in spans))
        sparse=np.zeros(9,bool);sparse[4]=True
        self.assertEqual(tracking_window_spans(np.arange(9),np.arange(9)*40000,sparse,np.zeros(9,np.int8)),[])


if __name__=='__main__':unittest.main()
