"""End-to-end authored synthetic RGB audit and actual DataLoader proof."""
from pathlib import Path
import tempfile
import unittest

from research.motion_lab.paired_demo import run_demo


class PairedDemoTests(unittest.TestCase):
    def test_clean_and_physically_corrupt_pairs_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / 'demo'
            result = run_demo(output)
            self.assertTrue(result['clean_paired_gate_passed'])
            self.assertFalse(result['measured_training_ready'])
            self.assertEqual(result['real_rgb_3d_pairs_verified'], 0)
            self.assertEqual(result['batch_rgb_shape'], [2, 3, 3, 48, 48])
            self.assertEqual(result['first_original_video_pts_us'], 5_000_000)
            self.assertTrue(result['corrupted_cases']['sync']['rejected'])
            self.assertTrue(result['corrupted_cases']['extrinsic']['rejected'])
            self.assertGreater((output / 'synthetic-alignment-preview.png').stat().st_size, 100)
            summary = (output / 'summary.json').read_bytes()
            with self.assertRaises(FileExistsError):
                run_demo(output)
            self.assertEqual((output / 'summary.json').read_bytes(), summary)


if __name__ == '__main__':
    unittest.main()
