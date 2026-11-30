"""Hash/asset safety checks use authored files, not pretend model outputs."""
import json,tempfile,unittest
from pathlib import Path
from unittest.mock import patch
from research.motion_lab.mpi_inf_3dhp import digest
from research.motion_lab.floor_motion_pipeline import BUNDLE_SCHEMA,load_floor_motion_pipeline

class FloorPipelineBindingTests(unittest.TestCase):
    def test_bundle_preprocessing_cannot_differ_from_frozen_checkpoint_metadata(self):
        from research.motion_lab.floor_motion_training import experiment_code_hashes
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);asset=root/'heavy.task';asset.write_bytes(b'authored asset fixture')
            (root/'model.pt').write_bytes(b'authored model byte fixture, never Torch loaded')
            (root/'selection-lock.json').write_text('{}');(root/'tracking-config.json').write_text('{"fixture":true}')
            freeze={'detector_model_path':str(asset),'detector_asset_sha256':digest(asset),'config':{'fixture':True}}
            modules=experiment_code_hashes()
            bundle={'schema_version':BUNDLE_SCHEMA,'checkpoint_sha256':digest(root/'model.pt'),
                'selection_lock_sha256':digest(root/'selection-lock.json'),'tracking_config_sha256':digest(root/'tracking-config.json'),
                'frontend_freeze':freeze,'assets_sha256':{str(asset):digest(asset)},'module_sha256':modules}
            (root/'bundle.json').write_text(json.dumps(bundle))
            wire={'metadata':{'frontend_freeze':{'different':True},'code_sha256':modules},'statistics':{}}
            with patch('research.motion_lab.floor_motion_pipeline.load_training_checkpoint',return_value=(None,None,None,wire)):
                with self.assertRaisesRegex(ValueError,'checkpoint|preprocessing'):
                    load_floor_motion_pipeline(root)

    def test_changed_auxiliary_person_detector_is_rejected_before_model_loading(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary)
            for name in ['model.pt','selection-lock.json','tracking-config.json','person.tflite']:(root/name).write_bytes(name.encode())
            asset=root/'person.tflite';original=digest(asset)
            bundle={'schema_version':BUNDLE_SCHEMA,'checkpoint_sha256':digest(root/'model.pt'),
                'selection_lock_sha256':digest(root/'selection-lock.json'),'tracking_config_sha256':digest(root/'tracking-config.json'),
                'assets_sha256':{str(asset):original},'module_sha256':{}}
            (root/'bundle.json').write_text(json.dumps(bundle));asset.write_bytes(b'changed detector')
            with patch('research.motion_lab.floor_motion_pipeline.load_training_checkpoint',side_effect=AssertionError('must reject before Torch load')):
                with self.assertRaisesRegex(ValueError,'asset'):
                    load_floor_motion_pipeline(root)

if __name__=='__main__':unittest.main()
