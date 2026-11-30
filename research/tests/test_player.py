"""Packaging contract checks; real WebGL appearance is checked separately in a browser."""
import hashlib
import json
from pathlib import Path
import struct
import shutil
import subprocess
import tempfile
import unittest

from research.motion_lab.data import JOINT_NAMES
from research.motion_lab.player import build_player
from research.motion_lab.video import map_landmarks
from research.tests.test_video import observation_wire


def fixtures(root):
    video = root / 'input.mp4'
    video.write_bytes(b'local diagnostic video placeholder; not a playback fixture')
    observation = observation_wire()
    source = dict(observation['source'], sha256=hashlib.sha256(video.read_bytes()).hexdigest(),
                  first_video_pts_us=0)
    observation['source'] = source
    observation['range'] = {'start_us': 1_000_000, 'duration_us': 100_000,
                            'origin_source_time_us': 1_000_000}
    time = {'timestamp_us': 0, 'source_time_us': 1_000_000, 'source_pts': 30, 'time_base': [1, 30]}
    observation['frames'][0].update(time)
    observations = root / 'observations.json'
    observations.write_text(json.dumps(observation))
    reconstruction = {'schema_version': 'motion-lab-reconstruction-v1', 'joint_names': list(JOINT_NAMES),
                      'source': source, 'range': observation['range'], 'duration_us': 100_000,
                      'coordinate_space': 'root_relative_camera_x_right_y_up_z_toward_scene',
                      'units': 'meters_estimated',
                      'observations_sha256': hashlib.sha256(observations.read_bytes()).hexdigest(),
                      'checkpoint': {'step': 10, 'note': '</script><script>window.BAD=1</script>'},
                      'frames': [{**time, 'status': 'inferred', 'observation_status': 'observed',
                                  'joints_3d': [[i*.01, i*.02, i*.03] for i in range(17)],
                                  'observation_xy': observation['frames'][0]['xy'],
                                  'observation_confidence': observation['frames'][0]['confidence'],
                                  'observed': observation['frames'][0]['observed']}]}
    reconstructed = root / 'reconstruction.json'
    reconstructed.write_text(json.dumps(reconstruction))
    three = root / 'three'
    files = {'package.json': '{"name":"three","version":"test"}', 'LICENSE': 'MIT diagnostic',
             'build/three.module.js': "export * from './three.core.js';", 'build/three.core.js': 'export const test=1;',
             'examples/jsm/loaders/GLTFLoader.js': "import * as T from 'three';",
             'examples/jsm/controls/OrbitControls.js': "import * as T from 'three';",
             'examples/jsm/utils/BufferGeometryUtils.js': "import * as T from 'three';"}
    for name, content in files.items():
        p = three/name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content)
    gltf = json.dumps({'asset': {'version': '2.0'}, 'nodes': []}).encode()
    gltf += b' ' * (-len(gltf) % 4)
    athlete = root / 'athlete.glb'
    athlete.write_bytes(struct.pack('<III', 0x46546c67, 2, 20+len(gltf)) + struct.pack('<II', len(gltf), 0x4e4f534a) + gltf)
    return reconstructed, observations, video, three, athlete


class PlayerTests(unittest.TestCase):
    def test_local_package_has_character_asset_provenance_and_safe_json(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            rec, obs, video, three, athlete = fixtures(root)
            html = build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
            self.assertEqual(html.name, 'index.html')
            text = html.read_text()
            self.assertNotIn('</script><script>window.BAD', text)
            self.assertIn('\\u003c/script\\u003e', text)
            self.assertIn('GLTFLoader', text)
            self.assertIn('setFromUnitVectors', text)
            self.assertIn('new THREE.PerspectiveCamera', text)
            self.assertIn("model.visible = false", text)
            self.assertNotIn('https://cdn', text)
            self.assertNotIn('https://unpkg', text)
            self.assertTrue((html.parent/'vendor/three/build/three.core.js').exists())
            self.assertEqual((html.parent/'athlete.glb').read_bytes(), athlete.read_bytes())
            self.assertEqual((html.parent/'video.mp4').read_bytes(), video.read_bytes())
            manifest = json.loads((html.parent/'manifest.json').read_text())
            self.assertEqual(manifest['source_sha256'], hashlib.sha256(video.read_bytes()).hexdigest())
            self.assertEqual(manifest['display_fit_changes_raw_reconstruction'], False)
            self.assertEqual(manifest['reconstruction_method'], 'tcn_only')

    def test_constraint_result_is_labeled_separately_from_raw_tcn(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            rec, obs, video, three, athlete = fixtures(root)
            payload = json.loads(rec.read_text())
            payload.update(reconstruction_method='tcn_2d_bone_constraints',
                           constraints={'method': '2D and approximate authored bone constraints; not measured depth'},
                           quality_diagnostics={'passed': False, 'status': 'failed'},
                           review_links={'raw': './raw/'})
            rec.write_text(json.dumps(payload))
            html = build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
            manifest = json.loads((html.parent/'manifest.json').read_text())
            self.assertEqual(manifest['reconstruction_method'], 'tcn_2d_bone_constraints')
            self.assertEqual(manifest['constraints']['method'], payload['constraints']['method'])
            self.assertEqual(manifest['quality_diagnostics']['passed'], False)
            self.assertEqual(manifest['quality_diagnostics']['status'], 'failed')
            self.assertEqual(manifest['quality_scope'], 'observation and anatomy consistency only; independent 3D accuracy unvalidated')
            self.assertIn('TCN + 2D・신체 제약', html.read_text())

    def test_manifest_summarizes_long_diagnostics_without_duplicating_frame_arrays(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            rec, obs, video, three, athlete = fixtures(root)
            payload = json.loads(rec.read_text())
            per_frame = [{'frame': n, 'shoulder_width_m': .36, 'hip_width_m': .26} for n in range(4000)]
            payload.update(reconstruction_method='tcn_2d_bone_constraints', constraints={
                'method': 'tcn-plus-2d', 'camera': {'model': 'weak-perspective', 'per_frame': per_frame},
                'segments': per_frame, 'metric_scale_known': False, 'depth_accuracy_validated': False,
                'before': {'reprojection_mean_px': 60.}, 'after': {'reprojection_mean_px': .1},
                'raw_reconstruction_sha256': 'a'*64}, quality_diagnostics={
                'status': 'diagnostic_checks_passed', 'passed': True, 'accuracy_certified': False,
                'anatomy': {'hip': {'mean_m': .26}, 'per_frame': per_frame},
                'camera_assumptions': {'model': 'weak-perspective', 'per_frame_pixels_per_meter': [300.]*4000},
                'motion': {'retention_ratio': 1.}, 'reprojection': {'mean_error_pixels': .1},
                'gates': {'consistency': {'ok': True}}})
            rec.write_text(json.dumps(payload))
            html = build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
            manifest_path = html.parent/'manifest.json'
            manifest = json.loads(manifest_path.read_text())
            self.assertLess(manifest_path.stat().st_size, 16*1024)
            self.assertNotIn('per_frame', manifest['quality_diagnostics']['anatomy'])
            self.assertNotIn('per_frame_pixels_per_meter', manifest['quality_diagnostics']['camera_assumptions'])
            self.assertNotIn('segments', manifest['constraints'])
            self.assertEqual(manifest['constraints']['segment_count'], 4000)
            self.assertEqual(manifest['quality_diagnostics']['motion']['retention_ratio'], 1.)
            self.assertEqual(manifest['full_diagnostics'], 'reconstruction.json')
            # Full detailed diagnostics remain available to the local viewer.
            self.assertEqual(json.loads((html.parent/'reconstruction.json').read_text())['quality_diagnostics'],
                             payload['quality_diagnostics'])

    def test_unknown_method_or_constraint_result_without_provenance_is_rejected(self):
        for method, constraints in [('pretrained_silently', {}), ('tcn_2d_bone_constraints', None)]:
            with self.subTest(method=method), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                rec, obs, video, three, athlete = fixtures(root)
                payload = json.loads(rec.read_text())
                payload.update(reconstruction_method=method, constraints=constraints)
                rec.write_text(json.dumps(payload))
                with self.assertRaises(ValueError):
                    build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
                self.assertFalse((root/'player').exists())

    def test_source_hash_pts_and_observation_hash_mismatch_fail_before_publication(self):
        for mutation in ['source', 'pts', 'observations', '2d']:
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                rec, obs, video, three, athlete = fixtures(root)
                payload = json.loads(rec.read_text())
                if mutation == 'source':
                    payload['source'] = dict(payload['source'], sha256='0'*64)
                elif mutation == 'pts':
                    payload['frames'][0]['source_pts'] += 1
                elif mutation == 'observations':
                    payload['observations_sha256'] = '0'*64
                else:
                    payload['frames'][0]['observation_xy'][0][0] = .6
                rec.write_text(json.dumps(payload))
                with self.assertRaises(ValueError):
                    build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
                self.assertFalse((root/'player').exists())

    def test_inferred_pose_cannot_override_missing_ambiguous_or_unsupported_observations(self):
        for status in ('missing', 'ambiguous', 'low_confidence', 'wrong_status'):
            with self.subTest(status=status), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                rec, obs, video, three, athlete = fixtures(root)
                original, reconstruction = json.loads(obs.read_text()), json.loads(rec.read_text())
                frame = original['frames'][0]
                if status in ('missing', 'ambiguous'):
                    frame.update(status=status, detected_people=0 if status == 'missing' else 2,
                                 raw_landmarks=None, xy=[[0., 0.]]*17, confidence=[0.]*17, observed=[False]*17)
                elif status == 'low_confidence':
                    for point in frame['raw_landmarks']:
                        point['visibility'] = .1
                    frame['xy'], frame['confidence'], frame['observed'] = map_landmarks(frame['raw_landmarks'], .5)
                result = reconstruction['frames'][0]
                result.update(observation_xy=frame['xy'], observation_confidence=frame['confidence'],
                              observed=frame['observed'], observation_status='missing' if status == 'wrong_status' else frame['status'])
                obs.write_text(json.dumps(original))
                reconstruction['observations_sha256'] = hashlib.sha256(obs.read_bytes()).hexdigest()
                rec.write_text(json.dumps(reconstruction))
                with self.assertRaises(ValueError):
                    build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
                self.assertFalse((root/'player').exists())

    def test_retarget_keeps_trunk_up_when_inferred_hip_line_tilts(self):
        # This is an authored degenerate-lateral diagnostic, not measured motion.
        # Exercise the production JS and actual rig; no WebGL or model inference.
        repository = Path(__file__).resolve().parents[2]
        three = repository/'research/viewer/node_modules/three'
        athlete = repository/'research/data/assets/athlete.glb'
        if not shutil.which('node') or not (three/'build/three.module.js').exists() or not athlete.exists():
            self.skipTest('local Node/three/athlete unavailable; retarget geometry test not run')
        joints = [[0,0,0], [.024,-.117,-.013], [.031,-.498,-.015], [.001,-.887,.002],
                  [0,-.169,-.020], [.057,-.509,-.008], [.012,-.872,-.026], [.039,.052,.017],
                  [.051,.277,.006], [.061,.484,.005], [.043,.602,-.002], [.027,.366,.010],
                  [.041,.099,-.048], [.078,.038,-.044], [.055,.363,.016], [.031,.107,-.007], [.038,.005,.004]]
        template = (repository/'research/motion_lab/player.html').read_text()
        implementation = template[template.index('function basis('):template.index('function drawOverlay(')]
        script = ("import * as THREE from " + json.dumps((three/'build/three.module.js').as_uri()) + ";\n"
                  "import {GLTFLoader} from " + json.dumps((three/'examples/jsm/loaders/GLTFLoader.js').as_uri()) + ";\n"
                  "import fs from 'node:fs';\n" + implementation + "\n"
                  "const bytes=fs.readFileSync(" + json.dumps(str(athlete)) + ");\n"
                  "const asset=await new GLTFLoader().parseAsync(bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength),'');\n"
                  "const frame={joints_3d:" + json.dumps(joints) + "};const rig=createRig(asset.scene);\n"
                  "if(!rig.apply(frame))throw Error('diagnostic pose unexpectedly hidden');\n"
                  "const p=frame.joints_3d.map(v=>new THREE.Vector3(v[0],v[1],-v[2]));\n"
                  "const up=p[11].clone().add(p[14]).sub(p[1]).sub(p[4]).normalize();\n"
                  "const position=n=>rig.bones.get(n).getWorldPosition(new THREE.Vector3());\n"
                  "const spine=position('Chest').sub(position('Hips')).normalize();\n"
                  "const errors=[];for(const [a,b,n,c]of [[1,2,'RightThigh','RightShin'],[2,3,'RightShin','RightFoot'],[4,5,'LeftThigh','LeftShin'],[5,6,'LeftShin','LeftFoot']]){\n"
                  "errors.push(position(c).sub(position(n)).angleTo(p[b].clone().sub(p[a]))*180/Math.PI); }\n"
                  "console.log(JSON.stringify({spine_up_dot:spine.dot(up),direction_errors_degrees:errors,diagnostics:rig.snapshotDirections(frame),degenerate_rejected:basis(new THREE.Vector3(0,1,0),new THREE.Vector3(0,2,0))===null,tiny_lateral_rejected:basis(new THREE.Vector3(.003,1,0),new THREE.Vector3(0,2,0))===null}));\n")
        result = subprocess.run(['node', '--input-type=module', '-e', script], capture_output=True, text=True,
                                timeout=20, check=True)
        evidence = json.loads(result.stdout)
        self.assertTrue(evidence['degenerate_rejected'])
        self.assertTrue(evidence['tiny_lateral_rejected'])
        self.assertGreater(evidence['spine_up_dot'], .995)
        self.assertLess(max(evidence['direction_errors_degrees']), .0001)
        self.assertEqual(evidence['diagnostics']['compared_limb_segments'], 8)
        self.assertLess(evidence['diagnostics']['max_limb_direction_error_degrees'], .0001)
        self.assertAlmostEqual(evidence['diagnostics']['spine_up_angle_degrees'],
                               evidence['diagnostics']['authored_bind_spine_up_angle_degrees'], places=5)

    def test_missing_pose_stays_missing_and_existing_package_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            rec, obs, video, three, athlete = fixtures(root)
            payload = json.loads(rec.read_text())
            payload['frames'][0].update(status='missing', joints_3d=None)
            rec.write_text(json.dumps(payload))
            html = build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
            self.assertIn('"joints_3d":null', html.read_text())
            before = html.read_bytes()
            with self.assertRaises(FileExistsError):
                build_player(rec, obs, video, root/'player', three_root=three, athlete_path=athlete)
            self.assertEqual(before, html.read_bytes())

    def test_retarget_aligns_elbow_plane_even_at_half_turn(self):
        # Joint direction alone cannot detect a 180-degree skin twist. Exercise
        # the actual GLB and production retargeter with authored bent poses.
        repository = Path(__file__).resolve().parents[2]
        three = repository/'research/viewer/node_modules/three'
        athlete = repository/'research/data/assets/athlete.glb'
        if not shutil.which('node') or not (three/'build/three.module.js').exists() or not athlete.exists():
            self.skipTest('local Node/three/athlete unavailable; elbow-plane test not run')
        template = (repository/'research/motion_lab/player.html').read_text()
        implementation = template[template.index('function basis('):template.index('function drawOverlay(')]
        script = ("import * as THREE from " + json.dumps((three/'build/three.module.js').as_uri()) + ";\n"
                  "import {GLTFLoader} from " + json.dumps((three/'examples/jsm/loaders/GLTFLoader.js').as_uri()) + ";\n"
                  "import fs from 'node:fs';\n" + implementation + "\n"
                  "const bytes=fs.readFileSync(" + json.dumps(str(athlete)) + ");\n" + r'''
const results=[];
for(const [side,s,e,w]of [['Left',11,12,13],['Right',14,15,16]])for(const angle of [0,Math.PI/2,Math.PI,-Math.PI/2]){
 const asset=await new GLTFLoader().parseAsync(bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength),'');
 asset.scene.updateMatrixWorld(true);
 const names=['Hips','RightThigh','RightShin','RightFoot','LeftThigh','LeftShin','LeftFoot','Chest','Chest','Neck','Head','LeftUpperArm','LeftForearm','LeftHand','RightUpperArm','RightForearm','RightHand'];
 const p=names.map(n=>asset.scene.getObjectByName(n).getWorldPosition(new THREE.Vector3()));
 const bindDistal=asset.scene.getObjectByName(side+'Hand').position.clone();
 const axis=p[e].clone().sub(p[s]).normalize(),distal=p[w].clone().sub(p[e]).applyAxisAngle(axis,angle);
 p[w]=p[e].clone().add(distal);
 const frame={joints_3d:p.map(v=>[v.x,v.y,-v.z])},rig=createRig(asset.scene);
 if(!rig.apply(frame))throw Error('authored bent pose was unexpectedly hidden');
 const q=rig.bones.get(side+'UpperArm').getWorldQuaternion(new THREE.Quaternion());
 const restPlane=bindDistal.applyQuaternion(q);restPlane.addScaledVector(axis,-restPlane.dot(axis)).normalize();
 const targetPlane=distal.clone().addScaledVector(axis,-distal.dot(axis)).normalize();
 results.push({side,angle,plane_error_degrees:THREE.MathUtils.radToDeg(restPlane.angleTo(targetPlane)),
               limb_direction_error_degrees:rig.snapshotDirections(frame).max_limb_direction_error_degrees});
}
console.log(JSON.stringify(results));
''')
        result = subprocess.run(['node', '--input-type=module', '-e', script], capture_output=True, text=True,
                                timeout=20, check=True)
        evidence = json.loads(result.stdout)
        self.assertEqual(len(evidence), 8)
        self.assertLess(max(x['plane_error_degrees'] for x in evidence), .001, evidence)
        self.assertLess(max(x['limb_direction_error_degrees'] for x in evidence), .001)


if __name__ == '__main__':
    unittest.main()
