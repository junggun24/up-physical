"""Resampling is explicit interpolation, never relabeling source frame timestamps."""
import unittest
import hashlib
from pathlib import Path
import tempfile
import numpy as np

from research.motion_lab.dataset_v2 import import_cmu_v2, resample_sequence
from research.motion_lab.cmu import CMU_JOINTS
from research.motion_lab.skeleton_v2 import canonicalize_sequence
from research.tests.test_skeleton_v2 import sequence


class DatasetV2Test(unittest.TestCase):
    def test_rounded_30hz_endpoint_is_not_lost(self):
        original=canonicalize_sequence(sequence((0,8333,16667,25000,33333)))
        out=resample_sequence(original,target_fps=30)
        np.testing.assert_array_equal(out.timestamps_us,[0,33333])

    def test_120hz_to_30hz_preserves_original_timestamp_brackets(self):
        original=canonicalize_sequence(sequence((1000,9333,17667,26000,34333,42667,51000,59333,67667)))
        result=resample_sequence(original,target_fps=30)
        np.testing.assert_array_equal(result.timestamps_us,[1000,34333,67667])
        np.testing.assert_array_equal(result.joints_3d,original.joints_3d[[0,4,8]])
        report=result.provenance['resampling']
        self.assertEqual(report['original_timestamps_us'],original.timestamps_us.tolist())
        self.assertEqual(report['source_left_index'],[0,4,8])
        self.assertEqual(report['source_right_index'],[0,4,8])
        self.assertEqual(report['source_frame_count'],9)
        self.assertEqual(report['target_frame_count'],3)
        self.assertEqual(report['target_fps'],30)
        self.assertFalse(result.valid_mask[:,9:11].any())

    def test_linear_interpolation_records_fraction_and_respects_null_and_gap(self):
        original=canonicalize_sequence(sequence((0,20000,40000,120000)))
        original.valid_mask[2,3]=False
        out=resample_sequence(original,target_fps=30,max_gap_us=50000)
        np.testing.assert_array_equal(out.timestamps_us,[0,33333,66667,100000])
        r=out.provenance['resampling']
        self.assertEqual(r['source_left_index'],[0,1,2,2])
        self.assertEqual(r['source_right_index'],[0,2,3,3])
        self.assertAlmostEqual(r['interpolation_fraction'][1],13333/20000)
        expected=original.joints_3d[1]*(1-13333/20000)+original.joints_3d[2]*(13333/20000)
        np.testing.assert_allclose(out.joints_3d[1],expected)
        self.assertFalse(out.valid_mask[1,3])
        self.assertFalse(out.valid_mask[2:].any())

    def test_rejects_noncanonical_rate_and_repeat_resampling(self):
        with self.assertRaises(ValueError):resample_sequence(sequence())
        original=canonicalize_sequence(sequence())
        for rate in (0,True,1000,float('nan')):
            with self.assertRaises(ValueError):resample_sequence(original,target_fps=rate)
        out=resample_sequence(original)
        with self.assertRaises(ValueError):resample_sequence(out)
        with self.assertRaises(ValueError):resample_sequence(original,max_gap_us=0)

    def test_import_keeps_actual_native_amc_frame_numbers_and_hash(self):
        names=CMU_JOINTS[1:]
        bones='\n'.join(f'begin\nid {i}\nname {name}\ndirection 0 1 0\nlength 1\naxis 0 0 0 XYZ\ndof rz\nend'
                        for i,name in enumerate(names,1))
        asf=':units\nmass 1\nlength 0.45\nangle deg\n:root\norder TX TY TZ RX RY RZ\naxis XYZ\nposition 0 0 0\norientation 0 0 0\n:bonedata\n'+bones+'\n:hierarchy\nbegin\nroot '+' '.join(names)+'\nend\n'
        amc=':FULLY-SPECIFIED\n:DEGREES\n'
        for frame in (1,3,5,7,9):
            amc+=f'{frame} # explicit source frame\nroot {frame} 0 0 0 0 0\n'+'\n'.join(name+' 0' for name in names)+'\n'
        with tempfile.TemporaryDirectory() as td:
            a,b=Path(td)/'test.asf',Path(td)/'test.amc';a.write_text(asf);b.write_text(amc)
            result=import_cmu_v2(a,b,frame_rate=120,source_id='authored',subject_id='author',rights_basis='hand-authored diagnostic')
        self.assertEqual(result.provenance['source_frame_indices'],[1,3,5,7,9])
        self.assertEqual(result.provenance['amc_sha256'],hashlib.sha256(amc.encode()).hexdigest())
        np.testing.assert_array_equal(result.timestamps_us,[0,33333,66667])
        self.assertEqual(result.provenance['resampling']['source_left_index'],[0,2,4])

    def test_output_bound_and_near_int64_timestamp_are_safe(self):
        long=canonicalize_sequence(sequence((0,1_000_000_000_000)))
        with self.assertRaises(ValueError):resample_sequence(long)
        end=np.iinfo(np.int64).max
        near=canonicalize_sequence(sequence((end-33333,end)))
        result=resample_sequence(near)
        np.testing.assert_array_equal(result.timestamps_us,[end-33333,end])

if __name__=='__main__':unittest.main()
