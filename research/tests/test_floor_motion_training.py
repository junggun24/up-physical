"""Expanded protocol budget and source binding; no fabricated training success."""
import unittest,tempfile
from pathlib import Path
from research.motion_lab.floor_motion_training import train_floor_model,experiment_code_hashes

class FloorTrainingContractTests(unittest.TestCase):
    def test_expanded_budget_is_bounded_before_any_optimizer_or_output(self):
        class Dataset:pass
        train=Dataset();validation=Dataset();train.split='train';validation.split='validation'
        train.manifest_sha256=validation.manifest_sha256='a'*64
        with tempfile.TemporaryDirectory() as temporary:
            out=Path(temporary)/'must-not-exist'
            for options in [{'steps':12001},{'max_seconds':901},{'seed':18}]:
                with self.assertRaises(ValueError):train_floor_model(train,validation,out,**options)
            self.assertFalse(out.exists())

    def test_source_binding_includes_new_phase_and_floor_code_plus_immutable_dependencies(self):
        hashes=experiment_code_hashes()
        for name in ['floor_motion_data.py','floor_motion_training.py','floor_motion_evaluation.py',
                     'floor_motion_pipeline.py','person_tracking_floor.py','person_tracking_temporal.py',
                     'global_person_tracking.py','person_detection_yolox.py','person_tracking.py','tracked_motion_model.py','tracked_motion_data.py','tracked_motion_training.py']:
            self.assertIn(name,hashes)

if __name__=='__main__':unittest.main()
