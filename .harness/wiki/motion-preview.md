# Monocular 3D motion preview

> Intent/Procedure · 2026-11-05. First implementation is single-person basic-avatar playback.

## Product scope

- Source phone video → local pose estimation → procedural 3D mannequin + original-video playback.
- Generic exercise labels remain in capture metadata. The preview model does not assume a tennis
  swing, coach reference, correct technique or a posture score.
- Root position is the hip midpoint. Estimated coordinates do not recover travel around the court,
  equipment motion, hidden forearm twist, body identity, face or calibrated multi-camera motion.

## Data boundary

- Keep original recording and capture1.0 manifest immutable. A preview is a separate derived asset.
- Use MediaPipe `worldLandmarks` (hip-relative estimates), never reinterpret image-normalized z
  as metric calibrated geometry. Graphics transform is (x,-y,-z), raw output remains preserved.
- Preserve decoder presentation timestamps. Sampling may reduce analyzed frame rate; it must not
  relabel a120FPS source as120FPS inferred motion if only60 samples/s were processed.
- Missing observations stay missing. Hide uncertain body parts rather than displaying a plausible
  animated pose as evidence of a measured position.
- Match source/model/preprocessing identity before reusing a derived result. Publish atomically,
  with cancellation and previous-valid-result preservation.
- No fixed video-duration gate. Extract at most600 frames into each immutable on-disk chunk,
  then publish a validated recording index through an atomic small pointer. Playback reads poses serially off the UI thread with a two-chunk cache. Missing observations are preserved across boundaries.
  Frame memory is bounded; index metadata and disk requirements still grow with recording length.
- Legacy single-JSON results remain readable. New artifacts retain current/previous generations;
  validated completed chunks can be reopened after an interruption. Long recordings take longer and require available storage.

## First phone experiment

1. Use a single person, short10–20s SDR clip, full body in frame and fixed rear camera/zoom.
2. Try a slow controlled motion first, then normal speed. Use supported UHD/FHD recording;
   support for a phone's native4K120 mode is not implied by CameraX quality selection.
3. Create/open the3D preview and compare the same movement stage with the original video.
4. Check left/right identity, bent joints, depth direction, missing observations and replay timing.
   Do not use an attractive-looking mannequin as proof of reconstruction accuracy.

## Subsequent work

Multi-person identification, calibrated camera geometry, shared timing and tool tracking precede
four-player accurate reconstruction. Sensor streams remain independent data with their own clocks.
Physique/appearance modeling and exercise-specific posture assessment are separate later tasks.

Contract: `contracts/motion-preview/README.md`; implementation/verification record:
`.harness/plans/2026-11-05-motion-preview.md`.

## 관절 데이터 단독 재생

0.6.0은 기본으로 아바타만 재생한다. **원본 비교**를 켜면 기기의 무음 영상 시계에 맞춘다.
재생기는 완성된 자세를 GL 뷰에 전달하며, 다음 관절을 읽는 동안 이전 자세를 지우지 않는다.
저장된 관절의 원래 시각을 기준으로 인접 관측 사이를 보간한다. 작은 흔들림에는 보정을 적용하고
큰 방향 변화에는 보정 강도를 낮춘다. 팔·다리는 인접 시점에서 관측한 길이를 사용한다.
0.6.1의 기본 재생은 양쪽 관측 간격이 250ms 이내이고 화면과 3D 공간의 몸통이 연속적인
구간만 별도로 보간해 안내한다. 관측한 관절만 보기에서는 결측을 그대로 표시한다.
보간할 근거가 없는 구간에서는 마지막으로 관측한 자세를 정지 화면으로 표시하고, 일시정지하면 그 원본 시각을 안내한다.
첫 관측 전에는 첫 관측 자세를 미리 보여준다. 원본과 재생바는 현재 시각을 유지한다. 정지 표시는
추적률과 라켓 표시, 저장·전송 좌표에 쓰지 않는다. 가려진 위치에서 멈추면 다음 10초 이내의 실제 관측 자세로 이동할 수 있다.
아바타의 몸통 방향은 어깨와 골반 좌우의 관측값으로 정한다. 재생 보정은 화면에만 적용한다.
2026-11-19의 몸통 떨림 보정과 팔 가림 전환, 검증 및 한계는 [재생 안정화](motion-display-stability.md)를 참고한다.
두 3D 화면의 고정 격자와 발 들기 보존 원칙은 [가상 격자 바닥](virtual-grid-floor.md)을 참고한다.
가려진 하체의 골반 기준 분리와 동일 PTS 회전 안정화는 [골반·회전 안정화](hidden-pelvis-rig-stability.md)를 참고한다.
저장·전송하는 좌표와 추적률은 그대로다.

## Input compatibility

The 0.2.1 local decoder handles SDR and supported HDR/10-bit decoded images.
Qualify this path on the target device with a short PQ/HLG clip. Compare the source and avatar
at distinct frames and confirm playback timing, orientation and preservation of missing samples.
New results record the v3 preprocessing ID. Existing v2 chunked and v1 single-file artifacts
remain replayable with their own IDs. The model asset and original bytes are preserved.


## Local analysis and interruptions (0.3.0)

- Try the original document first. On a compatible failure, retry locally with a repackaged
  video track or a temporary SDR H.264 movie. The gallery original is never opened for writing.
- A range is expressed on the original timeline, in microseconds, with an exclusive end. Output
  uses clip-relative timestamps. Seek the original video by adding the range start for comparison.
- Resume from the last committed chunk. Reprocess an unfinished chunk on retry. A previous
  completed avatar remains available until a new generation is successfully published.
- On S25 Ultra, use airplane mode with an on-device original. Test an SDR control, the failing
  HDR10+ original, a >2 GiB recording and a portrait HEVC MOV. Compare original and avatar at
  movement onset and finish. Test interruption after a checkpoint, permission loss, and low space.

## Selected athlete and background analysis (0.4.0)

The picker displays a local, display-oriented frame with numbered candidates. A tap inside
overlapping boxes requires choosing the number explicitly. As of 0.5.0, moving the selection
frame preserves the output range. Whole-video analysis includes footage before selection.
Scene analysis uses five seconds before and after the playback position, bounded by the
original. The same normalized bounds and torso colour sampling are used for
selection and frame matching. Track identity is independent of the detector's list order.
Ambiguous frames remain missing, and a sustained loss can require selecting a new starting
point. Compare the displayed observed/total frame count with the source before interpreting
the animation. The selected person's appearance descriptors stay in the app-private store.

The foreground service owns decoding, checkpoint publication and result notification. The
screen observes the job. Going Home or locking the display leaves the job running within OS
limits. An explicit pause preserves committed checkpoints. Android 13+ requires notification
permission for visible completion alerts. The notification points to the already published
generation through a single-use local receipt; the library also opens completed results.

On an S25 Ultra (API 36, build 0.5.0), a device-only regression read two preview
timestamps from the same HEVC capture and analyzed a 10-second window around the
30-second reference. The final build emitted 597 ordered frames. The model observed
the subject in 276 frames before the reference and 290 from the reference onwards.
These are coverage counts, not a ground-truth measurement of identity or joint accuracy.

The on-device UI check paused the 198.625 s source at 30.549 s. Scene selection displayed
25.549–35.549 s. After seeking the picker to 31.620 s, the range and the converted cache
file's inode stayed the same. In a separate 11.799 s capture, selecting candidate 1 at
6.657 s and going Home produced a completion notification. It opened the full 11.80 s
result, with 164 of 353 frames reporting a tracked pose. Playback advanced to 7.91 s.

## Mannequin rendering

The sports mannequin uses the recorded hip and shoulder axes separately to turn its shirt.
Hands need a visible wrist, index and pinky to orient a palm. Shoes need a heel, toe and
ankle to orient a measured shoe. The observed view uses only original samples and confident
points. In assisted view the display can fit a connected shoulder–elbow–wrist or hip–knee–ankle
chain if its trunk basis is supported. A temporarily hidden joint recovered between confident
observations retains its original visibility and is shown as inferred. A reachable wrist or ankle
can also constrain the missing hinge. The bend direction is a mannequin convention. Surviving
fingertips or shoe landmarks can guide a hidden endpoint. The display blends between neutral and
in-frame model estimates as endpoint confidence increases from 0.25 to 0.60, and uses a muted
hand or shoe when no distal observation exists. Inferred surfaces blend toward ochre and rest
surfaces show gray stripes. On restored tracks without normalized image points, only strong
observations, bounded temporal recovery and endpoint-constrained or neutral guides are available.
These layers do not change the stored coordinates, confidence or observed-joint counts.
In 0.10.3 assisted playback fits upper/lower limb lengths from confident samples (up to 96 per
sampled chunk, using the first, middle and last chunk). Five or more valid lengths with two-thirds
within 15% of the median are required for that bone. Accepted bones use spherical interpolation
of their directions, including bracketed joint dropouts. With insufficient evidence the viewer
uses the existing local length estimate. Fitted lengths are avatar proportions in estimated model
coordinates. Use the playback fixture's paired per-frame length-change P95 to check real clips.
The neutral character's shape, clothing and studio floor are display geometry. Replaying
a track preserves body-local coordinates and does not infer a person's physique, face,
floor contact or court position. Orbit and zoom stay fixed while the pose changes.

In 0.11.0, “운동선수 모델과 비교” opens a second viewport. Both receive the same
assisted AvatarPose and shared orbit. The Filament athlete uses its own bind lengths,
an independently rotating clavicle and pose-driven shoulder/elbow morphs. Its clothes
do not encode observation confidence. The observed-only mode uses the original viewport.
The model is bundled for offline playback; see `pipeline/athlete.md` for provenance.
The debug instrumentation argument `athleteComparison=<capture UUID>` renders up
to the first ten seconds at 30 samples/s on a private display. The archive
`cache/athlete-comparison.zip` contains paired rendered images. The export clock
does not measure interactive frame rate.

On an S25 Ultra with the same stored 11.799 s motion, v0.5.1 and v0.6.0 each
rendered 180 offscreen GL frames over 5.600–8.600 s. A separate full-clip comparison
at original measured timestamps used the 12 major left/right joints (shoulder,
elbow, wrist, hip, knee, ankle), requiring confidence ≥0.6 on both paths across
three consecutive observations, with each gap ≤70 ms. Across 1,219 joint triples,
median distance from the time-weighted midpoint of neighbouring positions fell
from 14.62 to 6.76 mm in estimated model coordinates. This measures local
trajectory variation including real acceleration, not absolute anatomical accuracy
or achieved realtime frame rate. The source video is not read by this render fixture.

In assisted playback, a partly visible fingertip, heel or toe can orient a shaped
hand or shoe when its complete measured surface is missing. Amber denotes the
fitted shape. A head with a missing ear can borrow the ear offset from a reliable
adjacent head within 50 ms in the same athlete's shoulder frame. The inferred
head and neck are amber with no facial direction. These rendering paths preserve
the original landmark confidence.

A brief inversion of both image-plane and world-space torso axes can be replaced
between compatible measured poses. Both ends must agree on the athlete and enclose
one or two reversed samples within 90 ms. This works for upright and inverted
athletes alike. On the 561-timestamp US Open serve fixture the player remains
upright in the source at 3.100 and 3.117 s, when the saved pose briefly flipped.
The viewer marks those two playback samples as interpolated.

At 3.900 s in the same serve the shoulders and hips exchange positions in
the image while their estimated depths still indicate a forward lean.
The viewer also checks for a projected torso reversal at the same screen
position. If the immediate endpoints disagree on depth, an adjacent
observation must match both endpoints within the same 90 ms window.
The original observations are accessible in the measured-only view.

A one- or two-sample reversal of both upper-arm and forearm depth is repaired
only when reliable endpoints agree, fit within 65 ms, and the elbow and wrist
continue along the same screen-space path. The display records the affected
joint IDs separately. See the [serve comparison](../solutions/2026-11-16-serve-playback-reversals.md).

**재생 화면.** 재생 중에는 관측·보간·정지 상태가 바뀌어도 안내 문구를 고정하고 시간을 초 단위로 표시한다. 일시정지하면 0.1초 단위 시각과 해당 프레임의 추정·보간 정보를 확인할 수 있다. 재생바와 재생 버튼은 길이가 바뀌는 설명, 관측 장면 이동 버튼, 테니스 장비 정보 위에 배치한다.
