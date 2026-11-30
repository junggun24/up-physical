# Single-phone floor pose and actual-time correction

## Fact

The reported 15.2 s indoor clip shows a person lying down while the baseline often reconstructs the torso upright. The calibrated provisional comparison retains RGB-derived 3D landmarks and uses image depth for low-torso orientation. It cut depth and angle error but increased speed error on additional floor clips.

`single_phone_floor.py` adds a Gaussian correction filter with a fixed 120 ms half-window and a 72 ms standard deviation. It smooths the difference between the baseline and the RGB-derived pose using supplied timestamps. It retains the baseline motion component and cuts at detection gaps and tracker resets. A separate low-pose evidence blend was tested and dropped from the candidate selection because it increased speed error.

## Evidence

Four nonoverlapping floor clips contain 253 activity-5 frames across TS2, TS4 and TS5 in two camera setups. There are 73 official evaluation frames among them. Two other people contribute 132 control frames. This suite is separate from the 380-frame TS4 reproduction and the three TS2 clips examined during the provisional comparison. TS4 appears in both suites with different clips. Indoor video is 25 fps and the TS5 outdoor video is 60 fps. The test runner uses elapsed time from the source cadence.

| Floor clips, pooled | Torso angle MAE | Depth MAE | PCK150 | Speed MAE | Pelvis height MAE |
|---|---:|---:|---:|---:|---:|
| Single-view research baseline | 17.41° | 177.49 mm | 29.05% | 0.414 m/s | 215.96 mm |
| Previous calibrated correction | 10.68° | 144.29 mm | 31.82% | 0.487 m/s | 129.76 mm |
| Actual-time correction, measured vertical | 10.45° | 141.91 mm | 31.93% | 0.344 m/s | 123.82 mm |
| Actual-time correction, image vertical | 10.53° | 140.26 mm | 33.23% | 0.354 m/s | 129.73 mm |

The image-vertical candidate improved PCK150 and speed on three of four clips. TS4-1360-1440 fell from 32.10% to 25.22% and speed MAE rose from 0.278 to 0.296 m/s. TS5 rose from 27.86% to 48.86%. On the 15.2 s reproduction, the measured-vertical candidate lowered speed MAE from 0.266 to 0.227 m/s, retained the existing 366/380 detections, and recorded 47.16% PCK150 versus 31.67% for the original baseline.

New cached poses come from one RGB clip at a time and without labelled landmark input. Native labels supply the scored joints, activity grouping, matched coverage and metric references. For absolute pelvis height, the evaluator projects the fitted pelvis translation onto the floor normal using the dataset camera height and its nominal world floor at Y=0. Translation fits the visible 2D rays to metric-size relative landmarks and uses the benchmark intrinsics. Every absolute-height entry in the table depends on that reference plane and camera height, including the method that uses approximate image vertical for torso correction. Ground contact timing and absolute height on arbitrary phone videos remain open. Pose models and precision on actual handheld capture need verification before promotion to Android.

## Reproduction

Use the motion-lab environment from the repository root. The local benchmark scripts and caches live under the ignored `research/runs/single-phone-floor-2026-11-23/` directory.

```sh
export PYTHONPATH=".:research/runs/mpi-precision-work-2026-11-23/deps:research/runs/mpi-clock-occlusion-work-2026-11-23:research/runs/mpi-floor-recovery-work-2026-11-23:research/runs/mpi-joint-gate-work-2026-11-23:research/runs/floor-detection-work-2026-11-23:research/runs/floor-detection-work-2026-11-23/prone-review"
export MPLCONFIGDIR="$PWD/research/data/matplotlib-cache"
.venv-motion/bin/python research/runs/single-phone-floor-2026-11-23/cache_rgb_depth.py external-motion-test:TS2:1070:1130 external-motion-test:TS4:1190:1250 fresh-floor-test:TS5:260:319 external-motion-test:TS1:5300:5370 external-motion-test:TS3:2550:2610 fresh-floor-test:TS4:1360:1440
.venv-motion/bin/python research/runs/single-phone-floor-2026-11-23/verify_single_rgb.py
bash .harness/runners/check-motion-lab.sh
```

The receipt includes per-clip scores and input hashes. The motion-lab runner passed 367 tests, including seven tests for the floor candidates and translation fit.
