# Focused capture interface
승인: supervisor / 2026-11-05 (concrete scope approved in delegation before implementation)

## Goal / done
Replace the long mixed capture/debug screen with polished add/library/settings destinations.
Keep source/derived data contracts intact; make video addition and basic3D playback prominent.

## Investigation / design
Current screen interleaves required metadata, camera, session UUID, backend/token and every
video action. Use a native Compose Scaffold, offwhite/deep-teal light palette and matched dark
palette, generous spacing and native Canvas icons without new dependencies. Library is home;
import is the default source mode and does not start a camera. Required fields stay visible,
session details collapse, technical metadata and secondary actions move behind more menus.
Rejected: decorating the original long page, because it preserves the information overload.
Rejected: fabricated preview thumbnails or automatic metadata labels.

## Checkpoints
- [x] Split destination UI, required form, session expansion, empty and pending states.
- [x] Camera mode owns its controller; block mode/navigation during recording and jobs.
- [x] Compact cards, explicit upload/export, optional server settings and shared theme.
- [x] Existing app unit tests and debug APK build (exit0; final build after FlowRow fix).
- [x] Source design/lifecycle review and feedback (independent reviewer: no P1).
- [x] Root check-app/check gates (both exit0, 2026-11-05).

## Risk / proof limits
No connected device or AVD was available at task start. Layout/contrast/target sizes receive
source review; a successful build does not establish physical-camera/GL/keyboard behavior.
No new unit tests merely mirror static composition. Existing validation and decoder tests remain.

## Review and evidence
Source design review (not screenshots): focus8/10 (3D primary), states8/10 (global progress,
cancel and visible errors, pending retained), outdoor8/10 (contrast palette and >=48dp primary
targets, large-font controls wrap), contract10/10 (no made-up data), consistency8/10
(shared theme including viewer). HANDOFF for device verification; actual appearance not observed.

Review fixed captured orientation-lock restoration, readiness reset per new camera controller,
global accessible recording stop, busy-back guard, nonempty-library compact header, secondary
teal palette, shared dark backdrop and wrapping quality/playback controls.

Executed `:app:testDebugUnitTest :app:assembleDebug` with JDK21/Android SDK: final exit0,
`BUILD SUCCESSFUL in4s`, 7tasks executed. `git diff --check`: exit0. Latest APK is
`app/app/build/outputs/apk/debug/app-debug.apk`. No physical UI/camera/GL check, commit or push.

Supervisor independently ran `.harness/runners/check.sh` (build/vet/tests/fixtures) and
`.harness/runners/check-app.sh` (core tests and Kotlin-to-Go contract fixture): both exit0.
Live integration tests require their explicit environment flag and were not exercised.
`adb devices -l` and emulator AVD inventory were empty; visual checks remain unverified.
Updated `RUN.md` to match the new navigation and location of secondary actions.
