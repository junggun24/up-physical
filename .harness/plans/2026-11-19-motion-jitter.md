# Motion jitter: display stabilization of the selected 09:45 recording

Fact: selected recording `<local-capture-id>`, source SHA256 `<local-source-sha256>`, 435 stored timestamps / 420 detections. The verified derived artifacts reproduce torso oscillation around 4.5 s, a measured left-wrist transient at 3.634 s, and an observed-to-guide arm transition at 7.201 s. The camera reference depicts a person standing behind a cake; its file SHA differs from the capture manifest and is only visual context, not canonical source evidence.

Intent: stabilize the existing display path, preserving all raw measurements, export, confidence and timestamps. Training the separate unintegrated research model cannot change this Android path.

승인(기술): eng-review CONDITIONAL 2026-11-19 (root supervisor and independent QA).

1. Freeze source hashes and baseline exports. RED tests from the exact derived recording and counterexamples before edits.
2. Add a stateless screen-assisted predictor at fixed PTS +/-33.333 ms for display only. Reliable, in-bounds image evidence and compatible torso required. Smooth image XY is evidence of inconsistency, not ground-truth depth. Bound each correction by min(3 cm, 6% of torso length). Preserve existing conservative filter without that evidence. No new dependencies.
3. Add arm-only (13..16) terminal dropout display fallback. Map recent measured joints in the current confident body frame and smoothly fade to the exact existing current guide endpoint over 150 ms. Preserve confidence and label recovered joints. No crossing missing frames/cuts; no unbounded hold; expiry must equal current guide geometry.
4. GREEN targeted tests: measured transient, moderate jitter, fast visible swing/peak/constant velocity, pure-depth ambiguity and bound, 30/60 fps physical timing, weak/missing evidence, arm-chain cases, expiry 149/150/151 ms, reverse/random seeks and chunk boundaries/bounded work.
5. Export the identical selected recording and control clips with fresh compiled classes. Compare matched-PTS global bone rotations, residual metrics, raw/image/visibility identity and provenance/coverage. A lower rotation metric alone is not accuracy evidence. Inspect full tail to detect relocated snaps.
6. Run check-app, all app unit tests, APK and androidTest APK compilation. Root runs Go check and coordinates device installation/QA. No commit/push or unrelated changes.

Rejected alternatives: global EMA/rotation-speed clamp introduces playback history and lag; unrestricted strong smoothing erases real peaks; generic torso shoulder-swap repair does not match the selected clip and can suppress real turns. A genuine depth-only motion with smooth image XY remains ambiguous; measure and report bounded alteration explicitly.

Rollback: remove the two display-only helpers and their call sites; stored recording contract never changes.

## Final implementation and review (2026-11-19)

The first Cartesian guide fade was rejected after the real tail reproduced a delayed 158° snap. Direction/length interpolation with a continuous body-pole midpoint fixed that length-collapse cause without relaxing the existing guide sanity thresholds. The first fully quiet-arm gate was also rejected because it disabled torso improvement whenever arms were weak; torso evidence and arm-chain evidence are now separate. A reliable abrupt arm peak protects its nearby PTS in both predictors, preserving the original 3.634/3.651 s pair exactly. No timestamp-specific production condition was added.

Final bounded host QA: 306 tests and both APK builds passed; check-app contract gate passed. The selected chest p95 is 8.13→5.74°, tail upper/forearm maxima 163.37/167.25→46.18/52.96°. Residual tail motion, ambiguous original peaks, long-dropout return jumps and some sports-control regressions remain. See the solution for complete evidence and limits. Root separately owns phone installation/render acceptance. No commit or push performed.

Root phone gate passed: installed v7 APK SHA matched, index/both chunks/pointer were unchanged; actual before/after GPU exports each produced 220 frames at fixed 30 Hz with valid archives. Selected 4.5/7.2 s images were inspected and the paired comparison was produced. Evidence: `.harness/tmp/motion-jitter-20261119/device-comparison-proof.json`. This is export/render verification, not an interactive frame-rate or full-video ground-truth test.
