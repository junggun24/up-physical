"""The v2 labels share the body's midpoint definitions with image observations."""
import copy
import unittest
import numpy as np

from research.motion_lab.data import JOINT_NAMES, PoseSequence
from research.motion_lab.cmu import CMU_JOINTS
from research.motion_lab.cmu import parse_asf, parse_amc, forward_kinematics
from research.tests.test_cmu import SKELETON, MOTION
from research.motion_lab.skeleton_v2 import (
    CANONICAL_SKELETON, DIRECT_JOINTS, canonicalize_sequence, canonicalize_xy,
)


def sequence(times=(0, 8333, 16667, 25000, 33333), source_id='authored-trial'):
    points=np.arange(len(times)*17*3,dtype=float).reshape(len(times),17,3)/100
    return PoseSequence(source_id,'authored-person',np.asarray(times,dtype=np.int64),points,
                        np.ones((len(times),17),dtype=bool),
                        {'source_type':'synthetic','rights_basis':'hand-authored diagnostic',
                         'joint_mapping':dict(zip(JOINT_NAMES,CMU_JOINTS))}).validate()


class CanonicalSkeletonTest(unittest.TestCase):
    def test_raw_root_and_thorax_do_not_substitute_for_midpoints(self):
        raw=sequence();original=copy.deepcopy(raw)
        result=canonicalize_sequence(raw)
        p=result.joints_3d
        np.testing.assert_array_equal(p[:,DIRECT_JOINTS],raw.joints_3d[:,DIRECT_JOINTS])
        np.testing.assert_allclose(p[:,0],(raw.joints_3d[:,1]+raw.joints_3d[:,4])/2)
        np.testing.assert_allclose(p[:,8],(raw.joints_3d[:,11]+raw.joints_3d[:,14])/2)
        np.testing.assert_allclose(p[:,7],(p[:,0]+p[:,8])/2)
        self.assertFalse(np.array_equal(p[:,0],raw.joints_3d[:,0]))
        self.assertFalse(np.array_equal(p[:,8],raw.joints_3d[:,8]))
        self.assertTrue(result.valid_mask[:,:9].all())
        self.assertFalse(result.valid_mask[:,9:11].any())
        self.assertEqual(result.provenance['canonical_skeleton'],CANONICAL_SKELETON)
        self.assertEqual(result.provenance['canonicalization']['source_root_translation_removed'],False)
        np.testing.assert_array_equal(raw.joints_3d,original.joints_3d)
        self.assertEqual(raw.provenance,original.provenance)

    def test_proxy_head_is_finite_explicit_and_never_a_supervised_body_point(self):
        raw=sequence();out=canonicalize_sequence(raw)
        np.testing.assert_allclose(out.joints_3d[:,10],(raw.joints_3d[:,9]+raw.joints_3d[:,10])/2)
        np.testing.assert_allclose(out.joints_3d[:,9],.75*out.joints_3d[:,8]+.25*out.joints_3d[:,10])
        self.assertFalse(out.valid_mask[:,9:11].any())
        self.assertIn('not equivalent',out.provenance['canonicalization']['head_neck_note'])

    def test_missing_parent_invalidates_derived_point_and_no_canonical_double_conversion(self):
        raw=sequence();raw.valid_mask[0,1]=False;raw.valid_mask[1,11]=False
        out=canonicalize_sequence(raw)
        self.assertFalse(out.valid_mask[0,0]);self.assertFalse(out.valid_mask[0,7])
        self.assertFalse(out.valid_mask[1,8]);self.assertFalse(out.valid_mask[1,7])
        with self.assertRaises(ValueError):canonicalize_sequence(out)
        bad=sequence();bad.provenance['joint_mapping']['right_hip']='root'
        with self.assertRaises(ValueError):canonicalize_sequence(bad)

    def test_projection_midpoints_recomputed_in_image_space(self):
        raw=sequence();xyz=raw.joints_3d[0]+[0,0,4]
        xy=xyz[:,:2]/xyz[:,2:]
        result,valid=canonicalize_xy(xy,raw.valid_mask[0])
        np.testing.assert_allclose(result[0],(xy[1]+xy[4])/2)
        np.testing.assert_allclose(result[8],(xy[11]+xy[14])/2)
        np.testing.assert_allclose(result[7],(result[0]+result[8])/2)
        self.assertFalse(valid[9:11].any())
        self.assertFalse(np.shares_memory(result,xy))
        with self.assertRaises(ValueError):canonicalize_xy(xy,valid.astype(float))

    def test_importer_fk_matches_independent_row_vector_spec_with_noncommuting_axes(self):
        # ASF reference vM=vXYZ, L=Cinv*M*C*B is expressed for row vectors.
        # Independently form those row matrices rather than reuse _euler/FK.
        def row(axis,angle):
            t=np.deg2rad(angle);c,s=np.cos(t),np.sin(t)
            return {'x':np.array([[1,0,0],[0,c,s],[0,-s,c]]),
                    'y':np.array([[c,0,-s],[0,1,0],[s,0,c]]),
                    'z':np.array([[c,s,0],[-s,c,0],[0,0,1]])}[axis]
        text=SKELETON.replace('axis 0 0 0 XYZ\ndof rz','axis 15 30 40 XYZ\ndof rz rx ry',1)
        motion=MOTION.replace('root 0 0 0 0 0 0','root 2 3 4 20 30 40').replace('upper 90','upper 35 60 15').replace('upper 0\n','upper 0 0 0\n')
        skeleton=parse_asf(text);frames=parse_amc(motion,skeleton)
        got=forward_kinematics(skeleton,frames[0][1]);scale=.0254/.45
        root_rotation=row('x',20)@row('y',30)@row('z',40)
        c=row('x',15)@row('y',30)@row('z',40)
        m=row('z',35)@row('x',60)@row('y',15)
        local=np.linalg.inv(c)@m@c
        expected=np.array([2,3,4])*scale+np.array([1,0,0])@local@root_rotation*scale
        np.testing.assert_allclose(got['upper'],expected,atol=1e-12)
        expected_lower=expected+np.array([1,0,0])@local@root_rotation*scale
        np.testing.assert_allclose(got['lower'],expected_lower,atol=1e-12)

if __name__=='__main__':unittest.main()
