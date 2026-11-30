# Long video motion preview
승인: supervisor / 2026-11-05 (user requested 2GiB and no fixed duration cap)

## Goal / done
Remove the 30-second analysis gate while bounding frame memory with 600-frame disk chunks.
Keep actual decoder timestamps, missing observations, source/model provenance and local processing.
Retain legacy completed JSON; failed/cancelled work must not replace a completed result.

## Investigation / design
The old extractor collected every frame in one list; simply removing the duration check would
make memory grow with recording length. Stream fixed-size chunks to a new immutable generation
directory. Publish only a tiny pointer atomically after index validation and ownership check.
Playback loads bounded chunks on IO threads using the shared core MotionFrameSource contract.
Reject malformed files and storage errors rather than inventing poses. Continuous VIDEO inference
uses actual PTS throughout; files, not durations, bound source acceptance.
Rejected: whole-recording JSON in RAM or hidden time-window truncation. Both conflict with the goal.

## Checkpoints
- [x] Safe duration/PTS arithmetic and filesystem regression checks.
- [x] Incremental extraction and atomic chunk artifact publication with legacy-cache support.
- [x] Async chunk playback, current UI/guide wording and cancellation preservation.
- [x] Core/app tests, final APK and independent source review.

## Risk / proof limits
Long videos take longer and derived data requires free disk. Decoder/model/GL behavior on an
actual phone remains unverified without a connected device. Byte/index/chunk safety bounds are
resource guards, not a replacement fixed video-duration limit. No private video is uploaded.

## Evidence / feedback
- Integration tests were added before their new APIs: initial RED was a compile failure for missing
  APIs (not an assertion failure). Core/capture boundary assertion RED is recorded by their owners.
- An intermediate app compile found a named-lambda mismatch for the core timeline constructor;
  corrected to `loadChunk = ...` before tests passed.
- Final `:app:testDebugUnitTest :app:assembleDebug`: exit0, BUILD SUCCESSFUL in3s on2026-11-05.
  XML shows7 filesystem/duration tests plus4 decoder/math tests, all failures/errors0.
- Root independently reports `check-app.sh` and `check.sh` exit0 and security source review noP1.
  `git diff --check` also passes. No real video, long transfer, database migration or physical
  decoder/model/GL test was performed; no commit/push.
- Cancellation ownership must assign prepared resources inside `withContext`, so dispatch-back
  cancellation cannot orphan a completed unpublished generation. Cleanup runs noncancellable IO.
- A single conflated IO collector prevents a playback tick from spawning another blocked disk
  request; requested-position matching hides stale poses until their chunk is available.
- Publication replaces a tiny pointer, never a nonempty result directory. Late discard cannot
  delete a published generation; successful jobs prune to active plus previous completed output.
- Delivery: immutable APK snapshot served locally; supervisor fetched the full94069634bytes
  and verified SHA-256 `015f2ed9be594631d6592af165cd4b8fb032bb74ab5819b123fc63012c96b918`.
  This verifies APK delivery, not an actual2GiB exercise-video transfer.
