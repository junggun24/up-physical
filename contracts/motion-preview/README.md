# Motion recording v1.1 — chunked monocular estimated avatar

> Intent · 2026-11-05. Supervisor-approved first 3D implementation. User selected a basic
> 3D human avatar from a single-person recording, not appearance cloning or four-player tracking.

Original videos/manifests remain immutable. Motion is a separate derived, local asset linked by
`capture_id` and `source_sha256`. It does not enter the development scoring engine.
The user subsequently requested removal of the 30-second analysis duration ceiling. Long recordings
use bounded frame chunks and a separate index; removing the ceiling must not collect all frames in RAM.

## Shared Kotlin wire model (owned by core-motion implementation)

Package `com.upphysical.motion`, module `:core-motion`, kotlinx.serialization JSON.

```text
MotionLandmark(x: Double, y: Double, z: Double, visibility: Double)
MotionFrame(timestampUs: Long, landmarks: List<MotionLandmark>?, imageLandmarks: List<MotionLandmark>? = null)
MotionPreview(schemaVersion: String="1.0", captureId: String, sourceSha256: String,
  modelId: String, modelSha256: String, durationUs: Long, frames: List<MotionFrame>,
  coordinateSpace: String="mediapipe_world_hip_relative_estimated",
  timingSource: String="decoded_presentation_time_us", maxAnalysisFps: Int=60)
MotionChunkInfo(fileName: String, startUs: Long, endUs: Long, frameCount: Int)
MotionRecordingIndex(schemaVersion: String="1.1", captureId: String, sourceSha256: String,
  modelId: String, modelSha256: String, durationUs: Long, chunks: List<MotionChunkInfo>,
  coordinateSpace: String="mediapipe_world_hip_relative_estimated",
  timingSource: String="decoded_presentation_time_us", maxAnalysisFps: Int=60)
MotionFrameSource { val durationUs: Long; fun frameAt(positionUs: Long): MotionFrame? }
```

Wire names snake_case via SerialName. `MotionJson` exposes a shared Json instance.
`preview.validate()` enforces canonical IDs/hashes, finite coordinates, strict increasing
nonnegative timestamps, nonempty frames with at least one valid pose, and exactly 33 points in
non-null landmark sets. Coordinates may be negative; "finite" does not mean positive coordinate values.
Visibility is finite in [0,1]. There is no fixed recording-duration ceiling. Version1.0 retains a
maximum1801 frames per legacy JSON asset; new version1.1 recordings store at most600 observations
per chunk (about 10 seconds at 60 samples/s and 2.5 seconds at 240 samples/s). Each chunk retains the version1.0 frame wire format.
Older wire records default to a 60fps analysis limit. The adaptive preprocessing pipelines publish a maximum of 240fps.
`preview.validate(requireDetectedPose=false)` accepts an all-missing chunk; an entire extraction
without any detected pose must still fail before publication. Default `preview.validate()` keeps
the legacy requirement that at least one detected pose exists. Missing poses are explicit null
landmarks, never synthetic success. Android must bound each JSON file before parsing it.
Timestamps are actual decoded presentation times normalized by the first decoded video frame PTS;
record source PTS origin separately if needed, without claiming capture/exposure timing.

## Chunked publication and playback

- The final index contains full-recording duration and shared source/model/preprocessing provenance.
  Chunk names are exactly `chunk-00000000.json`, `chunk-00000001.json`, etc., in sequential order.
  Path separators, alternate names, traversal and overlapping/non-increasing ranges are rejected.
- Each index range gives the first and last actual global frame PTS (inclusive), plus frame count.
  Times must be nonnegative and within the recording duration; counts are1..600. Chunk timestamps
  do not restart at zero. A chunk's then-known duration may be smaller than final index duration
  when decoder timestamps extend beyond the container's advertised duration, but must contain its
  own observations and never exceed final duration.
- Write candidate chunks/index separately and publish only a complete validated recording.
  Cancellation/failure preserves the previous completed result and source. Read old version1.0
  local results through `MotionTimeline`; use `ChunkedMotionTimeline` for version1.1 indexed results.
- `ChunkedMotionTimeline(index, loadChunk)` implements `MotionFrameSource`, validates loaded chunk
  identity, coordinate/time basis, declared count and endpoint PTS before use, and retains at most
  two decoded chunks. Its loader is synchronous: Android must invoke it on an IO dispatcher.
- Selection is the same previous-observation rule as the legacy source. Across adjacent chunks,
  the last observation remains eligible until the next observation only when their gap is at
  most100ms. Explicit missing observations and longer gaps remain missing. There is no pose before
  first or after last observed coverage, including the tail between coverage and source duration.

## Rendering contract

- Rendering uses **worldLandmarks**, not image-normalized z. Preserve raw MediaPipe estimates.
- World positions are hip-relative model estimates in meters, not calibrated court/global positions.
- Renderer maps MediaPipe (x,y,z) to graphics (x,-y,-z), labels itself an estimated 3D preview,
  and does not infer global travel, forearm twist, tool trajectories or diagnostic scores.
- Render a procedural 3D mannequin (solid torso/limbs/head) plus optional skeleton using actual
  3D geometry, perspective and depth, not a flat mock animation. Orbit/zoom/reset and playback/scrub.
- Invalid/missing/low-visibility body segments are hidden or visibly uncertain. No filling long gaps.
- Frame selection should show no pose before/after coverage; do not interpolate through an explicit
  missing frame. Nearest/previous valid sample must not conceal detection gaps.
- Source video and avatar use the same playback position (decoded PTS timeline); surface any
  approximate playback alignment rather than claiming hardware-synchronized capture.

## Android extraction/integration requirements

- Local CPU MediaPipe Pose Landmarker, pinned dependency and pinned official `pose_landmarker_full.task`.
  Bundle the model in APK with source/hash/license attribution. No private video upload for inference.
- Single-person source videos, with no fixed duration ceiling. Adaptive pose analysis stores original decoded observations up to 240 samples/s. Reject clearly
  detected multiple people instead of silently selecting a changing first person.
- Decode frames using actual presentation timestamps (MediaExtractor/MediaCodec), resize with aspect
  preserved and handle rotation/crop/YUV strides correctly before inference. Higher source resolutions use a larger analysis raster and up to 1920 pixels on the long side for the focused pass. Keep source unmodified.
- Progress/cancel/error states; generation token/single-job ownership; release codec/images/model on
  cancellation/background. Stream observations to bounded chunks rather than accumulate an entire
  long source. Persist a derived result atomically only after validation; retain previous valid
  result on failure/cancellation; match video+model hashes before using a cached result. Available
  storage, battery, foreground execution and analysis time remain practical device constraints.
- Phone camera uses supported UHD/FHD/HD choices, default UHD when available. Do not label60/120fps
  unless actually configured/measured; high-speed native-camera imports remain supported.
- The capture1.0 manifest supports local collection and ZIP export. Remote replay uses the [world-landmark sync contract](../avatar-sync/README.md).

## Later phases

Multi-person association across frames/views, camera calibration/synchronization, racket/equipment
tracking and sensor fusion will produce different reconstruction artifacts. Preserve this preview's
provenance so a monocular estimate cannot be confused with validated multi-camera reconstruction.
