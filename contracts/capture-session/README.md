# Capture session v1 — source recording contract

This contract stores original video independently of skeleton extraction, references, scoring,
or a particular sport. One session groups takes/views of the same activity; each original video
has its own immutable `capture_id`. Future sensor streams should be separate session assets,
not fake skeletal landmarks or samples embedded at video frame rate.

## Wire metadata

```json
{
  "schema_version": "1.1",
  "session_id": "cf4b7ed0-a3a7-4321-9ba4-5c35a6103789",
  "capture_id": "7911d026-2942-48cd-bf8b-f28b17b42d1e",
  "activity": {"sport": "tennis", "movement": "forehand"},
  "camera_view": "side",
  "source": "camera",
  "device": {"id": "49f50748-a16e-4754-8726-20243815d781", "manufacturer": "example", "model": "example"},
  "created_at": "2026-11-05T03:00:00Z",
  "timing": {
    "recording_started_at_utc": "2026-11-05T03:00:00Z",
    "recording_started_at_monotonic_ns": 123456789000,
    "synchronization": "unsynchronized"
  },
  "video": {
    "file_name": "video.mp4",
    "mime_type": "video/mp4",
    "size_bytes": 123456,
    "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "duration_ms": 3000,
    "width": 1920,
    "height": 1080,
    "rotation_degrees": 0,
    "nominal_fps": 30.0,
    "frame_timing": "container_only",
    "audio_recorded": false
  }
}
```

- IDs are lowercase canonical, non-nil UUIDs. Activity labels, camera view, manufacturer and
  model are nonempty user labels (maximum 256 UTF-8 bytes, no control characters), not sport enums.
- `source` is `camera` or `import`. Import does not manufacture capture-time timestamps.
  Unknown timestamps, nominal FPS and audio status are null or omitted.
- UTC/monotonic timestamps describe the app's recording-start callback, **not first exposure**.
  Monotonic values are comparable only within the same device boot. They are not cross-device sync.
- `synchronization` is `unsynchronized` in v1. Shared session IDs group recordings only.
- Nominal FPS is container metadata, not measured per-frame cadence. Variable-rate and
  high-speed/slow-motion timing require later frame-PTS extraction and explicit calibration.
- Dimensions are encoded pixel dimensions; rotation is separate (0/90/180/270).
- Local manifest 1.1 accepts a positive 64-bit source length. Import probes an actual video track
  and dimensions/duration. Names in the ZIP are generated from a small safe mapping, with a generic
  name for an unknown container. The original bytes are fingerprinted with SHA-256. Older 1.0
  manifests are read using their original constraints. Document URI grants remain device-private.
- Local recording and provider copies budget free space on the destination volume. Conversion
  intermediates stay on the phone and are separate from the original and its fingerprint.
- A manifest is published only after media inspection succeeds. Pending/interrupted files must
  remain distinguishable from completed recordings; recovery must not invent recording success.

## Local storage and avatar synchronization

The capture manifest and source video stay on the phone. The optional ZIP export contains both.
The avatar server accepts authenticated motion indexes and world-landmark chunks as defined in
[the synchronization contract](../avatar-sync/README.md). The former multipart capture endpoint returns HTTP 410.
