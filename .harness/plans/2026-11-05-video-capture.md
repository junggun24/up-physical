# Original video collection foundation

> Intent · 2026-11-05 · Supervisor-approved implementation checkpoints.

## User outcome

Collect usable original exercise videos first; later collect synchronized sensor streams,
then identify posture issues. Sport and movement are open labels, not tennis-only enums.
Raw collection is independent of reference-based skeleton scoring and its development stub.

## Decisions

- Keep original bytes locally with an atomic manifest and SHA-256; export and upload are
  explicit actions. Failed/interrupted work must not masquerade as a completed capture.
- Prefer CameraX in-app recording plus original-file import over requiring live pose extraction.
  Import supports native high-speed recording without claiming unsupported CameraX high-speed FPS.
- Keep a session grouping multiple takes/views, with capture IDs for individual videos.
  Device start callbacks and container FPS are observations, not hardware synchronization.
- Add separate capture metadata/API instead of overloading skeleton coordinates or creating
  an analysis job before a valid reference exists. The wire contract is
  `contracts/capture-session/README.md`.
- Reject automatic transcoding (loses originals/timing) and uploading by default (offline
  collection should remain usable). Do not present development stub scores in collection UI.

## Checkpoints and ownership

- [x] Read source, repository instructions, Android official capture documentation; inspect tools.
- [x] Specify source recording contract and assign Android/backend implementation to repository
  supervisor roles; acknowledge both implementation plans.
- [x] Android: generic labels/session/view, recording/import, inspect+hash+atomic publication,
  persisted list, recovery, preview, ZIP export, explicit retryable upload.
- [x] Backend: owned capture/session metadata, migration, bounded original-video upload,
  hash/size checks, immutable idempotent IDs, own-only retrieval, no scoring job.
- [x] Review: independent QA of failure paths, data integrity, ownership, timing claims.
- [x] Verify: documented Go gate; JVM app/capture tests and Android assemble; report any
  unavailable integration/device checks instead of claiming observed capture quality.
- [x] Update run guide and concise architecture/collection/verification knowledge.

## Acceptance evidence

- Meaningful automated regressions for incomplete recordings, export original byte integrity,
  metadata validation, tampered/oversized uploads, idempotent replay/conflict and ownership.
- No deployment, database migration on an existing environment, private-footage upload,
  physical-device camera permission, or production operation is part of verification.
- A successful build does not establish real camera/exposure quality, precise synchronization,
  high-speed capability, body visibility, or 3D reconstruction accuracy.

## Risks and final verification

Real devices vary in CameraX encoding and lifecycle behavior. No AVD was present at initial
inspection; Android SDK API36 exact platform also needs checking. Final commands and results
will be recorded here after implementation, not inferred from old repository reports.

## Final observed evidence · 2026-11-05

| Check | Observed result |
| --- | --- |
| `GOCACHE=/private/tmp/up-physical-go-cache .harness/runners/check.sh` | Exit 0: Go build, vet, tests, valid/invalid skeleton fixtures |
| `JAVA_HOME=<JBR21> ANDROID_HOME=<SDK> GOCACHE=<writable> .harness/runners/check-app.sh` | Exit 0: final capture/stream core tests and Kotlin→Go skeleton contract check |
| `cd app && ./gradlew :app:assembleDebug` under JBR21/SDK | Exit 0 after review fixes: APK generated |
| `git diff --check` | Exit 0 |
| Independent static capture/security review | No remaining concrete P1 or blocking P2 in new capture scope |

The Go integration package is gated by `UPX_INTEGRATION`; no live DB/S3 integration was executed.
Docker daemon access was unavailable inside the sandbox. No AVD/device camera test, external
footage upload, live migration, production deployment, commit or push was performed.

Review fixes: preserve the preview binding across lazy scrolling; reject stale session refresh
results; inspect a size-limit-finalized original before publishing it with an explicit notice;
align Kotlin/Go UUID and UTF-8 limits; restrict debug HTTP to numeric private/loopback hosts,
keep bearer authentication on HTTPS and release traffic HTTPS-only.

Environment repairs: use a writable Go cache (the protected default produced a misleading
`testing is not in std` error); use installed JDK21 with explicit JVM17 output instead of a
nonexistent JDK17 toolchain. Gradle installed the missing official API36 platform/build-tools35
using the existing accepted SDK licenses. Actual assertion RED was not obtained for Kotlin
because the first run failed at environment resolution; do not report that as a test failure.

Remaining limits: server stores opaque original bytes and verifies metadata/hash/size, not
video decode or measured FPS. Camera/exposure quality, high-speed MOV interoperability,
permissions/rotation/background finalization and precision timing need device evidence.
