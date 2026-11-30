"""Authored ONNX-head fixtures check audited arithmetic, not detector accuracy."""
import tempfile,unittest
from pathlib import Path
from unittest.mock import patch
import numpy as np
from research.motion_lab.person_detection_yolox import (
    YoloXPersonDetector,prepare_rgb,decode_person_output,MODEL_SHA256)

def head_box(raw,index,box,score=.9,category=0,ratio=2.):
    # First80 head cells have stride8 and horizontal grid=index.
    x0,y0,x1,y1=np.array(box)*ratio;stride=8.
    raw[index,:4]=[(x0+x1)/2/stride-index,(y0+y1)/2/stride,np.log((x1-x0)/stride),np.log((y1-y0)/stride)]
    raw[index,4]=1.;raw[index,5+category]=score

class YoloXPersonTests(unittest.TestCase):
    def test_RGB_top_left114_letterbox_and_non_square_native_inverse(self):
        rgb=np.zeros((160,320,3),np.uint8);rgb[:]=[255,4,7]
        blob,ratio=prepare_rgb(rgb)
        self.assertEqual(blob.shape,(1,3,640,640));self.assertEqual(blob.dtype,np.float32)
        np.testing.assert_array_equal(blob[0,:,0,0],[255,4,7])
        np.testing.assert_array_equal(blob[0,:,500,500],[114,114,114])
        self.assertEqual(ratio,2.)
        raw=np.zeros((8400,85),np.float32);head_box(raw,0,[20,10,180,90])
        out=decode_person_output(raw,(160,320),ratio)
        np.testing.assert_allclose(out[0]['bbox_xyxy'],[20,10,180,90],atol=1e-4)

    def test_padding_boxes_disappear_duplicates_NMS_and_chair_winner_is_not_person(self):
        raw=np.zeros((8400,85),np.float32)
        head_box(raw,0,[20,10,180,90],.9);head_box(raw,1,[20,10,180,90],.8)
        head_box(raw,2,[200,20,280,120],.9);raw[2,5+56]=.99
        head_box(raw,3,[20,225,80,300],.95) # Entirely in letterbox padding, not nativeperson.
        out=decode_person_output(raw,(160,320),2.)
        self.assertEqual(len(out),1);self.assertEqual(out[0]['category'],'person')
        self.assertAlmostEqual(out[0]['score'],.9,places=6)

    def test_decode_is_not_in_place_or_stale_and_nonfinite_heads_are_rejected(self):
        raw=np.zeros((8400,85),np.float32);head_box(raw,0,[20,10,180,90]);original=raw.copy()
        self.assertEqual(decode_person_output(raw,(160,320),2.),decode_person_output(raw,(160,320),2.))
        np.testing.assert_array_equal(raw,original)
        self.assertEqual(decode_person_output(np.zeros_like(raw),(160,320),2.),[])
        raw[0,0]=np.nan
        with self.assertRaises(ValueError):decode_person_output(raw,(160,320),2.)

    def test_bad_asset_is_rejected_before_OpenCV_parses_it_and_native_RGB_is_bounded(self):
        with tempfile.TemporaryDirectory() as temporary:
            path=Path(temporary)/'bad.onnx';path.write_bytes(b'authored invalidmodel fixture')
            with patch('research.motion_lab.person_detection_yolox.cv2.dnn.readNet',side_effect=AssertionError('must hash reject first')):
                with self.assertRaisesRegex(ValueError,'asset|SHA'):YoloXPersonDetector(path)
        for value in [np.zeros((15,32,3),np.uint8),np.zeros((32,32,4),np.uint8),np.zeros((32,32,3),np.float32)]:
            with self.assertRaises(ValueError):prepare_rgb(value)
        self.assertEqual(len(MODEL_SHA256),64)

if __name__=='__main__':unittest.main()
