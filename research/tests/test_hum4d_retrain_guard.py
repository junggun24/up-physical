import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np

from research.motion_lab.hum4d_retrain_guard import review_registration, guarded_retrain, RegistrationBlocked
from research.motion_lab.hum4d_calibration import project_camera
from research.motion_lab.public_rgb_data import map_smpl24_midpoints


def fixture(root):
    def save(name, data):
        p=root/name;p.write_text(json.dumps(data));return {'path':name,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()}
    joints=np.random.default_rng(9).normal(0,.2,(196,24,3))
    source=root/'pose.npz'
    names=np.array([f'/authored/color/20260101_000000_Color_{1700000000000+i*67}.png' for i in range(196)],object)
    np.savez(source,joints24=joints,fps=np.array(15),imgname=names)
    points,_=map_smpl24_midpoints(joints)
    camera={'K':[[600.,0,320],[0,600,240],[0,0,1]],'distortion':[0.]*5,
            'rvec':[0.,0.,0.],'tvec':[0.,0.,4.],'R':np.eye(3).tolist()}
    indices=[2,26,50,74,98,122,146,170]
    projected,_=project_camera(points,camera)
    records=[];annotations=[]
    for i in indices:
        path=root/f'image-{i}.bin';path.write_bytes(f'authored-{i}'.encode())
        digest=hashlib.sha256(path.read_bytes()).hexdigest()
        raw=[{'y':y/480,'visibility':1.,'presence':1.} for y in (0.,480.)]*6
        records.append({'source_index':i,'path':path.name,'sha256':digest,'image_size':[640,480],
                        'xy_px':projected[i].tolist(),'observed':[True]*17,'raw_image_landmarks':raw})
        annotations.append({'original_rgb_index':i,'rgb_path':path.name,'rgb_sha256':digest,
                            'joint_indices':[1,2,3,4,5,6,11,12,13,14,15,16],
                            'xy_px':projected[i,[1,2,3,4,5,6,11,12,13,14,15,16]].tolist(),
                            'observed_mask':[True]*12,'uncertainty_radius_px':0.})
    assets={
        'source_manifest':save('manifest.json',{'schema_version':'authored-synthetic-registration-fixture'}),
        'source_3d':{'path':'pose.npz','sha256':hashlib.sha256(source.read_bytes()).hexdigest()},
        'camera_xml':save('calibration.json',{'fixture_camera':True}),
        'frozen_protocol':save('protocol.json',{'winner_frozen_before_new_pixels':True,
            'camera_refit_or_candidate_selection_on_check':False,'globally_unseen_check_rgb_indices':indices,
            'image_row_offset':0.,'image_frames_per_label':1.,'intrinsics_hypothesis':'fixture'}),
        'fit_ranking':save('ranking.json',{'heldout_check_used':False,'candidates':[{
            'image_row_offset':0.,'image_frames_per_label':1.,'intrinsics_hypothesis':'fixture',
            'actual_fit_rgb_indices':[0,24,48,72,96,120,144,168],'camera':camera}]}),
        'check_observations':save('observations.json',{'source_type':'authored_synthetic_image_xy',
            'source_3d_used':False,'clips':[{'records':records}]}),
        'independent_annotations':save('annotations.json',{'annotation_source':'authored_synthetic_independent_fixture',
            'independent_of_3d_projection':True,'independent_of_detector_xy':True,
            'frozen_before_heldout_scores_or_projection_seen':True,'frames':annotations}),
        'validation_report':save('validation.json',{'schema_version':'hum4d-jump-global-pixel-validation-v1',
            'camera':camera,'fit_winner':{'image_row_offset':0.,'image_frames_per_label':1.,'intrinsics_hypothesis':'fixture'},
            'check_rgb_indices':indices,'camera_refitted_on_check':False,'check_used_for_candidate_selection':False})}
    review={'schema_version':'motion-lab-registration-retrain-review-v1','purpose':'synthetic_fixture',
            'assets':assets,'target_association_supported':True,'temporal_alignment_supported':True}
    p=root/'review.json';p.write_text(json.dumps(review));return p,review


class RetrainGuardTests(unittest.TestCase):
    def test_valid_synthetic_contract_is_explicit_and_can_invoke_callback(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,_=fixture(root)
            with self.assertRaises(ValueError):review_registration(path,root=root)
            result=review_registration(path,root=root,allow_synthetic=True)
            self.assertTrue(result['eligible_for_retrain']);self.assertFalse(result['real_registration_verified'])
            calls=[]
            answer=guarded_retrain(path,lambda:calls.append(1) or 'called',root=root,allow_synthetic=True)
            self.assertEqual(answer,'called');self.assertEqual(calls,[1])

    def test_changed_measurements_cannot_be_approved_by_report_pass_flags(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,review=fixture(root)
            p=root/'annotations.json';a=json.loads(p.read_text())
            for frame in a['frames']:frame['xy_px']=(np.array(frame['xy_px'])+100).tolist()
            p.write_text(json.dumps(a));review['assets']['independent_annotations']['sha256']=hashlib.sha256(p.read_bytes()).hexdigest()
            report=root/'validation.json';d=json.loads(report.read_text());d['experimental_registration_accepted']=True
            d['independent_AI_check']={'passed':True,'median_px':0,'p95_px':0};report.write_text(json.dumps(d))
            review['assets']['validation_report']['sha256']=hashlib.sha256(report.read_bytes()).hexdigest();path.write_text(json.dumps(review))
            calls=[]
            with self.assertRaises(RegistrationBlocked):guarded_retrain(path,lambda:calls.append(1),root=root,allow_synthetic=True)
            self.assertEqual(calls,[])

    def test_stale_sources_and_overlap_are_rejected_before_callback(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,review=fixture(root)
            (root/'image-2.bin').write_bytes(b'changed')
            with self.assertRaises(ValueError):review_registration(path,root=root,allow_synthetic=True)
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,review=fixture(root)
            rank=root/'ranking.json';data=json.loads(rank.read_text());data['candidates'][0]['actual_fit_rgb_indices'][0]=2
            rank.write_text(json.dumps(data));review['assets']['fit_ranking']['sha256']=hashlib.sha256(rank.read_bytes()).hexdigest();path.write_text(json.dumps(review))
            result=review_registration(path,root=root,allow_synthetic=True)
            self.assertFalse(result['eligible_for_retrain']);self.assertIn('fit_check_pixel_overlap',result['blocking_reasons'])

    def test_unresolved_time_or_target_blocks_even_good_geometry(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,review=fixture(root);review['temporal_alignment_supported']=False
            path.write_text(json.dumps(review));result=review_registration(path,root=root,allow_synthetic=True)
            self.assertFalse(result['eligible_for_retrain']);self.assertIn('temporal_alignment_unresolved',result['blocking_reasons'])

    def test_any_other_candidate_using_check_pixels_blocks_global_holdout(self):
        with tempfile.TemporaryDirectory() as folder:
            root=Path(folder);path,review=fixture(root);rank=root/'ranking.json'
            data=json.loads(rank.read_text());other=copy.deepcopy(data['candidates'][0])
            other['actual_fit_rgb_indices'][0]=2;data['candidates'].append(other)
            rank.write_text(json.dumps(data));review['assets']['fit_ranking']['sha256']=hashlib.sha256(rank.read_bytes()).hexdigest()
            path.write_text(json.dumps(review));result=review_registration(path,root=root,allow_synthetic=True)
            self.assertFalse(result['eligible_for_retrain']);self.assertIn('fit_check_pixel_overlap',result['blocking_reasons'])


if __name__=='__main__':unittest.main()
