# Hidden lower-body reference and source-time rig stabilization

User problem: the person/floor look tilted and the model still trembles. Save output media to files; never emit inline images/video. No training, network/data upload, commits, foot clamp, floor following or automatic whole-body leveling.

## Fact: confirmed cause and frozen baseline

Exact 09:45 recording `<local-capture-id>`: 435 stored PTS, 420 observations. `baseline/manifest.json` preserves 28 runtime source contents/hashes and `baseline/ui-source.json` all 114 main Kotlin/XML/resource hashes. Baseline main APK is `3591360f…` and root obtained synchronized 220-frame/30 Hz GPU output with a presentation-fence-only compatible test APK.

The original pelvis frame copies hip→shoulder up into Hips as well as Chest. Hips/Chest up agree to ~0.0000064°. World torso pitch median18.18°/p9550.41° is distinct from aspect-corrected image roll median1.87°. Almost all lower joints lack reliable evidence; no reliable foot/ground observation exists. Thus observed spine depth lean also tips the inferred pelvis/neutral legs. Constant camera pitch and genuine constant lean cannot be distinguished, so automatic whole-clip median rotation was rejected.

## Intent: accepted implementation

A. `LowerBodyReference` uses at most32 uniform **global source-PTS** queries, timestamp deduplication and at least24 distinct upright torso witnesses. Existing bone-length calibration is untouched. Reliable sampled lower-body evidence disables this clip convention; insufficient/full-body/horizontal/inverted clips retain the original convention. A local ±150 ms continuous envelope also protects unsampled strong lower witnesses and clear image horizontal/inversion evidence. Already permitted whole-pose bridges contribute their existing displayed frame to this envelope; no new bridge/cut/held inference is created. Sampling can miss a brief event, so the local veto is necessary and the profile is a display assumption, not gravity estimation.

The hidden pelvis projects fixed stage +Y perpendicular to measured hip lateral, retaining lateral roll/yaw. Keep the exact original hip midpoint via `center=hip+up*length/2`. Global measured Chest direction remains unchanged in A-only. This articulates the waist rather than copying spine pitch into unobserved legs. Grid Y=-.945 remains unchanged.

B. `StableRigPlanner` fits global SO(3) rotations on a fixed60 Hz source-time grid and reconstructs local matrices against the filtered parent. Authored local translations/lengths and root translation are preserved (float roundoff≤7.1nm in actual export). Upper bones are eligible; Hips/inferred neutral legs are eligible only for the hidden-lower convention. Observed full-body / lowerWeight0 Hips and legs remain exact. Root explicitly approved this hidden-lower extension; it is not an upper-only algorithm.

Reliable rotation observations: quadratic local log fit ±85ms, sigma40ms. Smooth unreliability expands to ±150ms/sigma80ms and a linear fit. Normal correction budget8°, unreliable90°, isolated-repair150°, blend.9. Repair entry rises45→65° and neighbor agreement fades25→65°. Fast protection is continuous in angular path20→40°, reversals1→1.5 and motion support. Classification booleans only tag metadata; numeric strengths/budgets flow through final sampleAt interpolation/caps.

Shortest-arc correction fades out145→175° for ambiguous adjacent steps. Preserve native recorded-step safety **before resampling** and separately in planner windows; native180° cannot become apparently safe90+90° after30→60Hz interpolation. Temporal log unwrapping preserves continuous cumulative turns beyond180°. Exactπ q/-q canonicalization is deterministic. Genuine ambiguous180° single-frame snaps can remain unchanged.

Existing validated display bridges enter the same display-rotation path. Their fitting/observation confidence remains0, source null/visibility/coverage remain unchanged, and inferred metadata remains true. Separate regularization and coherent-motion support use the minimum endpoint visibility already carried by the allowed bridge. Held references prepare the same rig at referenceUs; landing/racket stay disabled for held references.

One shared pre-landing base feeds normal viewer, landing planner and GPU comparison; existing landing follows, racket derives from final transforms. Morph weights are recomputed from final filtered arm/chest rotations. Pause copy says “보정 재생”; no implementation thresholds are exposed in product UI.

## Cost and deterministic execution

No per-draw EMA, no fitting on GL/main callbacks. Prepare on IO; bounded raw128/filtered96/result96 LRUs. At most19 fixed-grid states plus32 native-step safety states per window; overflow conservatively disables correction. Statistics report raw evaluations/window/native lookups. Reverse-seek/cache-eviction tests require exact same matrices/morphs. Device benchmark separately measures cold, sequential30/60Hz, cached-result and random-seek lookup p50/p95/max; this is not interactive FPS.

## RED → GREEN / review

Preserved logs under `.harness/tmp/level-motion-20261119/`: hidden-pelvis, storage-layout, witness-null, mixed inversion, SO3 first REDs; expanded physical6Hz failure; actual tail failure; native30Hz nearπ RED. Independent first-failure probes preserve exactπ,60° repair,35° neighbor,20° path and native30Hzπ discontinuities. Fixes retain the original gates.

Final host acceptance: `full-gates-candidate3.log` (all3 core suites, all app unit tests, both APKs); `green-native-pi-bridge-check.log`; `planner-native-pi-check.log`; `reverse-seek-final-check.log`. Official `check-app-final.log` passed; final `all-app-tests-final.log` includes233 app tests, alongside10/20/65 core tests (328 total, zero failures/errors/skips). Root owns the Go gate. `final-source-manifest.json` and `final-source.patch` separate our10 production files (7modified+3new) from dirty user UI;21 other frozen runtime files remain exact, unrelated main files remain exact.

Independent4-mode actual export (`baseline`, `A-only`, `B-only`, `combined`) uses the same production stable→landing path. Candidate3: Hips tilt median18.87→6.07°; Chest step p95/max5.74/15.90→3.53/8.78°; leftforearm25.80/89.18→17.33/27.34°; tail upper/fore46.18/52.96→15.69/27.34°; Head midpoint-residual p9535.90→5.01mm. These are rendering continuity proxies, not physical accuracy. All435 raw/PTS/sample/visibility fields match frozen baseline exactly. A-only Chest global orientation is preserved; B-only leaves original pelvis tilt.

Clean constant/dynamic30° lean, coherent80° fast peak30/60Hz (≤3% amplitude,≤one60Hz tick timing), smaller35° depth impulse, fullbody squat/plank/inversion/yaw/rootlift and observed lower exactness are gates. Independent one-frame impulse probes:10°→5.606°,35°→35°,90°→9° (81° damage),180°→180°. These are explicit display-estimation tradeoffs; small true impulses can also be attenuated. Nearπ single-frame input stays unchanged. Actual miss neighborhoods are separately reviewed: former B-off pop fixed, but4.610s Head residual .342→10.50mm remains; do not claim every frame improves. Controls can retain/worsen some maximum angles.

## Status

Scoped host/device acceptance PASS. Implementation/APKs remain frozen. Root verified installed hash and original index/chunks/pointer integrity, synchronized220-frame GPU capture, IO lookup timing and final source audit. Independent QA accepted19 matched visual pairs and checked body presence in all220 frame ROIs. Foreground interactive app playback and pause passed in the follow-up device check. Interactive FPS and physical accuracy remain unmeasured. Solution/wiki and three review answers are recorded; no commit/push.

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
