"""Held-out video packaging must preserve source/model evidence and timing."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from research.tests.test_player import fixtures
from research.motion_lab.real_video_player import build_real_video_player, project_frame


def canonical_fixture(root):
    rec, obs, video, three, athlete = fixtures(root)
    doc = json.loads(rec.read_text())
    doc.update(reconstruction_method='canonical_tcn_v2',
               normalization={'focal_px':720.,'reference_depth_m':4.,'metric_scale_known':False})
    doc['checkpoint']['sha256']='a'*64
    rec.write_text(json.dumps(doc))
    return rec, obs, video, three, athlete


class RealVideoPlayerTests(unittest.TestCase):
    def test_projection_uses_projected_hip_midpoint_and_preserves_raw_xyz(self):
        xyz=np.zeros((17,3));xyz[1]=[-.2,0,1];xyz[4]=[.2,0,-1];xyz[13]=[.3,.4,.5]
        frame={'joints_3d':xyz.tolist(),'observation_xy':[[.5,.6]]*17}
        before=json.dumps(frame)
        result=project_frame(frame,width=1280,height=720,focal_px=720,reference_depth_m=4)
        root=(-.2/5+.2/3)/2
        np.testing.assert_allclose(result[13],[.5+720*(.3/4.5-root)/1280,.6-.4/4.5])
        np.testing.assert_allclose(result[0],[.5,.6])
        np.testing.assert_allclose(result[8],(np.array(result[11])+result[14])/2)
        self.assertIsNone(result[9]);self.assertIsNone(result[10])
        self.assertEqual(json.dumps(frame),before)
        frame['joints_3d'][1][2]=-4
        self.assertTrue(all(p is None for p in project_frame(frame,width=1280,height=720,focal_px=720,reference_depth_m=4)))

    def test_local_package_has_native_axes_raw_copy_and_explicit_unverified_depth(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);rec,obs,video,three,athlete=canonical_fixture(root);before=rec.read_bytes()
            index=build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete)
            html=index.read_text();manifest=json.loads((index.parent/'manifest.json').read_text())
            self.assertIn('학습에 쓰지 않은 실제 영상',html)
            self.assertIn('모델 2D 재투영',html)
            self.assertIn('3D 정답이 없어',html)
            self.assertNotIn('new THREE.Vector3(v[0],v[1],-v[2])',html)
            self.assertNotIn('setXYZ(i++,v[0],v[1],-v[2])',html)
            self.assertNotIn('constrained?',html)
            self.assertNotIn('</script><script>window.BAD',html)
            self.assertNotIn('https://cdn',html)
            self.assertEqual((index.parent/'reconstruction.json').read_bytes(),before)
            self.assertEqual(rec.read_bytes(),before)
            self.assertFalse(manifest['accuracy_verified'])
            self.assertFalse(manifest['display_fit_changes_raw_reconstruction'])
            self.assertEqual(manifest['reconstruction_method'],'canonical_tcn_v2')
            self.assertLess((index.parent/'manifest.json').stat().st_size,64*1024)

    def test_source_pts_or_observation_tampering_fail_before_publication(self):
        for field in ('pts','xy','method','fit'):
            with self.subTest(field=field),tempfile.TemporaryDirectory() as td:
                root=Path(td);rec,obs,video,three,athlete=canonical_fixture(root);doc=json.loads(rec.read_text())
                if field=='pts':doc['frames'][0]['source_pts']+=1
                elif field=='xy':doc['frames'][0]['observation_xy'][1][0]+=.01
                elif field=='method':doc['reconstruction_method']='tcn_2d_bone_constraints'
                else:doc['constraints']={'posthoc_fit':True}
                rec.write_text(json.dumps(doc))
                with self.assertRaises(ValueError):build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete)
                self.assertFalse((root/'player').exists())

    def test_diagnostics_are_linked_by_hash_and_never_certify_3d_accuracy(self):
        for corrupt in ('none','hash','accuracy'):
            with self.subTest(corrupt=corrupt),tempfile.TemporaryDirectory() as td:
                root=Path(td);rec,obs,video,three,athlete=canonical_fixture(root)
                report={'schema_version':'motion-lab-real-video-qa-v1','status':'consistency_targets_failed',
                        'passed':False,'accuracy_verified':False,'metrics':{'motion_retention_ratio':.2},
                        'reconstruction_sha256':hashlib.sha256(rec.read_bytes()).hexdigest(),
                        'observations_sha256':hashlib.sha256(obs.read_bytes()).hexdigest()}
                if corrupt=='hash':report['reconstruction_sha256']='0'*64
                if corrupt=='accuracy':report['accuracy_verified']=True
                diag=root/'qa.json';diag.write_text(json.dumps(report))
                if corrupt=='none':
                    index=build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete,diagnostics_path=diag)
                    manifest=json.loads((index.parent/'manifest.json').read_text())
                    self.assertEqual(manifest['diagnostic_status'],'consistency_targets_failed')
                    self.assertEqual((index.parent/'observations.json').read_bytes(),obs.read_bytes())
                else:
                    with self.assertRaises(ValueError):build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete,diagnostics_path=diag)

    def test_missing_frame_stays_missing_and_package_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);rec,obs,video,three,athlete=canonical_fixture(root);doc=json.loads(rec.read_text())
            doc['frames'][0].update(status='missing',joints_3d=None);rec.write_text(json.dumps(doc))
            index=build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete)
            self.assertIn('"viewer_projection":[null]',index.read_text())
            with self.assertRaises(FileExistsError):build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete)

    def test_image_pass_does_not_hide_independent_structural_warning(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);rec,obs,video,three,athlete=canonical_fixture(root)
            link={'observations_sha256':hashlib.sha256(obs.read_bytes()).hexdigest(),
                  'reconstruction_sha256':hashlib.sha256(rec.read_bytes()).hexdigest()}
            diag=root/'diagnostics.json';diag.write_text(json.dumps({**link,
                'schema_version':'motion-lab-real-video-qa-v1','status':'consistency_targets_passed',
                'passed':True,'accuracy_verified':False,'metrics':{}}))
            geom=root/'geometry.json';geom.write_text(json.dumps({**link,
                'scope':'Descriptive structural observation, not a changed gate',
                'conditional_inference_coverage':1.,'original_observation_status_counts':{'missing':0},
                'maximum_length_relative_std_edge':{'edge':[1,2],'joint_names':['right_hip','right_knee'],
                    'minimum_length_m':.109,'maximum_length_m':.624,'length_relative_std':.36}}))
            index=build_real_video_player(rec,obs,video,root/'player',three_root=three,athlete_path=athlete,
                                         diagnostics_path=diag,geometry_findings_path=geom)
            html=index.read_text();manifest=json.loads((index.parent/'manifest.json').read_text())
            self.assertIn('2D 영상 일관성 기준 통과',html)
            self.assertIn('3D 골격 길이 불안정 관찰',html)
            self.assertIn('geometrySummary.warning',html)
            self.assertEqual(manifest['diagnostic_status'],'consistency_targets_passed')
            self.assertTrue(manifest['geometry_summary']['warning'])
            self.assertAlmostEqual(manifest['geometry_summary']['maximum_to_minimum_ratio'],.624/.109)
            self.assertEqual((index.parent/'diagnostics.json').read_bytes(),diag.read_bytes())
            self.assertEqual((index.parent/'geometry-findings.json').read_bytes(),geom.read_bytes())


if __name__=='__main__':unittest.main()
