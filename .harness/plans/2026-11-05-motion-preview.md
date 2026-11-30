# Phone video to basic 3D avatar

승인: supervisor / 2026-11-05; user selected basic avatar playback first.

## Outcome and checkpoints

- [x] Inspect source/instructions and official MediaPipe Android docs; preserve existing uncommitted
  video-collection work on `codex/video-capture-foundation`.
- [x] Agree first scope: one person, short clip, estimated hip-relative 3D avatar + source comparison.
- [x] Core-motion contract/tests and real procedural 3D geometry viewer with orbit/playback/scrubbing.
- [x] Android source decode + local MediaPipe world-landmark extraction, original/model hash provenance,
  atomic derived cache, cancellation, missing/multiple-person handling, source-video comparison.
- [x] Phone recording quality choice with supported fallback; do not pretend native4K120 is configured.
- [x] Independent review of coordinate/timing/data integrity, CPU/resource lifecycle and source retention.
- [x] Fresh narrow app tests/APK build, required repository Go gate, final diff and documentation.

## Decisions

- Use local MediaPipe world landmarks and an explicit estimated hip-relative model for a useful first
  prototype. Reject treating image z as calibrated depth, generic demo animation, and stub coaching scores.
- Use a procedural mannequin without identity/appearance assets or ambiguous third-party model licenses.
- Keep source bytes and capture schema stable; save motion as separately versioned derived data.
- Reject initial four-player/multiview reconstruction: it needs association/calibration/clock mapping
  beyond this accepted first1-person viewer. Maintain generic exercise labels in collection.

## Risks / evidence required

No physical-device runtime evidence yet. Camera quality/performance, decoding diverse Samsung
clips, MediaPipe native support and GL lifecycle must be separately validated. Unit tests/builds
must not be described as successful real-person reconstruction. Actual test results go here at closeout.

## Observed final evidence · 2026-11-05

| Command/check | Result |
| --- | --- |
| `:core-motion:test` before implementation | Exit1, expected unresolved contract/math types; compile RED, not assertion execution |
| `:core-motion:test` after implementation/review | Exit0, contract, missing timeline and geometry tests |
| `.harness/runners/check.sh` with writable GOCACHE | Exit0, Go build/vet/tests/fixtures; live integration env not enabled |
| `.harness/runners/check-app.sh` under JBR21/SDK | Exit0, all3 JVM core modules plus Kotlin→Go skeleton contract |
| `:app:testDebugUnitTest :app:assembleDebug` final after UI/converter fixes | Exit0, BUILD SUCCESSFUL4s; APK generated |
| `git diff --check` | Exit0 |
| Independent static review | PASS, no remaining blocker in new preview scope |
| `adb get-state` | No devices/emulators found; no runtime camera/model/GL verification |

An initial Android integration compile failed on generated `captureQuality` setter/public method
signature collision. Renaming the action to `selectCaptureQuality` fixed the compiler error.
Review also fixed camera quality-switch preview identity, invalid MediaPlayer states, bounded
cache parsing, rounded60FPS PTS cadence and cleanup preserving the original failure.

Bundled fullv1 model SHA-256 independently checked:
`5134a3aad27a58b93da0088d431f366da362b44e3ccfbe3462b3827a839011b1`.
Google Maven runtime pinned to1.2.2; source/model/license notices bundled in assets.

No private video was processed/uploaded in verification, no successful real-person reconstruction
was observed, and no live migration/deployment/commit/push occurred. The first runtime experiment
remains a short single-person8bitSDR clip on the user's Galaxy S25 Ultra.
