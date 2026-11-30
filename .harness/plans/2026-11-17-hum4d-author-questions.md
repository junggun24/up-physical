# HUM4D 원본 시간·카메라 정보 문의 초안

상태: 로컬 초안만 작성. 발송하지 않았으며 외부 연락 승인은 포함하지 않는다.

Subject: Clarification of HUM4D RGB/MoCap frame mapping and selected-camera calibration

Dear HUM4D authors,

We are checking a small subset of the public HUM4D release before training an RGB-to-3D motion model. We retain the dataset attribution and CC BY 4.0 notice. Could you clarify the following source conventions?

1. **Actual Maya/FBX sampling rate.** In the published export script, the scene is set to 15 fps before FBX import, but a different scene FPS after import appears to generate a warning while the payload still records `fps=15`. What was the effective Maya time unit after import for the two sequences below? Were CSV `15fps_start`, Maya scene frames, and exported `pose` rows sampled at the same rate? A scene time-unit value or original timestamps would resolve whether an exported row represents 1/15, 1/24, 1/30, or 1/60 second.

2. **Exact RGB-to-MoCap correspondence.** For `Single_Jump_MocapSuite_take001_Human01.npz`, metadata gives `frame_start=405, frame_end=600`, with 196 joint rows. The selected color folder for camera `242422304579` contains 415 images, and the NPZ's `imgname` entries refer to its first 196 images. Does the first joint row actually correspond to the first image, or was pre-roll/another camera start offset omitted from that list? Please provide the mapping from Maya/CSV frame number to the PNG timestamp or original RGB index, including its sign, time scale, dropped frames, and any trim. We observed that the original first 64 RGB images are largely a T-pose while the corresponding first 64 provided 3D rows vary.

   For `Single_RunInPlace_Stop_MocapSuite_take001_Human03`, the original PKL has 313 rows for frames 165–477, whereas the NPZ preserves its first 301 rows and drops the final 12. Is that trailing trim intentional? Does it affect the start frame or synchronization?

3. **MoCap world to RGB camera transform.** For cameras `242422304579` and `243122301268`, could you provide the rotation and translation from the exported 3D joint coordinate system to the RGB optical camera? The inspected calibration XMLs include `LeftRight` and `LeftRGB` sensor transforms, which do not identify the MoCap world registration. Please specify the coordinate axes/handedness, matrix direction, row/column-vector convention, translation units, and whether the joints include world translation. We verified numerically that the original PKL translation in Maya cm becomes NPZ translation multiplied by 0.01; this alone does not establish world/camera alignment.

4. **Actual RGB intrinsic calibration and image processing.** Both matching-camera XMLs declare RGB 1280×800, while the public PNGs are 1280×720. Was the image center-cropped, resized, or captured using another RealSense stream profile? Please provide the K matrix and distortion coefficients appropriate to the released 1280×720 images, and indicate whether they were already undistorted. In particular, should `cy` shift by 40 pixels, should `fy` scale by 0.9, or is neither interpretation correct?

5. **Target track and joint convention.** In the RunInPlace camera `243122301268`, several people are visible. Which tracked body/bounding box corresponds to the publisher label `Human03`? We do not want to infer identity from faces or associate a stationary background person with a moving target. Are `joints24` in standard SMPL-24 order and world coordinates, and are their bone lengths the original captured body or a neutral SMPL retarget? Any joint mapping, track ID, or per-frame target box would help.

We attempted an explicitly estimated camera/offset proposal using separate fit and check pixels, but its held-out reprojection error was too large. We have therefore not certified the mapping or retrained on it. A frame correspondence table and the two matching world-to-camera transforms would let us validate the release without fitting away possible label errors.

Thank you for any clarification.

## 첨부 가능한 로컬 근거

- 원본/선택 카메라 검사: `research/data/raw/hum4d/matching-camera-inspection-v1.json`
- 원본 PKL·단위·마지막12행 점검: `research/runs/hum4d-alignment-source-v1/original-pkl-inspection-v1.json`
- 새 픽셀 확인 결과: `research/runs/hum4d-jump-global-validation-v1/report.json`
- 재학습 차단 판정: `research/runs/hum4d-registration-retrain-guard-v1/decision-v2.json`

경로는 현재 로컬 연구 파일을 가리킨다. 초안은 원본 데이터·사용자 파일을 외부로 전송하지 않는다.
