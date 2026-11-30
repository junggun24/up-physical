# “내 3D 모델 몸떨림이 너무 심함” — bounded display stabilization

**Fact (2026-11-19).** The selected 09:45 “동작” recording is `<local-capture-id>`: 435 timestamps, 420 detected poses, source SHA `<local-source-sha256>`. The derived files were copied read-only and matched device hashes. The media-provider camera reference has a different SHA, so it is visual context rather than the canonical video. No model training, video regeneration, or stored-pose changes were performed.

## Confirmed mechanisms

- The existing predictor fades its weight for deviations larger than 2.5 cm. Around 4.5 s, highly confident world shoulders oscillate by roughly 10–15 cm while their independent image trajectory changes little. The conservative filter passes most of that disturbance.
- At 7.201 s, elbow/wrist confidence crosses the observed threshold into a rest/estimated guide. The actual global rig jumps 163.37° / 167.25° in the left upper arm / forearm.
- A first Cartesian hold-to-guide fade merely moved the snap to 7.235 s: its forearm shortened from 0.131 m to 0.074 m, crossed the guide's minimum length ratio, and was replaced by the rest direction. Preserved failing export: `review/dongjak-after-v1.json`.
- At 3.634 s, image XY and world coordinates both contain an abrupt wrist peak. Its true depth cannot be inferred from this monocular input. Correcting its quieter parent alone worsened the chain; the final predictor protects a reliable abrupt image peak and its ±33.333 ms neighborhood.

## Final behavior / Intent

`ScreenSpaceWindow` evaluates immediate and fixed-PTS ±33.333 ms symmetric predictors. Their combination avoids a two-frame comb blind spot at 60 fps. Torso correction requires its own reliable, in-bounds world/image evidence and compatible torso/scale. Weak or missing arms do not veto independently supported torso correction. Reliable abrupt arm image motion vetoes enhancement around the whole pose; arm-joint enhancement separately requires a quiet, reliable, resolved complete arm chain. The extra coordinate change is capped **after limb fitting**, relative to the exact previous display sampler, by `min(0.03 m, 0.06 × torso length)`. With no supported enhancement the previous sampler is returned exactly.

`TerminalArmFade` applies only to weak joints 13..16 lacking the existing bilateral recovery. It maps recent measured bone directions into the current confident torso frame and fades toward the **current existing guide** over 150 ms. Direction and length interpolate separately; a continuous body-pole-biased spherical midpoint avoids antipodal endpoint collapse. Wrist recovery attaches to the already recovered elbow. Raw confidence is retained and `recoveredJoints` identifies this display inference. Null frames, cuts, weak torso and excessive gaps stop eligibility. At expiry the guide geometry is reached continuously. A later measurement after a long dropout still uses the original measured pose; continuity of that reappearance is **not** claimed.

## Fresh evidence

- RED: `runtime/red.log`, 4 tests / 2 expected assertion failures (moderate jitter and terminal arm inference).
- Further meaningful failures were preserved: physical 30/60 fps mismatch before duplicate filtering was removed; Cartesian fade collapse; real 3.651 s peak-pair regression in `runtime/final-app-check-v2.log`.
- GREEN: `runtime/final-app-check-v3.log`: 306 tests (stream 10, capture 20, motion 61, app 215), 0 failures/errors/skips; debug and androidTest APK builds passed. `runtime/check-app-final.log`: core tests + Kotlin→Go contract validation passed.
- Test-only follow-up: the expiry/return test name was corrected to avoid claiming long-dropout reappearance continuity, and the observed return matrix was asserted equal to the original sampler. All 3 rig tests passed in `runtime/test-name-baseline-return-followup.log`; runtime and both frozen APK hashes remained unchanged.
- Phone verification by root: frozen APK SHA matched after `install -r`; index, both chunks and selected pointer remained identical. Actual GPU before/after exports each produced 220 frames at fixed 30 Hz, both archives passed CRC, and selected 4.5/7.2 s images were inspected. Receipt: `.harness/tmp/motion-jitter-20261119/device-comparison-proof.json`. `dongjak-before-after.mp4` is the actual phone athlete render, left before / right v7 (896×448, 220 frames, 7.333 s); 190 paired PNG files differ. This verifies rendering and data preservation, not interactive frame rate, full-video manual acceptance or physical accuracy.
- Independent actual production-path comparison: `review/independent-comparison-v7.json`, verdict `review/final-independent-review-v7.json`. Same source hashes, timestamps, raw frames, image coordinates and visibility across all four recordings.

| Selected recording metric, degrees per stored frame | Before | After |
|---|---:|---:|
| Global chest p95 / maximum | 8.13 / 20.81 | 5.74 / 15.90 |
| Chest step at 4.509 s | 20.81 | 15.82 |
| Full tail upper-arm / forearm maximum | 163.37 / 167.25 | 46.18 / 52.96 |
| Observed forearm peak pair at 3.634 / 3.651 s | 84.18 / 89.18 | 84.18 / 89.18 |

Synthetic physical 6 Hz noise remaining RMS is 0.654508 at 30 fps and 0.654514 at 60 fps; image-supported alternating 7 mm noise is also covered. Tests preserve constant velocity, a visible 19 cm peak at its original PTS (>18.5 cm), and a rapid smooth visible arm rotation (<0.04 rad directional alteration). An ambiguous **pure-depth** 19 cm peak changes by 2.93 cm (15.4%): this is an explicit limitation, not ground-truth recovery. Random/reverse seeks and one-frame chunks agree; measured worst single-frame-chunk loads were 57 in this regression sequence (recorded in the test XML). Final GLB/rig expiry at ages 149/150/151 ms and the full actual clip tail are covered.

## Limits and review decisions

Lower rotation statistics are a display-jitter proxy, not physical accuracy. The residual tail can still change by ~53° per frame. The observed 3.634 s peak remains. Some sports-control statistics regress: e.g. the existing serve chest flip increases from 81.24° to 85.55°, while its >45° event count stays 7. Do not claim universal improvement or a physically correct depth trajectory. Pole selection and guide conventions remain estimates when roll/bend is unobservable. Root additionally verified actual phone rendering as recorded above. The selected still-image checks do not establish full-video visual acceptance or physical accuracy.

- Hardest decision: protecting real or ambiguous fast image peaks while correcting independently supported torso jitter; missing arms must not disable all body correction.
- Rejected alternative: unrestricted EMA/rotation clamps and broad model training. EMA introduces playback state/lag, clamps erase true movement, and the research model is not integrated into this Android path.
- Remaining uncertainty: true depth behind occlusion, residual guide motion, long-dropout reappearance, and broader sports performance. These require additional observations/device acceptance, not stronger unbounded smoothing.

**Procedure.** Reproduce using the gzip derived fixture in `app/app/src/test/resources/motion/`, the permanent `DisplayStabilityTest` / `DisplayStabilityRigTest`, and the host exporter under `.harness/tmp/motion-jitter-20261119/runtime/`. Frozen APK/source manifest is `runtime/final-v7/manifest.json`. Runtime edits touch one pre-existing file (`PlaybackSampling.kt`) plus two helpers; a reconstructed original matches the frozen original SHA and the exact patch is retained in `runtime/final-v7/PlaybackSampling.patch`.
