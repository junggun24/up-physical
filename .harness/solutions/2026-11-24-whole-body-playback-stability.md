# “다리 떠는 동작이 많고 몸 전체가 부자연스러움”

**Fact.** The avatar planner previously filtered leg and pelvis rotations only while displaying the hidden lower-body reference. The saved 18 s indoor clip also contains an isolated arm-label exchange at 15.520 s. Inspection of the surrounding source frames showed a continuous raised arm while the tracked elbow and wrist jumped to the opposite side for one frame.

**Intent.** Apply the existing seekable rotation fit to the whole rig, with smaller correction budgets for the pelvis, thighs, shins, and feet. The fit runs before the existing landing solve. Native image observations with little joint motion permit stronger smoothing of shallow, repeated upper-body rotation changes. Repair an isolated arm-label exchange in the display sampler only when both adjacent frames agree on the separated elbow and wrist paths. The repair is marked as estimated and source landmarks, timestamps, coverage, and saved analyses are preserved.

**Evidence.** Reused the same three saved recordings and the host exporter at `.harness/tmp/level-motion-20261119/export-stable.zsh`. At each native timestamp with visible corresponding joints on three consecutive frames, measured the middle output pose's deviation from the interpolated neighboring poses. The table reports the 95th percentile. The position and angle residuals measure playback jitter and cannot establish physical reconstruction error.

| Sample | Ankle position residual, mm | Whole-rig angle residual, degrees |
| --- | ---: | ---: |
| Floor motion | 103.53 → 79.06 | 17.12 → 15.75 |
| Indoor full body | 32.09 → 19.77 | 5.35 → 4.17 |
| Practice | 324.49 → 167.90 | 33.71 → 24.51 |

The indoor hand residual fell from 131.23 mm to 94.51 mm. At 15.520 s the right hand's local residual fell from 822.9 mm to 56.8 mm. Raw frames, timestamps, and held references matched throughout. The practice sample still has observations on 110 of 592 frames, so the result covers only a small part of that clip.

**Procedure.** `StableRigPlannerTest`, `RigRotationTest`, `RotationPlaybackTest`, and `AthleteLandingPlannerTest` cover leg jitter, fast motion, isolated arm exchange, and landing. `HiddenLowerReferenceTest` checks the original retargeted posture on visible full-body clips, exact authored translations, and an angular tolerance of 0.5° for coherent synthetic lower-body movement. `JointDropoutTest` retains the bounded shared lookup requirement for missing limbs.

## 2026-11-25 follow-up — “떨림 더낮춰!”

**Fact.** At 14.080 s in the indoor sample, the right ankle's measured depth went from −11 to −120 to −13 mm over consecutive frames even though image position stayed nearly the same. At 0.433 and 0.467 s in the practice sample, source image and world torso direction both reversed, then returned between the observed 0.400 and 0.500 s poses. The old 90 ms limit excluded those two adjacent 30 fps frames because their enclosing span is 100 ms.

**Intent.** Dampen a knee or ankle depth reversal using the immediate measured brackets and the original image trajectory. Apply the same depth shift to the ankle, heel, and toe so a shoe can still rotate locally. Cap each added shift at 80 mm or 17% of estimated torso length, whichever is smaller. Require compatible torso observations and retain the original 2D and confidence. Extend the existing reversal repair to 105 ms only for two consecutive suspect rows with at most 35 ms between each native timestamp. Genuine visible foot lifts and sustained or sparsely sampled turns stay outside these repairs.

**Evidence.** Equal source timestamps and raw observations in all three comparisons. Relative to the previous stabilization build, ankle residual p95 was 79.06 → 79.07 mm on the floor, 19.77 → 16.78 mm indoors, and 167.90 → 103.25 mm in practice. Whole-rig angular p95 was 15.75 → 15.74°, 4.17 → 3.96°, and 24.51 → 15.31°, respectively. The floor shin's angular p95 rose from 10.51 to 10.88°. The two repaired practice poses remain display estimates, and the practice clip still contains just 110 observed poses out of 592 source timestamps. All 376 units, `check-app.sh`, and `check.sh` passed. Both debug packages built successfully.

**Procedure.** `DisplayStabilityTest` reproduces a stationary shoe's depth spike, a visible foot lift, and a missing neighboring pose. `DisplayPoseSampleTest` checks the inferred bracket at native and interpolated timestamps, the exact raw frames, and rejection at 25 fps or with a missing neighbor. The added visibility and body-path checks keep candidate processing bounded. The lookup optimization was verified by byte-for-byte comparison of all three after exports with the preceding runtime implementation.

**Device check.** The installed debug APK matched the local SHA-256, and the three stored result pointers matched their pre-install hashes. The indoor sample produced usable rig poses at all 600 consecutive 60 Hz queries. That query pass's thread CPU p95 was 8.95 ms versus 5.45 ms on the previously installed build. The private virtual-display viewer started, advanced the playhead, and paused successfully. It averaged 19.7 texture updates/s over a 1.57 s measurement window, so this run did not establish smooth physical-display cadence.
