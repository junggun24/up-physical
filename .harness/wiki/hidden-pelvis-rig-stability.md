# Hidden pelvis reference and rig stability

## Fact

`ViewerPose` passes a source-time hidden-lower reference weight to AvatarGeometry. A bounded32-query globalPTS profile (deduplicated,≥24 torso witnesses) detects an upright-image clip with unobserved lower body. Local±150ms continuous strong-leg and horizontal/inverted-image evidence fades the prior out, including existing allowed display bridges. Existing length calibration is unchanged. This is a display convention, not recovered gravity. Measured Chest global lean and original hip center remain; hidden pelvis up projects stage+Y perpendicular to measured hip lateral. Strong/fullbody/insufficient clips retain the original convention.

`StableRigPlanner` prepares globalSO(3) rotations on IO at a fixed60Hz source grid; raw128/filtered96/result96 caches bound memory and do not affect seek results. Existing native recorded-step ambiguity is preserved before/after densification (max32 safety states), so30Hzπ is not disguised by interpolation. Correction fades out at ambiguousπ, and temporal log unwrapping preserves cumulative turns. Numeric confidence, isolated-repair and coherent-motion strengths reach final interpolation; booleans only tag provenance. Observed fullbody/weight0 lower matrices remain exact; hidden/inferred pelvis/basic legs may be stabilized. Authored offsets/root translation stay unchanged apart from float rounding.

Only existing validated bridges enter the same display path. Observation/fitting confidence remains0 and raw null/visibility/coverage stay unchanged; separate display-window and motion-protection support use the minimum endpoint visibility already carried by the bridge. No new gap/cut/person inference. Held frames prepare the same referenced timestamp rig. Shared stable base→existing landing→racket is used by viewer, landing planner and comparison renderer. Corrective morph weights follow final rotations. Paused status discloses “보정 재생”.

## Verification / Procedure

Run `.harness/runners/check-app.sh`, all app unit tests and both APK builds; root owns Go/ADB for this task. Preserve deterministic RED and final logs under `.harness/tmp/level-motion-20261119/`. Use `export-stable.zsh recording output baseline|A-only|B-only|combined`, which exports the actual shared stable→landing path; the older direct-retarget exporter bypasses B and cannot verify this feature.

Required invariants: raw/PTS/visibility/coverage immutable; source layout/profile and random/reverse seek determinism; strong lower/root/authored translations exact; clean30° lean, squat/jump/inversion and80° fastpeak amplitude/timing preserved; q/-q/π and continuous threshold counterexamples; permitted bridge neighborhoods; landing sole/racket final-base agreement. Keep genuine isolated-impulse damage explicitly measured. Phone timing separates cold, sequential30/60Hz, cached and seek distributions; none is interactiveFPS. GPU comparisons use the same camera/PTS and actual presentation fences, including initial-frame drain.

Candidate3 host evidence: actual435PTS raw/sample identical; Hips tilt median18.87→6.07°, Chest step p955.74→3.53°, leftforearm max89.18→27.34°, Head midpoint-residual p9535.90→5.01mm. Physical truth is unknown. Genuine isolated impulses10°→5.606° and90°→9°; tested35° stays35°; ambiguous180° snaps remain; actual4.610s local Head residual worsens. Aggregate continuity is not universal accuracy. Scoped device capture/integrity/IO-timing/independent visual acceptance PASS; foreground interactive play and pause passed in the follow-up check. Interactive FPS remains unmeasured. See [solution](../solutions/2026-11-19-hidden-pelvis-and-rig-stability.md) and [plan](../plans/2026-11-19-level-motion.md).

## Intent / Limits

Never substitute camera rotation, per-frame upright forcing, floor-following, foot clamps, hidden frames or increased confidence for fixing visible motion. Media must remain saved files/panel links; no inline rendering for this task. No training, upload, dependency addition or source regeneration was needed.

## Device CPU / lookup evidence

Root installed the frozen main/test APKs successfully. `device-rig-timing.json` and `device-rig-timing.log` report **no empty rigs** for220 sequential30Hz and440 sequential60Hz queries on the selected actual clip. This is IO-thread preparation/lookup timing, not interactive FPS or physical accuracy.

| Query | p50 wall ms | p95 wall ms | max wall ms |
| --- | ---: | ---: | ---: |
| Sequential30Hz full lookup |11.873229|19.446562|59.100469|
| Sequential60Hz full lookup |6.080208|7.762656|20.173906|
| Exact cached result |0.000417|0.001198|0.001406|
| Random seek full lookup |39.396146|52.604791|53.432031|

Cold first lookup807.295885ms (thread CPU797.509623ms) remains a real initialization/buffering cost. Sequential30/60Hz CPU p95 are19.325417/7.076407ms. Max new raw evaluations per30Hz query18, max fixed-window lookups36; total raw2028/filtered819/window14574/native15223, final caches128/96/96. Native-step safety queries are included. These are ordered benchmark phases, not independent cold runs or a screen frame-rate measurement. Synchronized after220 GPU render completed (219 image changes; `device-after-synchronized.log`). Wireless archive transfer interrupted; that partial was not accepted. Resumed archive was subsequently verified against remote SHA and CRC. Final device/source and scoped visual acceptance are recorded below.

## Final device and independent acceptance / Fact

**Scoped PASS.** Root installed main/test APKs and verified installed main SHA `2df7b6678571b7b2ccf351f4cbfc3d18993beb67d105d67c0006cec0af64864b`. `device-final-integrity.json` confirms selected pointer bytes and index+two chunk hashes unchanged; raw video was not written. `root-final-freeze-audit.json` and independent freeze receipts verify production/test/APK hashes still match the frozen candidate, with unrelated dirty UI preserved.

Before/after each rendered220 source-clock frames at30Hz with the same comparison camera and two actual presentation handshakes per pose. After archive46,361,993bytes, remote/local SHA `b90cb29ac5ba1e876aaf91dd62f452e7e1338517c718f33e33a58e2542605cee`, CRC PASS (`after-render-proof.json`); interrupted partial transfer evidence was retained and replaced only by the verified resumed archive. Both MP4s decode220 frames with equal metadata. This fixed export clock is not an interactiveFPS measurement.

Independent QA reported no visible P1 in19 matched pairs spanning0/2s,3.60–3.70s,4.467–4.667s and7.133–7.30s: whole-body tipping reduced while torso bend remains, wrist/arm transitions look more continuous. Body presence was checked in all220 controlled ROIs. This is selected-frame review plus numerical/full-frame presence checks, not full-video manual inspection or ground truth. Low-confidence4.5s arm-behind-torso behavior and neutral returns remain. The10°/90° genuine impulse damage and4.610s local Head-residual increase above remain explicit limits.

**Foreground interactive playback: PASS.** After the user made the phone available, the installed app opened the 7.3-second `동작` analysis from Recent analyses. The 3D view showed the correction notice. The counter advanced during playback, then held at 2.1 seconds after pausing. The avatar viewport changed between the sampled frames. The viewer also displayed a racket-data read error. This check covers the 3D playback controls and two viewport samples. Interactive frame rate and full-video visual behavior remain unmeasured. Evidence: `device-foreground-playback.json`.

Media is saved only: `.harness/tmp/level-motion-20261119/panel/index.html`, `panel/before.mp4`, `panel/after.mp4`; `panel-http-media-proof.json` records file serving/media checks. No media was emitted inline. Final receipt: `.harness/tmp/level-motion-20261119/review/final-visual-report.json`; aggregate scope/evidence: `final-verification.json`. The comparison panel opening request was queued; actual panel opening was not observed and is not claimed.
