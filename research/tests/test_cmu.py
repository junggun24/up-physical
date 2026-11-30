from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

from research.motion_lab.cmu import CMU_JOINTS, parse_asf, parse_amc, forward_kinematics, import_cmu


SKELETON = """:version 1.10
:name diagnostic
:units
mass 1.0
length 0.45
angle deg
:root
order TX TY TZ RX RY RZ
axis XYZ
position 0 0 0
orientation 0 0 0
:bonedata
begin
id 1
name upper
direction 1 0 0
length 1
axis 0 0 0 XYZ
dof rz
limits (-180 180)
end
begin
id 2
name lower
direction 1 0 0
length 1
axis 0 0 0 XYZ
dof rz
limits (-180 180)
end
:hierarchy
begin
root upper
upper lower
end
"""
MOTION = """:FULLY-SPECIFIED
:DEGREES
1
root 0 0 0 0 0 0
upper 90
lower 0
3
root 2 0 0 0 0 0
upper 0
lower 90
"""


class CmuTest(unittest.TestCase):
    def test_known_hinge_rotation_and_cmu_units(self):
        skeleton = parse_asf(SKELETON)
        frames = parse_amc(MOTION, skeleton)
        first = forward_kinematics(skeleton, frames[0][1])
        scale = .0254 / .45
        np.testing.assert_allclose(first["upper"], [0, scale, 0], atol=1e-10)
        np.testing.assert_allclose(first["lower"], [0, 2 * scale, 0], atol=1e-10)
        second = forward_kinematics(skeleton, frames[1][1])
        np.testing.assert_allclose(second["root"], [2 * scale, 0, 0], atol=1e-10)
        np.testing.assert_allclose(second["lower"], [3 * scale, scale, 0], atol=1e-10)

    def test_axis_basis_changes_dof_axis(self):
        skeleton = parse_asf(SKELETON.replace("axis 0 0 0 XYZ\ndof rz", "axis 0 90 0 XYZ\ndof rz", 1))
        frames = parse_amc(MOTION, skeleton)
        points = forward_kinematics(skeleton, frames[0][1])
        # A z rotation in the bone's y-rotated basis is an x rotation in world space.
        np.testing.assert_allclose(points["upper"], [.0254 / .45, 0, 0], atol=1e-10)
        changed = SKELETON.replace("direction 1 0 0", "direction 0 1 0", 1)
        changed = changed.replace("axis 0 0 0 XYZ\ndof rz", "axis 0 90 0 XYZ\ndof rz", 1)
        skeleton = parse_asf(changed)
        points = forward_kinematics(skeleton, parse_amc(MOTION, skeleton)[0][1])
        np.testing.assert_allclose(points["upper"], [0, 0, .0254 / .45], atol=1e-10)

    def test_declared_noncommuting_bone_channels(self):
        skeleton = parse_asf(SKELETON.replace("dof rz", "dof rz rx", 1))
        motion = MOTION.replace("upper 90", "upper 90 90").replace("upper 0\n", "upper 0 0\n")
        points = forward_kinematics(skeleton, parse_amc(motion, skeleton)[0][1])
        np.testing.assert_allclose(points["upper"], [0, 0, .0254 / .45], atol=1e-10)

    def test_root_rotation_order_is_not_reversed(self):
        skeleton = parse_asf(SKELETON)
        motion = MOTION.replace("root 0 0 0 0 0 0", "root 0 0 0 90 0 90").replace("upper 90", "upper 0")
        frames = parse_amc(motion, skeleton)
        points = forward_kinematics(skeleton, frames[0][1])
        np.testing.assert_allclose(points["upper"], [0, .0254 / .45, 0], atol=1e-10)

    def test_non_cmu_units_need_override_and_large_frame_sets_are_rejected(self):
        alternate = SKELETON.replace("length 0.45", "length 1.0")
        with self.assertRaises(ValueError):
            parse_asf(alternate)
        self.assertEqual(parse_asf(alternate, length_to_meters=.01).length_to_meters, .01)
        with patch("research.motion_lab.cmu.MAX_AMC_FRAMES", 1):
            with self.assertRaises(ValueError):
                parse_amc(MOTION, parse_asf(SKELETON))

    def test_rejects_missing_channels_unknown_bones_and_nonmonotonic_frames(self):
        skeleton = parse_asf(SKELETON)
        for bad in [MOTION.replace("upper 90\n", ""), MOTION + "unknown 0\n",
                    MOTION.replace("\n3\n", "\n1\n"), MOTION.replace(":DEGREES", ":RADIANS")]:
            with self.assertRaises(ValueError):
                parse_amc(bad, skeleton)

    def test_import_requires_complete_supported_skeleton_and_explicit_rate(self):
        with tempfile.TemporaryDirectory() as directory:
            asf = Path(directory) / "test.asf"
            amc = Path(directory) / "test.amc"
            asf.write_text(SKELETON)
            amc.write_text(MOTION)
            with self.assertRaises(ValueError):
                import_cmu(asf, amc, frame_rate=120, source_id="unit-test", subject_id="unit")
            with self.assertRaises(ValueError):
                import_cmu(asf, amc, frame_rate=0, source_id="unit-test", subject_id="unit")

    def test_import_preserves_frame_gaps_mapping_and_original_hashes(self):
        names = CMU_JOINTS[1:]
        bones = []
        for index, name in enumerate(names, 1):
            bones.append(f"begin\nid {index}\nname {name}\ndirection 0 1 0\nlength 1\naxis 0 0 0 XYZ\ndof rz\nend")
        header = SKELETON.split(":bonedata")[0]
        text = header + ":bonedata\n" + "\n".join(bones) + "\n:hierarchy\nbegin\nroot " + " ".join(names) + "\nend\n"
        motion = ":FULLY-SPECIFIED\n:DEGREES\n"
        for frame in [1, 3]:
            motion += f"{frame}\nroot {frame} 0 0 0 0 0\n" + "\n".join(name + " 0" for name in names) + "\n"
        with tempfile.TemporaryDirectory() as directory:
            asf, amc = Path(directory) / "full.asf", Path(directory) / "full.amc"
            asf.write_text(text)
            amc.write_text(motion)
            result = import_cmu(asf, amc, frame_rate=60, source_id="handmade-full", subject_id="diagnostic",
                                rights_basis="hand-authored fixture")
        np.testing.assert_array_equal(result.timestamps_us, [0, 33333])
        np.testing.assert_allclose(result.joints_3d[:, 0, 0], np.array([1, 3]) * .0254 / .45)
        self.assertEqual(result.provenance["joint_mapping"]["left_wrist"], "lradius")
        self.assertEqual(len(result.provenance["amc_sha256"]), 64)


if __name__ == "__main__":
    unittest.main()
