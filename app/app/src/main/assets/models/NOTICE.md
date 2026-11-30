# Google MediaPipe Pose Landmarker Full

Original model: Google / MediaPipe (BlazePose GHUM 3D), full float16 task bundle, version 1.
The downloaded model bytes are unmodified. This app performs local CPU inference and does not
send source video to an inference server.

- Pinned source: https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_full/float16/1/pose_landmarker_full.task
- SHA-256: `5134a3aad27a58b93da0088d431f366da362b44e3ccfbe3462b3827a839011b1`
- Runtime dependency: `com.google.mediapipe:tasks-vision:1.2.2` (Google Maven), no `latest.release`.
- Model license: Apache License 2.0, as confirmed by the MediaPipe maintainer for this exact
  bundle: https://github.com/google-ai-edge/mediapipe/issues/6306
  (see the June 10, 2026 response by schmidt-sebastian).
- License text: sibling `LICENSE`, retrieved from https://raw.githubusercontent.com/google-ai-edge/mediapipe/master/LICENSE
- Model card: https://storage.googleapis.com/mediapipe-assets/Model%20Card%20BlazePose%20GHUM%203D.pdf
- Official task documentation: https://ai.google.dev/edge/mediapipe/solutions/vision/pose_landmarker

The result is a hip-relative monocular estimate, not calibrated metric depth, global travel,
equipment tracking, or a diagnostic score. Initial UI accepts short single-person SDR videos;
multiple detected people, HDR/10-bit decode, missing poses and unsupported codecs are handled
explicitly. This app's YUV/PTS preprocessing identity is recorded in each derived asset's model ID.

## Google MediaPipe Pose Landmarker Heavy

Selected-person wrist recovery also uses Google's unmodified Heavy float16 v1
bundle when the primary and focused Full observations still leave a wrist weak.
Google lists Lite, Full, and Heavy on page 1 of the BlazePose GHUM 3D model
card and specifies Apache License 2.0 on page 2. License text: sibling `LICENSE`.

- Pinned source: https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_heavy/float16/1/pose_landmarker_heavy.task
- SHA-256: `64437af838a65d18e5ba7a0d39b465540069bc8aae8308de3e318aad31fcbc7b`
- Model card: https://storage.googleapis.com/mediapipe-assets/Model%20Card%20BlazePose%20GHUM%203D.pdf

## Google EfficientDet-Lite0

Tennis equipment detection uses Google's unmodified EfficientDet-Lite0 int8 v1 model trained on COCO.
It runs on the phone using the existing MediaPipe Tasks runtime. TensorFlow publishes the Lite0 int8
model under Apache License 2.0 (see the sibling LICENSE).

- Upstream model card and license: https://www.kaggle.com/models/tensorflow/efficientdet/tfLite/lite0-int8/1
- MediaPipe distribution: https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite
- SHA-256: `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb`
