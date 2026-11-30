# verification — 검증 루프 · 완료 판정

> 태그: **Procedure**. Harness의 심장. `컴파일 성공 ≠ 기능 완료` 를 시스템으로 강제한다.

## 루프

```
Fixture → 실행 → Invariant / Golden 검증 → 수정 → 재검증 → 완료
```

## 2계층 검증

| 계층 | 무엇 | 언제 | 도구 |
| --- | --- | --- | --- |
| **Tier 1 · 코드 레벨** | 유닛/계약, 머지 게이트 | 구현 루프·PR | Fixture · Invariant · Golden · `go test` |
| **Tier 2 · 시스템 레벨** | 실사용 회귀 안전망 | 스택 기동 시·배포 직후 | `check-integration.sh` · `smoke.sh` → Notion 리포트(예정) |

## 현재 갖춰진 것 (Fact)

- **Invariant** — `internal/contract` 의 INV-1..8 (경계 방어, `validate.py` 이식).
- **Fixture** — `.harness/fixtures/` (유효/무효 골격 스트림 샘플).
- **영상·동작 저장** — 로컬 테스트는 미완료 원본 보존, 재생 시간선과 관절 기하를 검증한다.
  서버는 인덱스·조각 계약, 요청 제한, 구버전 원본 경로 거부를 검증한다. 독립 PostgreSQL에서
  두 테스트 계정으로 합성 33점과 결측 프레임을 왕복하고, 미완료 공개·교차 계정 조회 거부를 확인했다.
  이 결과로 실제 영상 추정의 정확도를 판정하지 않는다.
- **Runner** — `.harness/runners/`:
  - `check.sh` : `go build` + `go vet` + `go test` + fixture 검증 (머지 게이트)
  - `validate-fixture.sh <file>` : 단일 fixture 를 계약으로 검증
  - `smoke.sh` : 기동된 API 대상 업로드→폴링→결과 스모크
  - `check-integration.sh` : 채점 경로·손잡이 정규화·멱등성 자동 검증 (Tier 2)
  - `check-app.sh` : 골격/영상/3D JVM 코어 테스트 + Kotlin→Go 골격 계약 교차 검증
  - Android 빌드: `cd app && ./gradlew :app:assembleDebug` (JDK 21, Android SDK 필요)
  - Android 영상 변환 수학: `cd app && ./gradlew :app:testDebugUnitTest`

3D 테스트는 실제 관절 추정 성공을 합성 데이터로 대신하지 않는다. 검증 범위는 좌표/시간
계약, 결측 구간, 도형 변환, YUV crop/stride/회전, 반올림 PTS 샘플링 등이다.
실제 카메라/디코더/모델/GL 출력은 갤럭시 실기기에서 별도 확인해야 한다.

## 2026-11-18 기능 개발 검증 범위

- 수동 경기 관측은 도메인8개·표시 프레임 게이트3개 JVM 검사로 코트/시간/팀/누락/저장/READY와 실제 표시의 차이를 확인했다. 실제 단말의 Surface·탐색·터치는 별도 미실행이다.
- 지역 경기 도메인4개·HTTP 경계3개, Android 클라이언트4개를 실행했다. 별도 `matchplay_test` PostgreSQL에서 실제 JWT·동시 정원·확인 원장·차단/탈퇴·후속 비공개 결과 권한 통합5개를 확인했고0008 down/up을 실행했다. `MATCHPLAY_TEST_DSN`이 없으면 해당 검사는 skip하므로 일반 `check.sh` 결과만으로 실제 DB 검사 완료를 주장하지 않는다.
- 기능별 실제 실행과 남은 기기 검증은 [수동 관측](manual-match-review.md), [지역 경기](regional-matchplay.md), [공통 계정·텍스트 커뮤니티](text-community-and-accounts.md)에 둔다. 전체 게이트와 앱 빌드의 최종 결과는 이번 작업의 감독 검수 기록을 따른다. 운영 DB·배포 검증은 수행하지 않았다.

**최종 판정:** [통합 영수증](../tmp/product-456-final-verification/consolidated-final-receipt.json)의 현재 커버리지는238개다. 이전 전체 실행에서 앱157·코어81개, Go build/vet/test/fixture, 두 APK, 앱→Go 계약을 통과했다. 그 뒤 수동 경기 화면 한 파일의 busy Back/대화상자·안전 영역 수정 후 앱157개와 두 APK를 새로 검사해 통과했다(29.30초). Go·DB·코어 입력 SHA가 같아 이전 성공 결과의 유효성을 유지했고 마지막 후속 실행에서238개 모두를 재실행했다고 표시하지 않는다. 검사 전후 소스279개가 같았다.

최초 Go vet의 외부 타입 테스트 리터럴 실패를 보존하고 명시 필드로 최소 수정한 이력을 남겼다. 최종 검사 후 임시 DB 클러스터를 종료했다. 단말/에뮬레이터 instrumentation·운영 배포·GPU 학습은 미실행이다.

## Tier 2 통합 검증 — `runners/check-integration.sh` (자동화됨)

DB·스토리지·큐·엔진이 함께 있어야 드러나는 동작을 자동 검증한다.
`check.sh`(머지 게이트)는 인프라 없이 결정적으로 돌아야 하므로 분리했다 —
`UPX_INTEGRATION=1` 이 없으면 이 테스트들은 **skip** 된다.

| 테스트 | 지키는 것 |
| --- | --- |
| `TestScoreFollowsActiveReference` | 활성 레퍼런스가 나빠지면 점수도 떨어진다 (비활성 레퍼런스가 채점에 섞이지 않는다) |
| `TestHandednessNormalization` | 좌완 입력이 `handedness=left` 로 기준선 점수를 회복한다 |
| `TestIdempotentUpload` | 같은 멱등키 재업로드가 새 잡을 만들지 않는다 |

각 테스트는 **격리된 test/<uuid> 동작**에 레퍼런스를 시드하고 끝나면 지운다 —
실제 `tennis/forehand` 레퍼런스를 건드리지 않는다.

> **게이트가 실제로 실패하는지 확인함 (2026-07-30)**: 워커에 결함(모든 레퍼런스 중 최고점
> 채택)을 일시 복원하자 `TestScoreFollowsActiveReference` 가 `88.5 → 88.5` 로 실패했다.
> 수정본에서는 `88.5 → 42.9` 로 통과. 실패할 수 없는 테스트는 게이트가 아니다.

## 아직 없는 것 (백로그 = 다음 목표)

- **Golden File** — 승인된 분석 결과(점수·타점·교정)의 기준 출력. `.harness/golden/`.
  엔진 결정성 확보 후 대표 fixture의 결과를 golden 으로 승인·고정한다.
- 패키지별 `go test` 유닛 — 특히 `contract`(INV별 케이스)는 완료, 나머지 패키지 미착수.
- ~~워커 통합 테스트 하네스~~ ✅ 2026-07-30 완료 (`runners/check-integration.sh`).
- CI 게이트 — check.sh 를 GitHub Actions 로. 통합 검증은 스택 기동이 필요해 별도 잡으로.
- Tier 2 E2E + Notion 테스트 리포트 DB 연동.

## 완료(Done)의 정의

1. `check.sh` 통과 (build + vet + test + fixture 검증)
2. 동작 변경 시 Golden/Invariant 갱신·승인
3. 환류: `wiki/`(Fact/Intent) 또는 `skills/`(Procedure) 갱신

## 첫 번째 우선 작업 (Phase 1 · 검증 루프 먼저)

원문 플랜의 "Phase 1 · 검증 루프 먼저 ⭐" 를 up-physical 에 적용:
1. `contract` 패키지 INV-1..8 각각의 유닛 테스트 (유효 통과 / 각 위반 검출).
2. 대표 포핸드 fixture 확정 → 엔진 결과 Golden 승인 → 회귀 고정.
3. `check.sh` 를 CI(develop 머지 게이트)에 연결.

### Galaxy avatar coverage and crop spot check

Use the debug instrumentation argument `avatarCoverage=<capture id>` to enumerate
the saved analysis timestamps (including explicit misses) and run the production
viewer on each. This is a per-frame count, independent of video duration weighting,
display refresh, and GPU pixel visibility. `observed` counts selected poses with
raw world landmarks. `majorJointsVisible` counts timestamps with shoulders,
elbows, wrists, hips, knees and ankles of both sides at confidence ≥0.60 and
inside normalized image bounds. If an artifact has no image landmarks, that
metric is unavailable. `completeAvatarDrawn` counts a torso, all eight arm and
leg segments, head, two hands and two feet present in renderer geometry. Count
held poses, inferred frames, anatomical estimates and neutral geometry separately.
These counts cannot establish physical 3D error.

For a local original, `wristProbe=<capture id>` compares stored analysis, a
full-frame IMAGE detector, and a focused IMAGE detector on ten evenly spaced
source times. Decode the same display-oriented still for each pair. Retain pairs
with a uniquely compatible torso under both views, record exclusions and include
the denominator when comparing visible wrists and major joints. Test images and
diagnostic coordinates are not retained by this probe.

### Paired wrist regression

Use `wristPair=<capture id>` to rerun the published person's original selection
and full source range into a temporary motion store on the Galaxy. The probe
checks the original checksum before and after extraction, requires different
model versions and compares raw world/image landmarks only at identical saved
PTS. It prints the old/new counts, gains and losses per joint, per second and
for all 12 joints together. The public US Open fixture also writes gained wrist
locations to the test cache for visual review. The 11.8-second crossing control
must continue to abstain at 2.139144 seconds.
Only `publishWristPair=true` on the known public serve can replace a result.
That mode requires gains in both wrists combined and simultaneous 12-joint
coverage, preservation of all 561 previous poses, every previously accepted
major joint and its coordinates, and unchanged torso positions.

For a local replacement, copy the local measurement chunks and verify their
deserialized frames against the scratch measurements before moving the pointer.
Reopen the published artifact and check frame equality a second time. The
server export projection `TransferTrack.chunk` discards image landmarks; using
it to republish a local measurement breaks source-aligned equipment review.
The QA-only `repairWristPair=true` option requires the known public serve, its
fully image-less 561-frame v5 artifact and its retained v4 reference. It reruns
the paired checks above before replacing the incomplete fixture.

### Additional public tennis clips on a Galaxy

Use short, provenance-tracked public MP4s (up to 60 seconds). Install the matching
debug androidTest APK. For each clip stage the exact bytes in the private **test
cache** and supply their SHA-256. Avoid `exec-in ... tee` for the upload; it
truncated the staged file in device testing.

```sh
adb shell -T 'run-as com.upphysical.app sh -c "cat > cache/tennis-sample.mp4"' < clip.mp4
clip_sha=$(shasum -a 256 clip.mp4 | cut -d ' ' -f 1)
adb shell am instrument -w -e publicTennisSample "$clip_sha" \
  com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
adb exec-out run-as com.upphysical.app cat cache/tennis-sample-frames.csv > clip-frames.csv
```

Require instrumentation code -1 and matching source SHA. An automatic selection
uses the app's three scheduled preview frames, picker and selected-person
extractor. If the picker abstains, report that as a selection outcome separately.
To test an explicitly identified athlete, rerun with `-e samplePick <us>:<index>`
using the visually reviewed candidate box at that timestamp (indices start at
zero, from left to right). Record whether a person was selected automatically
or explicitly. Compare the number and range of saved timestamps against source
PTS, and inspect representative source frames before interpreting joint misses.
The CSV reports the IDs of visible major joints and the enclosing box of those
visible joints, plus raw wrist projections. An empty CSV after abstention carries
no observation measurements. The probe uses a temporary analysis store, preserves
the app library, and replaces its single CSV on each run. Delete the staged clip
from the private test cache once the comparison is complete.

2026-11-06 S25 Ultra spot check with selected-v5, full ~6 s clips, threshold 0.60.
Frame counts in order: eligible / selected pose / all 12 / left wrist / right wrist.

| Public source and original interval (s) | Selection | Counts |
| --- | --- | --- |
| Commons, Reves dos manos con pelota, 0–6 | explicit | 180 / 180 / 57 / 152 / 83 |
| Commons, Maria Sharapova on Amelia Island, 12–18 | explicit | 180 / 179 / 27 / 153 / 34 |
| Mixkit 869, outdoor court, 6.5–12.5 | automatic | 144 / 143 / 2 / 33 / 43 |
| Mixkit 876, cropped tennis player, 2–8 | explicit | 144 / 30 / 0 / 2 / 20 |
| Commons, 2018 Davis Cup Americas Zone Uruguay vs Mexico 03, 2–8 | explicit, near blue player | 180 / 47 / 27 / 47 / 45 |

The doubles sample held a previous pose for 131 of 180 display frames; exclude
held poses from source-observation counts. At seven reviewed timestamps the
target was in view, but the extractor had a pose at just two of these. The
cropped sample had zero observed knees or ankles. In the backhand sample, a
fully tracked athlete had no qualifying right wrist from 2.633 through 4.233 s.

For a Mac playback comparison, add `-e exportSampleJoints true` to the public
sample probe. After `matchesEligiblePts=true`, copy
`cache/sample-joints-<source SHA-256>.zip` from the test target's private
cache. It contains the index and named joint chunks. Use one export for both
playback variants and remove the staged clip and test exports after retrieval.
The joint-only refinement command is in `pipeline/README.md`.

Keep athlete, camera, playback PTS and render rate identical. Evaluate the
projected wrist against independent source-frame marks. Record the interval
bracketing visible ball contact separately from peak avatar wrist speed.
For a planted foot compare the projected ankle's displacement vector with the
marked ankle's displacement over the same frames. Hip-relative displacement
alone cannot establish the shoe's travel in court coordinates.

### Pose tracking and playback repeatability

1. Verify each affected clip with three fresh extractions at the same selected
   person and timestamp. Record the source SHA, app and model versions, device,
   selection, decoded PTS, and exact pose hash. Repeat with different visible
   selection timestamps for that same person to test sensitivity. Record all
   attempted selections, including picker abstentions and extraction failures.
   At a fixed timestamp, compare the actual selection boxes and outfit samples
   as well. To isolate tracking from picker variance, stage a JSON object with
   `sourceSha256` and the saved `target` from the explicit anchor log as
   `cache/pose-sample-anchor.json` and invoke the probe with
   `-e samplePick recorded`. The probe checks the source SHA before using it.
2. Pair the old and new builds on each input and selection timestamp. For
   playback-only changes, also replay the same extracted joints on both builds.
   For extraction changes, keep the playback evaluator identical. Report the
   observed frame count, the median and range across runs, and each condition
   where coverage worsens. A held or interpolated avatar is separate from a
   source observation.
3. Record the per-frame 3D wrist deviation from its time-weighted neighbors
   relative to the pelvis. Compare P95 and the maximum with the frame and side.
   Include held-pose transitions in the playback measure. Also compare the
   commonly observed wrists and compare peak speeds and timestamps over the
   same 75–115 ms windows of confident, observed arm data. Report wrist
   deviations as playback stability. Use independent reference annotations for
   ground-truth position or contact errors.
4. Reproduce failures under multiple conditions and prioritize repeatable large
   deviations, large changes between selection timestamps, and lost coverage.
   Use the selection trace to distinguish detector misses from rejected
   candidates. Rerun established clips and other people and views. Check that
   measured visibility, peak speed and annotated landing timing do not regress.
   For fast-motion fixtures, check whether the peak speed stays within 5% and
   the peak and landing timestamps stay within one native frame of the
   comparison peak or annotated contact, respectively.
   If a changed peak is tied to a previously mislabeled or missing observation,
   report the full peak and the comparison on the independently verified interval.
