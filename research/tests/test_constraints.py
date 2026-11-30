"""Explicit hybrid constraints must preserve motion without masquerading as TCN."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import numpy as np
from research.motion_lab.constraints import constrain_frames, refine_reconstruction, METHOD
from research.tests.test_video import observation_wire
from research.motion_lab.video import save_observations
from research.motion_lab.data import JOINT_NAMES


def moving_frames(count=30):
    # An articulated synthetic sequence with known projection, not learned labels.
    base=np.array([[0,0,0],[-.13,0,0],[-.13,-.43,0],[-.13,-.86,0],[.13,0,0],[.13,-.43,0],[.13,-.86,0],[0,.23,0],[0,.46,0],[0,.55,0],[0,.71,0],[.18,.46,0],[.46,.46,0],[.72,.46,0],[-.18,.46,0],[-.46,.46,0],[-.72,.46,0]])
    frames=[]
    for i in range(count):
        p=base.copy();angle=.8*np.sin(i/(count-1)*2*np.pi)
        p[12]=p[11]+[.28*np.cos(angle),.28*np.sin(angle),0]
        p[13]=p[12]+[.26*np.cos(angle),.26*np.sin(angle),0]
        pixels=p[:,:2]/.004;pixels[:,1]*=-1
        xy=(pixels+[640,400])/[1280,720]
        frames.append({'timestamp_us':i*33333,'source_time_us':i*33333,'source_pts':i,'time_base':[1,30], 'status':'inferred','observation_status':'observed','context_segment':0,'joints_3d':base.tolist(),'observation_xy':xy.tolist(),'observation_confidence':[1.]*17,'observed':[True]*17})
    return frames


class ConstraintTests(unittest.TestCase):
    def test_explicit_constraint_output_follows_moving_observations(self):
        frames=moving_frames(); before=copy.deepcopy(frames)
        result,report=constrain_frames(frames,width=1280,height=720,steps=250,max_seconds=10)
        p=np.array([x['joints_3d'] for x in result]);raw=np.array([x['joints_3d'] for x in before])
        self.assertGreater(np.ptp(p[:,13,1]),.3)
        self.assertEqual(frames,before)
        self.assertEqual(report['method'],METHOD)
        self.assertLess(report['after']['reprojection_mean_px'],report['before']['reprojection_mean_px']*.2)
        self.assertLess(report['after']['bone_length_mean_error_m'],.04)
        self.assertFalse(report['metric_scale_known']);self.assertFalse(report['depth_accuracy_validated'])
        for a,b in zip(result,before):
            self.assertEqual(a['observation_xy'],b['observation_xy']);self.assertEqual(a['timestamp_us'],b['timestamp_us'])

    def test_missing_and_gap_are_optimization_barriers(self):
        a=moving_frames(21);a[10]['status']='missing';a[10]['joints_3d']=None;a[10]['observed']=[False]*17
        b=copy.deepcopy(a)
        for f in b[:10]: f['observation_xy'][13][1]+=.05
        left,_=constrain_frames(a,width=1280,height=720,steps=60,max_seconds=10)
        right,_=constrain_frames(b,width=1280,height=720,steps=60,max_seconds=10)
        self.assertIsNone(left[10]['joints_3d'])
        # Each context segment has its own scale and solve; no leak across gaps.
        np.testing.assert_array_equal([f['joints_3d'] for f in left[11:]],[f['joints_3d'] for f in right[11:]])

    def test_invalid_bound_and_nonfinite_fail(self):
        for opts in ({'steps':0},{'max_seconds':0},{'width':0}):
            kw=dict(width=1280,height=720,steps=5,max_seconds=5);kw.update(opts)
            with self.assertRaises(ValueError):constrain_frames(moving_frames(5),**kw)
        f=moving_frames(5);f[0]['joints_3d'][2][1]=float('nan')
        with self.assertRaises(ValueError):constrain_frames(f,width=1280,height=720,steps=5,max_seconds=5)

    def test_budget_stops_without_returning_a_partial_fit(self):
        with self.assertRaises(TimeoutError):
            constrain_frames(moving_frames(5),width=1280,height=720,steps=2000,max_seconds=1e-9)

    def test_unobserved_xy_placeholders_never_constrain_a_limb(self):
        a=moving_frames(10)
        for f in a:f['observed'][13]=False
        b=copy.deepcopy(a)
        for f in b:f['observation_xy'][13]=[100.,-100.]
        left,_=constrain_frames(a,width=1280,height=720,steps=100,max_seconds=5)
        right,_=constrain_frames(b,width=1280,height=720,steps=100,max_seconds=5)
        np.testing.assert_array_equal([f['joints_3d'] for f in left],[f['joints_3d'] for f in right])

    def test_file_identity_null_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);obs=observation_wire();op=root/'obs.json';save_observations(obs,op)
            frame=obs['frames'][0]
            raw={'schema_version':'motion-lab-reconstruction-v1','joint_names':list(JOINT_NAMES),'coordinate_space':'root_relative_camera_x_right_y_up_z_toward_scene','units':'meters_estimated','source':obs['source'],'range':obs['range'],'duration_us':obs['range']['duration_us'],'observations_sha256':hashlib.sha256(op.read_bytes()).hexdigest(),'frames':[{'timestamp_us':frame['timestamp_us'],'source_time_us':frame['source_time_us'],'source_pts':frame['source_pts'],'time_base':frame['time_base'],'status':'missing','observation_status':frame['status'],'joints_3d':None,'observed':frame['observed'],'observation_xy':frame['xy'],'observation_confidence':frame['confidence'],'context_segment':None}],'checkpoint':{'step':200},'limitations':[]}
            rp=root/'raw.json';rp.write_text(json.dumps(raw));out=root/'refined.json'
            r=refine_reconstruction(rp,op,out,steps=10,max_seconds=5)
            self.assertEqual(r['reconstruction_method'],METHOD);self.assertEqual(r['checkpoint'],raw['checkpoint'])
            self.assertIsNone(r['frames'][0]['joints_3d']);self.assertEqual(r['constraints']['raw_reconstruction_sha256'],hashlib.sha256(rp.read_bytes()).hexdigest())
            with self.assertRaises(FileExistsError):refine_reconstruction(rp,op,out,steps=10,max_seconds=5)
            # Replacing an input while fitting must not publish output under an
            # outdated hash, even when every output pose was deliberately null.
            original=constrain_frames
            def replace_during_fit(*args,**kwargs):
                result=original(*args,**kwargs)
                op.write_bytes(op.read_bytes()+b'\n')
                return result
            with patch('research.motion_lab.constraints.constrain_frames',side_effect=replace_during_fit):
                with self.assertRaisesRegex(ValueError,'input changed'):
                    refine_reconstruction(rp,op,root/'race.json',steps=10,max_seconds=5)
            self.assertFalse((root/'race.json').exists())
            raw['observations_sha256']='0'*64;rp.write_text(json.dumps(raw))
            with self.assertRaises(ValueError):refine_reconstruction(rp,op,root/'bad.json',steps=10,max_seconds=5)

if __name__=='__main__':unittest.main()
