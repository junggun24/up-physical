"""Authored fixtures exercise indexing/calibration; they are not real-data QA."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import av
import numpy as np
from scipy.io import savemat

from research.motion_lab.mpi_inf_3dhp import (
    MPI3DHPDataset, load_annotations, read_calibration, map_body28, project_camera,
)


class MPI3DHPTests(unittest.TestCase):
    def fixture(self, root):
        k=np.array([[40.,0,32.],[0,40.,32.],[0,0,1.]])
        intrinsic=np.eye(4);intrinsic[:3,:3]=k
        (root/'camera.calibration').write_text(
            'Skeletool Camera Calibration File V1.0\nname 0\n size 64 64\n'
            +' intrinsic '+' '.join(map(str,intrinsic.flat))+'\n'
            +' extrinsic '+' '.join(map(str,np.eye(4).flat))+'\n radial 0\n')
        points=np.zeros((8,28,3));points[:,:,2]=3000
        points[:,:,0]=np.linspace(-300,300,28)
        points[:,:,1]=np.linspace(-600,600,28)
        points[:,:,0]+=np.arange(8)[:,None]*10
        cells3=np.empty((2,1),object);cells2=np.empty((2,1),object)
        # Annotation cell order deliberately differs from the camera ID.
        cells3[0,0]=points.reshape(8,-1)+100
        cells3[1,0]=points.reshape(8,-1)
        cells2[0,0]=project_camera((points+100)/1000,k).reshape(8,-1)
        cells2[1,0]=project_camera(points/1000,k).reshape(8,-1)
        savemat(root/'annot.mat',{'cameras':np.array([[7,0]]),'frames':np.arange(8)[:,None],
                                  'annot3':cells3,'annot2':cells2,
                                  'univ_annot3':cells3})
        with av.open(str(root/'video_0.avi'),'w') as c:
            stream=c.add_stream('ffv1',rate=25);stream.width=64;stream.height=64;stream.pix_fmt='bgr0'
            for i in range(8):
                frame=av.VideoFrame.from_ndarray(np.full((64,64,3),i*20,np.uint8),format='rgb24')
                for packet in stream.encode(frame):c.mux(packet)
            for packet in stream.encode():c.mux(packet)
        return points

    def test_camera_id_mapping_and_zero_based_frame_ids(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);points=self.fixture(root)
            a=load_annotations(root/'annot.mat',0)
            np.testing.assert_array_equal(a['frame_indices'],np.arange(8))
            np.testing.assert_allclose(a['camera_points_m'],points/1000)
            with self.assertRaises(ValueError):load_annotations(root/'annot.mat',3)

    def test_midpoints_axes_and_head_mask(self):
        x=np.arange(2*28*3,dtype=float).reshape(2,28,3)/1000
        mapped,mask=map_body28(x)
        expected=(x[:,23]+x[:,18])/2*np.array([1,-1,-1])
        np.testing.assert_allclose(mapped[:,0],expected)
        np.testing.assert_allclose(mapped[:,8],(x[:,9]+x[:,14])/2*np.array([1,-1,-1]))
        np.testing.assert_allclose(mapped[:,7],(mapped[:,0]+mapped[:,8])/2)
        self.assertFalse(mask[:,9:11].any())

    def test_calibration_projection_does_not_apply_extrinsics_twice(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            a=load_annotations(root/'annot.mat',0);c=read_calibration(root/'camera.calibration',0)
            np.testing.assert_allclose(project_camera(a['camera_points_m'],c['K']),a['source_xy_px'],atol=1e-8)
            self.assertEqual(c['image_size'],(64,64))

    def test_real_loader_requires_explicit_research_opt_in_and_preserves_indices(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            with self.assertRaises(ValueError):MPI3DHPDataset(root,frame_indices=[2,3,4,5,6])
            data=MPI3DHPDataset(root,frame_indices=[2,3,4,5,6],allow_research_only=True,
                               window_size=3,image_size=(32,32))
            item=data[0]
            self.assertEqual(tuple(item['rgb'].shape),(3,3,32,32))
            self.assertEqual(item['source_frame_indices'].tolist(),[2,3,4])
            self.assertEqual(item['video_timestamps_us'].tolist(),[80000,120000,160000])
            self.assertFalse(item['measured_training_ready'])
            self.assertFalse(data.audits[0]['paired_gate_passed'])
            self.assertTrue(data.audits[0]['published_temporal_pair_passed'])
            self.assertFalse(data.audits[0]['manual_landmark_gate_passed'])

    def test_no_window_bridges_missing_source_frames(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            with self.assertRaisesRegex(ValueError,'complete temporal windows'):
                MPI3DHPDataset(root,frame_indices=[0,2,4],allow_research_only=True,window_size=3)

    def test_unsigned_descending_or_overflowing_frame_ids_are_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            for ids in (np.array([4,2,1],dtype=np.uint64),np.array([0,2**64-1],dtype=np.uint64)):
                with self.assertRaisesRegex(ValueError,'frame IDs'):
                    MPI3DHPDataset(root,frame_indices=ids,allow_research_only=True,window_size=3)

    def test_nonmonotonic_decoded_pts_require_explicit_official_frame_clock(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            original_open=av.open
            class Container:
                def __enter__(self):
                    self.c=original_open(str(root/'video_0.avi'));self.streams=self.c.streams
                    return self
                def __exit__(self,*args):self.c.close()
                def decode(self,stream):
                    for i,f in enumerate(self.c.decode(stream)):
                        f.pts=[1,2,5,4,3,6,7,8][i]
                        yield f
            with patch('research.motion_lab.mpi_inf_3dhp.av.open',side_effect=lambda *_:Container()):
                with self.assertRaisesRegex(ValueError,'PTS'):
                    MPI3DHPDataset(root,frame_indices=[0,1,2,3,4],allow_research_only=True)
                data=MPI3DHPDataset(root,frame_indices=[0,1,2,3,4],allow_research_only=True,
                                    clock_basis='official_zero_based_frame_ordinal_25hz')
            self.assertEqual(data[0]['video_timestamps_us'].tolist(),[0,40000,80000,120000,160000])
            self.assertEqual(data[0]['decoded_pts'].tolist(),[1,2,5,4,3])
            self.assertEqual(data.audits[0]['decoded_raw_pts_nonmonotonic_count'],2)

    def test_mismatched_2d_or_unavailable_tail_is_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);self.fixture(root)
            with self.assertRaises(ValueError):
                MPI3DHPDataset(root,frame_indices=[6,7,8],allow_research_only=True,window_size=3)
            content=(root/'camera.calibration').read_text().replace('40.0','80.0')
            (root/'camera.calibration').write_text(content)
            with self.assertRaisesRegex(ValueError,'projection'):
                MPI3DHPDataset(root,frame_indices=[0,1,2],allow_research_only=True,window_size=3)


if __name__=='__main__':unittest.main()
