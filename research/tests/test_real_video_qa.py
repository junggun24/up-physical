"""Image consistency cannot certify unseen-video 3D accuracy."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from research.motion_lab.data import JOINT_NAMES
from research.motion_lab.video import map_landmarks
from research.tests.test_video import observation_wire
from research.motion_lab.real_video_qa import audit_real_video, audit_real_video_files


def example(count=60, *, hip_depth=True):
    """Author an image/3D mathematical fixture, never a captured-video label."""
    wire=observation_wire();wire['source']['first_video_pts_us']=0
    wire['source']['display_width']=wire['source']['width']=640
    wire['source']['display_height']=wire['source']['height']=480
    duration=round(count*1e6/30)
    wire['range']={'start_us':0,'duration_us':duration,'origin_source_time_us':0}
    wire['frames']=[]
    base=np.array([[0,0,0],[-.13,0,.1 if hip_depth else 0],[-.13,-.42,0],[-.13,-.84,0],
        [.13,0,-.1 if hip_depth else 0],[.13,-.42,0],[.13,-.84,0],[0,.23,0],[0,.46,0],
        [0,.52,0],[0,.70,0],[.20,.46,.07 if hip_depth else 0],[.48,.46,0],[.72,.46,0],
        [-.20,.46,-.07 if hip_depth else 0],[-.48,.46,0],[-.72,.46,0]],dtype=float)
    direct={1:24,2:26,3:28,4:23,5:25,6:27,11:11,12:13,13:15,14:12,15:14,16:16}
    frames=[]
    for i in range(count):
        p=base.copy();angle=.9*np.sin(i*2*np.pi/count)
        p[12]=p[11]+[.28*np.cos(angle),.28*np.sin(angle),0]
        p[13]=p[12]+[.24*np.cos(angle+.4),.24*np.sin(angle+.4),0]
        uv=480*p[:,:2]/(4+p[:,2:])
        uv=uv/[640,-480]+[.5,.5]
        raw=[{'x':.5,'y':.25,'visibility':1.,'presence':1.} for _ in range(33)]
        for j,k in direct.items():raw[k].update(x=float(uv[j,0]),y=float(uv[j,1]))
        for k in (0,7,8):raw[k].update(x=float(uv[10,0]),y=float(uv[10,1]))
        xy,confidence,observed=map_landmarks(raw,.5)
        time={'timestamp_us':round(i*1e6/30),'source_time_us':round(i*1e6/30),'source_pts':i,'time_base':[1,30]}
        wire['frames'].append({**time,'status':'observed','detected_people':1,'xy':xy,
            'confidence':confidence,'observed':observed,'raw_landmarks':raw})
        frames.append({**time,'status':'inferred','observation_status':'observed','joints_3d':p.tolist(),
            'observation_xy':xy,'observation_confidence':confidence,'observed':observed,'context_segment':0})
    reconstruction={'schema_version':'motion-lab-reconstruction-v1','reconstruction_method':'canonical_tcn_v2',
        'joint_names':list(JOINT_NAMES),'source':copy.deepcopy(wire['source']),'range':copy.deepcopy(wire['range']),
        'duration_us':duration,'units':'meters_estimated',
        'coordinate_space':'root_relative_camera_x_right_y_up_z_toward_scene',
        'normalization':{'camera_model':'perspective','focal_px':480.,'reference_depth_m':4.,'metric_scale_known':False},
        'checkpoint':{'sha256':'c'*64,'step':3000,'training_identity':{'sources':[{'source_id':'cmu-original-02-01','sha256':'d'*64}]}},
        'frames':frames}
    return wire,reconstruction


class RealVideoQATests(unittest.TestCase):
    def test_exact_projection_recomputes_image_midpoints_and_never_certifies_depth(self):
        obs,rec=example();report=audit_real_video(obs,rec)
        self.assertTrue(report['consistency_passed'])
        self.assertFalse(report['accuracy_verified'])
        self.assertLess(report['metrics']['reprojection_mean_px'],1e-10)
        self.assertAlmostEqual(report['metrics']['motion_retention_ratio'],1.)
        self.assertEqual(report['excluded_joint_indices'],[0,9,10])
        self.assertNotIn('mpjpe_m',report['metrics'])

    def test_static_prediction_fails_despite_tiny_different_pixels(self):
        obs,rec=example();p=np.asarray([f['joints_3d'] for f in rec['frames']])
        p=p.mean(0)+.001*(p-p.mean(0))
        for f,value in zip(rec['frames'],p):f['joints_3d']=value.tolist()
        report=audit_real_video(obs,rec)
        self.assertFalse(report['passed'])
        self.assertFalse(report['gates']['motion_retention']['passed'])

    def test_projection_identical_wrong_depth_is_not_a_3d_accuracy_pass(self):
        obs,rec=example(hip_depth=False)
        for o,f in zip(obs['frames'],rec['frames']):
            xy=(np.asarray(o['xy'])-np.asarray(o['xy'])[:1])*[640,-480]
            p=np.zeros((17,3));p[[13,16],2]=.8
            p[:,:2]=xy*(4+p[:,2:])/480
            f['joints_3d']=p.tolist()
        report=audit_real_video(obs,rec)
        self.assertTrue(report['consistency_passed'])
        self.assertFalse(report['accuracy_verified'])
        self.assertEqual(report['accuracy_status'],'unverified_no_3d_ground_truth')

    def test_head_display_proxies_do_not_pollute_body_metrics(self):
        obs,rec=example();baseline=audit_real_video(obs,rec)
        for f in rec['frames']:f['joints_3d'][9]=[100.,100.,-100.];f['joints_3d'][10]=[-100.,100.,100.]
        report=audit_real_video(obs,rec)
        self.assertEqual(report['metrics'],baseline['metrics'])

    def test_missing_frames_reduce_coverage_and_invalid_camera_depth_is_a_failure(self):
        obs,rec=example()
        for f in rec['frames'][:15]:f.update(status='missing',joints_3d=None)
        report=audit_real_video(obs,rec)
        self.assertAlmostEqual(report['metrics']['inference_coverage'],.75)
        self.assertFalse(report['gates']['inference_coverage']['passed'])
        obs,rec=example();rec['frames'][5]['joints_3d'][13][2]=-5.
        report=audit_real_video(obs,rec)
        self.assertFalse(report['gates']['positive_camera_depth']['passed'])

    def test_source_clock_observation_or_derived_method_changes_fail_closed(self):
        for mutation in ('time','source','xy','method'):
            obs,rec=example()
            if mutation=='time':rec['frames'][3]['source_pts']+=1
            elif mutation=='source':rec['source']['sha256']='f'*64
            elif mutation=='xy':rec['frames'][3]['observation_xy']=copy.deepcopy(rec['frames'][3]['observation_xy']);rec['frames'][3]['observation_xy'][2][0]+=.01
            else:rec['reconstruction_method']='tcn_2d_bone_constraints'
            with self.subTest(mutation=mutation),self.assertRaises(ValueError):audit_real_video(obs,rec)

    def test_file_report_links_exact_observation_and_reconstruction_snapshots(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);obs,rec=example();op=root/'obs.json';rp=root/'rec.json'
            op.write_text(json.dumps(obs));rec['observations_sha256']=hashlib.sha256(op.read_bytes()).hexdigest();rp.write_text(json.dumps(rec))
            result=audit_real_video_files(op,rp,holdout_evidence={'source_sha256':obs['source']['sha256'],'source_capture_id':'self-authored fixture'})
            self.assertEqual(result['observations_sha256'],hashlib.sha256(op.read_bytes()).hexdigest())
            self.assertEqual(result['reconstruction_sha256'],hashlib.sha256(rp.read_bytes()).hexdigest())
            rec['observations_sha256']='0'*64;rp.write_text(json.dumps(rec))
            with self.assertRaisesRegex(ValueError,'SHA'):audit_real_video_files(op,rp)


if __name__=='__main__':unittest.main()
