# Motion display stability

**Fact (2026-11-19):** Android uses MediaPipe world landmarks. Normal viewing calls `displaySampleAt`; raw inspection, coverage and transfer retain the stored observations. The independent research TCN is not the Android runtime.

**Fact:** `ScreenSpaceWindow` adds bounded, symmetric PTS-based display regularization. It requires independent reliable image support, caps the extra final displacement after limb fitting at min(3 cm, 6% of torso length), protects abrupt reliable image-arm peaks and nearby timestamps, and returns the exact prior sampler when enhancement is unsupported. A reliable torso can be corrected despite weak arms; arm enhancement requires the complete reliable quiet chain.

**Fact:** `TerminalArmFade` labels weak arm joints 13..16 as inferred, preserves their measured confidence, and transitions recent body-frame measured directions into the current guide over 150 ms. It preserves bone length through opposite directions and reaches the current guide continuously at expiry. It does not cross missing people/cuts/weak torsos. Reappearance after a longer dropout retains baseline measured behavior and can still jump.

**Intent:** This regularizes an ambiguous monocular estimate. Smooth image XY cannot establish depth truth. Pure-depth peaks can be altered within the explicit bound; sports-control regressions and residual guide motion remain possible. Do not describe lower jerk/rotation alone as greater physical accuracy.

**Procedure:** Use `DisplayStabilityTest`, `DisplayStabilityRigTest` and `.harness/runners/check-app.sh`, then the full app test/APK gate. The selected “동작” fixture and source identity are documented in `app/app/src/test/resources/motion/README.md`. Diagnosis, rejected alternatives, RED/GREEN evidence and measured limitations are in [the solution](../solutions/2026-11-19-motion-display-jitter.md).

**Fact (phone verification):** Root installed the frozen v7 APK with matching SHA and unchanged selected recording hashes/pointer. Actual GPU exports before and after each contain 220 frames at fixed 30 Hz; selected 4.5/7.2 s images and paired comparison were checked (`.harness/tmp/motion-jitter-20261119/device-comparison-proof.json`). Interactive frame rate, complete manual visual review and physical accuracy were not established.
