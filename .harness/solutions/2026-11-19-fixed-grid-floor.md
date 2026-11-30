# “바닥에 가상의 격자모양” — fixed virtual reference without foot clamping

**Fact (2026-11-19).** The user requested a grid under the 3D model and explicitly allowed feet to leave it. The grid is renderer-only; no pose, rig, root, landing, stored landmarks or v7 jitter correction is changed.

**Intent.** Use a fixed authored-rig display convention at **Y=-0.945 m**: approximately 2 mm below the athlete bind mesh minimum Y=-0.942997932 m. The former legacy studio patch at -1.12 m would leave the neutral athlete about 17.7 cm above the reference. This is not an estimate of the camera's floor or physical contact.

## Implementation

`FloorGrid` builds 25 cm minor / 1 m major world-space lines over a 6 m square. The mesh contains thin quads only, with no opaque plate, skin, animation or pose/time input. Its small generated glTF uses the existing AssetLoader and an unlit blended material; no asset download, texture or new dependency is required. Filament explicitly enables depth testing and disables depth writing. Its independent grid entity remains when the body is missing and is removed/destroyed with the scene.

The legacy renderer reuses the same vertices through `Form.STAGE`, blending the lines while depth writing is disabled, then restores opacity and depth writing for the body. Both views therefore use the same world reference and existing camera orbit/zoom; the grid is never translated under a foot. No ground IK or lowest-foot fitting is added.

## Evidence and verification

- Frozen source contents and hashes precede edits: `.harness/tmp/grid-floor-20261119/baseline/`.
- RED `red.log`: both new geometry assertions fail on the original radial stage (height and line-only topology).
- GREEN: 309 tests (10 stream + 20 capture + 61 motion + 218 app), no failures/errors/skips; both APK builds passed in `full-app-v1.log` / `full-app-v2.log`. The final bounded instrument fixture APK build is `device-fixture-final-build.log`. The official `check-app-final.log` passes Kotlin→Go contract validation too.
- A Kotlin build did **not** catch a missing GLES `uOpacity` declaration during implementation. Source review found it; the declaration was corrected and the actual-device fixture now compiles/draws the production GLES renderer and checks `glGetError`. Do not describe Kotlin compilation as GPU verification.
- Independent host QA: `review/independent-host-review.json` confirms the **entire production export at all 435 selected recording PTS is bitwise equal to v7**. Synthetic standing, raised-left-foot and lifted-root exports are also identical before/after. Left foot node rise remains 0.224368 m, right foot change remains 0; root and both feet retain +0.25 m translation. These are labeled synthetic rig-node checks, not actual video jump height or measured sole contact.
- Frozen APK/source/patch evidence: `final-grid-v1/`. Current UI preservation was separately verified across a fresh build: all 114 main Kotlin/XML/resource hashes were unchanged before/after, both APK hashes stayed identical, and Gradle found all 76 packaging tasks up to date. Receipt: `final-grid-v2-current-ui/manifest.json`; no UI source was edited.

## Bounded device procedure

Root alone owns ADB. Invoke the existing instrumentation runner with `-e gridFloorCapture <local-capture-id>`. The initial fixture wrote `cache/grid-floor-fixture.zip`; the corrected capture-proof fixture writes `cache/grid-floor-fixture-v2.zip`: selected actual 4.5 s pose; labeled synthetic standing, raised foot and +0.25 m root lift; high/low orbits; grid without a body; zoom out / default reset; close/reopen; and actual legacy GLES draw (11 PNGs plus `evidence.csv`). It asserts unchanged grid transform/height, actual depth flags and entity count across Filament states, raised-foot/root-lift clearance preservation, and cleared scene state after close.

The first phone inspection found a real verification failure: `reopened-standing.png` showed the grid without the requested body, although pose-derived CSV values described standing. A first texture update can acknowledge an already submitted initial empty frame, so it did not prove the requested pose had been presented. The first archive remains preserved. The instrumentation-only follow-up drains startup presentation, requests two actual presentation handshakes and asserts controlled body-foreground pixels (>1000 for body cases, <50 for the intentional grid-only case) in the captured PNG. It introduces no fixed sleep, substitute pose or production change. Test APK build: `device-capture-handshake-v2-build.log`; frozen follow-up: `final-grid-v3-capture-proof/`. This presence check is specific to these controlled views and is not segmentation or motion ground truth.

**Final phone gate PASS (corrected v2 evidence).** `device-grid-render-v2.log` reports 11 PNGs and actual legacy shader/draw success. Independent review directly inspected every PNG and CSV (`review/final-independent-review.json`): reopened standing has 10,637 controlled body pixels, matching standing, while the intentional empty-body image has 0. Grid height/root transform and depth flags remain fixed through actual 4.5 s, raised foot, root lift, orbits, zoom/reset, missing body and close/reopen. Device synthetic left-sole clearance increases by 0.2060845 m and root lift remains +0.25 m; this sole metric is distinct from the host foot-node origin delta above.

Root also cold-opened the actual app and reviewed the model/grid (`device-app-viewer.png`; user crop `grid-floor-applied.png`). The final archive passes CRC and has SHA `da559da0e39113482ea35204b114012c17d21ed49c2349adf44716d5afdf054f7`. `device-final-integrity.json` confirms both selected recording chunks, index and pointer unchanged and the installed main APK matching frozen SHA `3591360fbe7bc3504daa268b33849df6cc79841cd13d12462616fe9204480a3d`. After the interrupted backup/reconnection root found this exact main APK already present; root did **not** install the main APK, and installed/executed the test APKs only. Fine lines can alias into dots at distant/low-angle views (nonblocking); this is bounded actual GPU/visual verification, not an interactive frame-rate, real ground/contact or jump-height accuracy claim.

## Decisions and limits

- Hardest decision: choose a stable visual floor close to the authored neutral sole without introducing any contact inference or frame-dependent motion change.
- Rejected alternatives: foot-clamping/IK violates the request; following each frame's lowest foot makes the reference move; a screen overlay loses perspective/occlusion; an opaque plate can hide below-plane observations.
- Most uncertain: the actual video floor and true jump height, because the current representation is hip-relative. The fixed grid may intersect noisy below-plane poses; it never corrects or hides those measurements by modifying joints. Camera/pose depth and grid contrast require actual GPU inspection. If the authored athlete geometry changes, review the fixed convention against its new neutral sole.
