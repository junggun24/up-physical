# Original video collection

> Intent/Procedure · 2026-11-05. Video → sensor collection → posture analysis is the development order.

## Scope and boundaries

- Collect original recordings without requiring pose extraction, a coach reference, or an analysis job.
- Sport and movement are user labels. Session IDs group takes/views; capture IDs identify immutable originals.
- Video and future IMU streams have independent sampling rates. Keep them as separate assets linked to a session.
- Never use the development analysis engine's score as recording quality or posture evidence.

## Recording protocol

1. Sport, movement and camera view are optional for both recording and gallery import.
   Empty labels are stored as `미지정`. Pick a new session to change the activity on further takes.
2. Keep the full person and equipment in frame, with a fixed camera and sufficient light.
3. Capture slow practice first, then normal-speed motion. Inspect the original playback before collecting many takes.
4. For multiple devices/views, use the same session ID and record an observable synchronization action.
   A shared ID, same FPS, wall-clock time or app callback timestamp does not establish precise synchronization.
5. Preserve the source recording. Native-camera slow-motion/high-speed originals can be imported;
   do not assume an in-app recording uses 120/240 FPS.
6. Export the manifest+original locally for a video backup. Only a completed derived motion can be synchronized to the avatar server.

## Timing and quality

- Start timestamps identify the app callback. Camera exposure timestamps and per-frame presentation
  timestamps (PTS) are not provided by this metadata contract.
- Nominal FPS is read from the media container. It does not establish variable-frame-rate cadence
  or the relationship between capture time and slow-motion playback time.
- File hash, dimensions and duration validate a usable stored asset; they do not prove visibility,
  motion sharpness, calibration, 3D accuracy or diagnostic value.
- Pending/interrupted recordings must be visible as incomplete, not counted as successful captures.

## Next phases

1. Sensor collection: sensor identity/placement, raw independent samples and clock mapping with uncertainty.
2. Reconstruction: camera calibration, frame PTS, synchronization, body and equipment tracking,
   coordinate alignment and an avatar viewer.
3. Posture review: exercise-specific definitions and validated measurements with uncertainty.
   Keep these policies outside the generic asset collection layer.

Wire/API specification: `contracts/capture-session/README.md`.

## Galaxy gallery input (2026-11-06)

Reads a seekable document with a persistable URI grant in place. A provider offering only a
pipe or a transient grant requires a private copy. Capture and copy budgets depend on free disk
space. Import fingerprints the source bytes even when it does not copy them. The ZIP contains the
original and the manifest. A local capture may outlive access to its original gallery document.


## Direct 3D analysis (Fact)

Finishing an in-app recording or choosing a gallery video starts whole-video analysis. The phone
samples up to three separated frames. A single detected person with consistent clothing across at
least two samples is selected automatically. Ambiguous samples open a one-tap person picker.
The user can still explicitly select a person or a playback scene. The foreground service continues
after leaving the app once analysis starts. If the app leaves the foreground during import or
person detection, the service launch waits for the activity to resume.

Re-selecting an identical file can reuse one completed whole-video result after checking the
incoming bytes. Separate import-only records, pending analyses, partial ranges and conflicting
saved results are excluded from automatic reuse. The library can open saved motion directly.

Completed items appear first in the library and open even if the gallery file is unavailable.
Deleting a library item removes its local results and private copies. For an app recording,
the confirmation explicitly includes the private camera original. Restored avatars can be
removed independently of their remote result.
