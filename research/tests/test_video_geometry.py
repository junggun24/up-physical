import unittest
from research.motion_lab.video_geometry import validate_geometry_metadata


class VideoGeometryTests(unittest.TestCase):
    def test_normal_upright_hwc_resolutions_include_portrait(self):
        for width,height in [(322,240),(1024,576),(2048,2048),(720,1280)]:
            value=validate_geometry_metadata(width,height,'1:1',[])
            self.assertTrue(value['upright_square_pixel_supported'])
            self.assertEqual(value['native_size'],[width,height])

    def test_non_square_pixels_and_rotation_are_explicitly_rejected(self):
        for sar,rotations in [('200:219',[]),('1:1',[90]),('1:1',[-90]),('1:1',[180])]:
            with self.assertRaises(ValueError):validate_geometry_metadata(320,240,sar,rotations)


if __name__=='__main__':unittest.main()
