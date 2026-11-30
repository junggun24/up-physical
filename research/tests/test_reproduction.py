"""A static or inaccurate pose must not pass the learned-motion reproduction gate."""
import copy
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import numpy as np

from research.motion_lab.reproduction import reproduction_metrics, build_reproduction, _display_rig
from research.tests.test_player import fixtures


def motion(count=90):
    base=np.array([[0,0,0],[-.1,0,0],[-.1,-.43,0],[-.1,-.86,0],
                   [.1,0,0],[.1,-.43,0],[.1,-.86,0],[0,.225,0],[0,.45,0],
                   [0,.50,0],[0,.66,0],[.2,.45,0],[.48,.45,0],[.72,.45,0],
                   [-.2,.45,0],[-.48,.45,0],[-.72,.45,0]],dtype=float)
    reference=np.repeat(base[None],count,axis=0)
    for i,p in enumerate(reference):
        a=np.sin(i*2*np.pi/count)*1.1
        p[12]=p[11]+[.28*np.cos(a),.28*np.sin(a),0]
        p[13]=p[12]+[.24*np.cos(a+.5),.24*np.sin(a+.5),0]
        p[2]=p[1]+[0,-.43*np.cos(a*.5),.43*np.sin(a*.5)]
        p[3]=p[2]+[0,-.43*np.cos(a),-.43*np.sin(a)]
    mask=np.ones((count,17),dtype=bool);mask[:,[9,10]]=False
    return reference,np.arange(count,dtype=np.int64)*33333,mask


class ReproductionTests(unittest.TestCase):
    def test_exact_raw_model_output_matches_reference_motion_and_anatomy(self):
        truth,times,mask=motion()
        report=reproduction_metrics(truth,truth.copy(),times,mask)
        self.assertTrue(report['passed'])
        self.assertEqual(report['scope'],'seen-motion reproduction; not real-video or unseen-subject accuracy')
        self.assertEqual(report['metrics']['mpjpe_m'],0.)
        self.assertEqual(report['metrics']['velocity_error_m_per_second'],0.)
        self.assertAlmostEqual(report['metrics']['motion_retention_ratio'],1.)
        self.assertGreater(report['metrics']['static_baseline_mpjpe_m'],.02)
        self.assertFalse(report['generalization_verified'])

    def test_static_average_pose_fails_even_with_correct_mean_anatomy(self):
        truth,times,mask=motion()
        predicted=np.repeat(truth.mean(0)[None],len(truth),axis=0)
        report=reproduction_metrics(truth,predicted,times,mask)
        self.assertFalse(report['passed'])
        self.assertFalse(report['gates']['motion_retention']['passed'])
        self.assertFalse(report['gates']['beats_static_pose']['passed'])
        self.assertFalse(report['gates']['velocity_fidelity']['passed'])

    def test_depth_bias_fails_pose_gate_despite_unchanged_motion(self):
        truth,times,mask=motion()
        predicted=truth.copy();predicted[:,1:,2]+=.09
        report=reproduction_metrics(truth,predicted,times,mask)
        self.assertFalse(report['passed'])
        self.assertFalse(report['gates']['pose_error']['passed'])
        self.assertAlmostEqual(report['metrics']['motion_retention_ratio'],1.)

    def test_velocity_gate_uses_rms_and_rejects_an_isolated_large_jump(self):
        truth,times,mask=motion()
        truth[:]=truth[0];truth[:,13,0]+=np.arange(len(truth))*.01
        predicted=truth.copy();predicted[-1,13,0]+=.2
        report=reproduction_metrics(truth,predicted,times,mask)
        dt=np.diff(times)/1e6
        valid=mask[1:]&mask[:-1];valid[:,0]=False
        v=np.diff(truth,axis=0)/dt[:,None,None]
        e=np.diff(predicted-truth,axis=0)/dt[:,None,None]
        expected=np.sqrt(np.square(e).sum(-1)[valid].mean())/np.sqrt(np.square(v).sum(-1)[valid].mean())
        self.assertAlmostEqual(report['metrics']['velocity_error_to_static_ratio'],expected)
        self.assertLess(report['metrics']['mean_velocity_error_to_static_ratio'],.5)
        self.assertFalse(report['gates']['velocity_fidelity']['passed'])

    def test_head_neck_proxies_are_excluded_and_global_translation_is_removed(self):
        truth,times,mask=motion()
        predicted=truth.copy()+[1.,2.,3.];predicted[:,[9,10]]+=4.
        report=reproduction_metrics(truth,predicted,times,np.ones_like(mask))
        self.assertTrue(report['passed'])
        self.assertLess(report['metrics']['mpjpe_m'],1e-14)
        self.assertEqual(report['excluded_joint_indices'],[0,9,10])

    def test_missing_pairs_and_invalid_timing_do_not_create_fake_velocity(self):
        truth,times,mask=motion();mask[10:15]=False
        report=reproduction_metrics(truth,truth.copy(),times,mask)
        self.assertEqual(report['metrics']['velocity_error_m_per_second'],0.)
        self.assertLess(report['counts']['velocity_joint_pairs'],(len(times)-1)*14)
        for mutation in ('time','nan','mask'):
            p=truth.copy();t=times.copy();m=mask.copy()
            if mutation=='time':t[5]=t[4]
            elif mutation=='nan':p[5,1,0]=float('nan')
            else:m=m.astype(float)
            with self.assertRaises(ValueError):reproduction_metrics(truth,p,t,m)

    def test_local_package_escapes_metadata_preserves_arrays_and_refuses_overwrite(self):
        truth,times,mask=motion(30)
        clip={'source_id':'measured-clip','subject_id':'subject-a','label':'</script><script>BAD=1</script>',
              'timestamps_us':times.tolist(),'reference':truth.tolist(),'prediction':truth.tolist(),
              'valid_mask':mask.tolist(),'input_sha256':'a'*64}
        before=copy.deepcopy(clip)
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);_,_,_,three,athlete=fixtures(root)
            index=build_reproduction([clip],{'sha256':'b'*64,'step':3},root/'review',three_root=three,athlete_path=athlete)
            self.assertNotIn('</script><script>BAD',index.read_text())
            self.assertIn('\\u003c/script\\u003e',index.read_text())
            self.assertIn('모캡 정답',index.read_text())
            self.assertIn('학습 모델',index.read_text())
            manifest=json.loads((index.parent/'manifest.json').read_text())
            self.assertEqual(manifest['schema_version'],'motion-lab-player-v1')
            self.assertEqual(manifest['kind'],'learned-motion-reproduction')
            self.assertTrue(manifest['all_clips_passed'])
            saved=json.loads((index.parent/'reconstruction.json').read_text())
            self.assertEqual(saved['clips'][0]['reference'],clip['reference'])
            self.assertEqual(saved['clips'][0]['prediction'],clip['prediction'])
            self.assertEqual(saved['display']['raw_predicted_positions_changed'],False)
            with self.assertRaises(FileExistsError):
                build_reproduction([clip],{'sha256':'b'*64},root/'review',three_root=three,athlete_path=athlete)
        self.assertEqual(clip,before)

    def test_static_reference_is_inconclusive_not_a_motion_success(self):
        truth,times,mask=motion();truth[:]=truth[0]
        report=reproduction_metrics(truth,truth.copy(),times,mask)
        self.assertFalse(report['passed'])
        self.assertEqual(report['status'],'inconclusive')

    def test_native_right_handed_forward_bend_and_punch_are_not_reflected(self):
        repository=Path(__file__).resolve().parents[2]
        three=repository/'research/viewer/node_modules/three'
        athlete=repository/'research/data/assets/athlete.glb'
        if not shutil.which('node') or not athlete.exists() or not (three/'build/three.module.js').exists():
            self.skipTest('actual local GLB/three/Node unavailable; handedness regression not run')
        p=np.array([[0,0,0],[-.1,0,0],[-.1,-.3,.25],[-.1,-.6,0],
            [.1,0,0],[.1,-.3,.25],[.1,-.6,0],[0,.2165,.125],[0,.433,.25],
            [0,.485,.28],[0,.64,.37],[.2,.433,.25],[.38,.2,.25],[.48,0,.25],
            [-.2,.433,.25],[-.2,.40,.5],[-.2,.433,.75]])
        poses=[]
        for yaw in (0.,.7):
            c,s=np.cos(yaw),np.sin(yaw);poses.append((p@np.array([[c,0,s],[0,1,0],[-s,0,c]]).T).tolist())
        script=("import * as THREE from "+json.dumps((three/'build/three.module.js').as_uri())+";\n"
            "import {GLTFLoader} from "+json.dumps((three/'examples/jsm/loaders/GLTFLoader.js').as_uri())+";\n"
            "import fs from 'node:fs';\n"+_display_rig()+"\n"
            "const bytes=fs.readFileSync("+json.dumps(str(athlete))+");\n"
            "const asset=await new GLTFLoader().parseAsync(bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength),'');\n"
            "const rig=createRig(asset.scene),evidence=[];\n"
            "for(const joints of "+json.dumps(poses)+") {\n"
            "if(!rig.apply({joints_3d:joints}))throw Error('known forward pose hidden');\n"
            "const raw=joints.map(v=>new THREE.Vector3(...v));\n"
            "const rawUp=raw[11].clone().add(raw[14]).sub(raw[1]).sub(raw[4]).normalize();\n"
            "const rotation=rig.bones.get('Hips').getWorldQuaternion(new THREE.Quaternion());\n"
            "const face=new THREE.Vector3(0,0,1).applyQuaternion(rotation);\n"
            "const pos=n=>rig.bones.get(n).getWorldPosition(new THREE.Vector3());\n"
            "const knee=pos('RightShin').sub(pos('RightThigh')).normalize();\n"
            "const punch=pos('RightHand').sub(pos('RightUpperArm')).normalize();\n"
            "const spine=pos('Chest').sub(pos('Hips')).normalize();\n"
            "evidence.push({knee_forward_dot:knee.dot(face),punch_forward_dot:punch.dot(face),original_up_dot:spine.dot(rawUp)});}\n"
            "console.log(JSON.stringify(evidence));")
        result=subprocess.run(['node','--input-type=module','-e',script],capture_output=True,text=True,timeout=20,check=True)
        for evidence in json.loads(result.stdout):
            self.assertGreater(evidence['knee_forward_dot'],.3)
            self.assertGreater(evidence['punch_forward_dot'],.3)
            self.assertGreater(evidence['original_up_dot'],.99)


if __name__=='__main__':unittest.main()
