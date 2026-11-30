"""Image-only tracking, missing-state and safe-cache regression tests."""
import contextlib
import json
from pathlib import Path
import tempfile
import unittest

import av
import numpy as np

from research.motion_lab.person_tracking import (
    PersonTracker, make_tracking_config, repair_white_flash_rgb,
    track_video_segment, load_tracking_cache, QUALITY_WHITE_FLASH, QUALITY_RGB_INTERPOLATED,
)


class _Point:
    def __init__(self,x,y):self.x=x;self.y=y;self.visibility=.99;self.presence=.99
    @property
    def z(self):raise AssertionError('estimated depth must never be read')


class _Result:
    def __init__(self,poses):self.pose_landmarks=poses
    @property
    def pose_world_landmarks(self):raise AssertionError('world3D must never be read')


def image_only_detector(rgb):
    mask=(rgb[:,:,0]>200)&(rgb[:,:,1]<50)&(rgb[:,:,2]<50)
    yy,xx=np.where(mask)
    if len(xx)<8:return _Result([])
    w,h=rgb.shape[1],rgb.shape[0];x0,x1=xx.min(),xx.max();y0,y1=yy.min(),yy.max()
    # This test detector derives every coordinate only from the RGB rectangle.
    xy=[(.5,.1)]*33
    for j,v in {11:(.2,.25),12:(.8,.25),13:(0,.5),14:(1,.5),15:(0,0),16:(1,0),
                23:(.3,.6),24:(.7,.6),25:(.25,.8),26:(.75,.8),27:(.1,1),28:(.9,1),
                29:(.1,1),30:(.9,1),31:(.1,1),32:(.9,1)}.items():xy[j]=v
    return _Result([[_Point((x0+x*(x1-x0))/w,(y0+y*(y1-y0))/h) for x,y in xy]])


class TrackingTests(unittest.TestCase):
    def image(self,w=96,h=64,x=10):
        image=np.zeros((h,w,3),np.uint8);image[h//4:3*h//4,x:x+max(8,w//8),0]=255
        return image

    def test_rgb_moving_person_general_resolutions_and_ema_never_cuts_current_joints(self):
        for w,h in [(96,64),(322,240),(1024,576)]:
            tracker=PersonTracker(image_only_detector,make_tracking_config())
            for x in [1,w//4,w//2,3*w//4]:
                rgb=self.image(w,h,x);before=rgb.copy();r=tracker.update(rgb)
                self.assertEqual(r['rgb_uint8'].shape,(96,96,3));self.assertTrue(r['frame_valid'])
                self.assertTrue((np.abs(r['image_joints_xy'][r['valid_mask']])<=1).all())
                np.testing.assert_array_equal(rgb,before)
                self.assertTrue(np.isfinite(r['crop_transform']).all())
            with self.assertRaises(TypeError):tracker.update(self.image(),target=np.zeros((17,3)))
            with self.assertRaises(TypeError):tracker.update(self.image(),source_frame_id=123)

    def test_missing_and_reacquired_never_return_plausible_image_pose(self):
        tracker=PersonTracker(image_only_detector,make_tracking_config())
        self.assertTrue(tracker.update(self.image())['frame_valid'])
        for _ in range(5):
            r=tracker.update(np.zeros((64,96,3),np.uint8))
            self.assertFalse(r['frame_valid']);self.assertFalse(r['valid_mask'].any())
            self.assertFalse(r['image_joints_xy'].any());self.assertFalse(r['confidence'].any())
            self.assertEqual(r['tracking_state'],0)
        r=tracker.update(self.image(x=65));self.assertTrue(r['frame_valid']);self.assertEqual(r['tracking_state'],2)

    def test_depth_and_world_traps_are_not_accessed_and_bad_native_input_rejected(self):
        tracker=PersonTracker(image_only_detector,make_tracking_config())
        self.assertTrue(tracker.update(self.image())['frame_valid'])
        with self.assertRaises(ValueError):tracker.update(self.image().astype(np.float32))
        with self.assertRaises(ValueError):tracker.update(np.zeros((64,96,4),np.uint8))

    def test_bounded_white_rgb_repair_leaves_pose_missing(self):
        tracker=PersonTracker(image_only_detector,make_tracking_config())
        records=[tracker.update(self.image(x=10)),tracker.update(np.full((64,96,3),255,np.uint8)),tracker.update(self.image(x=20))]
        self.assertFalse(records[1]['frame_valid']);self.assertTrue(records[1]['quality_flags']&QUALITY_WHITE_FLASH)
        repaired=repair_white_flash_rgb(records,make_tracking_config())
        self.assertFalse(repaired[1]['frame_valid']);self.assertFalse(repaired[1]['valid_mask'].any())
        self.assertTrue(repaired[1]['quality_flags']&QUALITY_RGB_INTERPOLATED)
        self.assertFalse(np.array_equal(records[1]['rgb_uint8'],repaired[1]['rgb_uint8']))
        long=[tracker.update(self.image())]+[tracker.update(np.full((64,96,3),255,np.uint8)) for _ in range(3)]+[tracker.update(self.image())]
        long=repair_white_flash_rgb(long,make_tracking_config())
        self.assertFalse(any(x['quality_flags']&QUALITY_RGB_INTERPOLATED for x in long[1:4]))

    def fixture_video(self,root):
        path=root/'source.mkv'
        with av.open(str(path),'w') as container:
            stream=container.add_stream('ffv1',rate=25);stream.width=96;stream.height=64;stream.pix_fmt='bgr0'
            for i in range(9):
                frame=av.VideoFrame.from_ndarray(self.image(x=5+i*4),format='rgb24')
                for packet in stream.encode(frame):container.mux(packet)
            for packet in stream.encode():container.mux(packet)
        return path

    def test_cache_preserves_original_pts_and_geometry_without_identity_or_gt_arrays(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t);video=self.fixture_video(root);model=root/'fixture.task';model.write_bytes(b'not-a-real-model-test-only')
            def factory(path,config):return contextlib.nullcontext(image_only_detector)
            path=track_video_segment(video,list(range(9)),root/'cache',model_path=model,source_fps=25,
                                     config=make_tracking_config(),detector_factory=factory)
            with self.assertRaisesRegex(ValueError,'test detector'):load_tracking_cache(path)
            arrays,manifest=load_tracking_cache(path,allow_test_detector=True)
            with av.open(str(video)) as c:frames=list(c.decode(video=0))
            np.testing.assert_array_equal(arrays['raw_pts'],[f.pts for f in frames])
            np.testing.assert_array_equal(arrays['source_timestamps_us'],np.arange(9)*40000)
            np.testing.assert_array_equal(arrays['native_size'],np.tile([96,64],(9,1)))
            self.assertFalse(any('world' in x or 'target' in x or 'subject' in x or '3d' in x for x in arrays))
            self.assertTrue(manifest['test_detector_injected']);self.assertEqual(arrays['image_joints_xy'].shape,(9,33,2))
            self.assertTrue(all(x.dtype.kind!='O' for x in arrays.values()))
            with (root/'cache'/'arrays.npz').open('ab') as f:f.write(b'changed')
            with self.assertRaisesRegex(ValueError,'hash'):load_tracking_cache(path,allow_test_detector=True)


if __name__=='__main__':unittest.main()
