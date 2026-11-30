# pipeline — 영상 → 레퍼런스 골격 스트림

## Mac에서 지지발을 고정한 아바타 재생 비교

정지 카메라가 똑바로 촬영한 영상의 저장 관절, 앱에서 내보낸 재생 행렬, 동일한 선수 GLB를 사용한다.
아래처럼 접지 시각과 발을 지정하면 자동으로 찾은 접지 후보 중 그 한 구간만 바꾼다.
입력 영상이나 수동 픽셀 표시는 읽지 않는다.

```sh
python3 pipeline/ground_playback.py /tmp/serve/raw /tmp/serve/raw-playback.json \
  app/app/src/main/assets/athlete.glb /tmp/serve/landing --support LeftFoot --at-us 3900000
```

`grounded-playback.json`을 기존 재생 파일과 같은 카메라로 비교할 수 있다.
`grounding-report.json`에는 glTF 미터 단위로 신발 밑창의 기준점, 원래 위치, 보정 위치,
골반 이동량과 다리 IK 적용 강도가 들어 있다. `--root-only`를 지정하면 골반 이동만 적용한
중간 결과가 나온다. 발끝·뒤꿈치의 화면 관측에서 지지 여부를 추정하며, 실제 코트의 높이와
선수의 절대 위치는 이 데이터로 측정할 수 없다.

## Mac에서 저장된 관절 재생 데이터 보정

`refine_motion.py`는 영상 파일 없이 동작한다. 입력 디렉터리에 앱에서 생성한 `index.json`과
해당 `chunk-*.json`을 함께 둔다. Python 3와 NumPy가 필요하다. 출력 위치는 새 디렉터리로 지정한다.

```sh
python3 pipeline/refine_motion.py /tmp/serve/raw /tmp/serve/refined
python3 -m unittest discover -s pipeline -p 'test_refine_motion.py'
```

앱의 관절 청크 형식과 시간축을 유지해 원본과 같은 재생 경로로 비교할 수 있다.
출력의 `refinement-report.json`에는 입력 해시, 보정 시각, 관절 번호, 적용한 변위(미터)가 들어 있다.
화면 관측점과 검출 신뢰도는 보존된다. 보정 결과는 재생용 추정치다.

- 팔·다리 뼈의 깊이가 짧게 튈 때 앞뒤 관측과 화면상의 방향 변화를 함께 확인한다.
- 발목·뒤꿈치·발끝이 화면에서 안정적인 구간에서는 낮은 쪽 발의 단발성 깊이 이상치를 점검한다.
  단일 시점의 골반 기준 좌표만으로 실제 지면 접촉이나 코트 위 절대 위치를 확인할 수 없다.
- 강하게 관측된 손목이 몸통과 다리로 추정한 투영에서 연속으로 벗어나면, 해당 팔꿈치에서도
  투영이 유효한지 확인한 뒤 손목과 손가락의 월드 XY를 함께 조정한다. 카메라 보정값이 없는 영상에는
  이 투영이 근사치이므로 작은 이동량만 허용한다.

레퍼런스("정답지") 후보를 만드는 오프라인 파이프라인. 앱 카메라(F2) 완성과 무관하게 동작한다.

```
영상 ─▶ extract_pose.py ─▶ landmarks.json ─▶ :core-stream buildStream ─▶ stream.json
        (MediaPipe 33)                        (앱과 같은 빌더)            │
                                                                          ▼
                                                        cmd/validate (INV-1..8) ─▶ cmd/seed
```

**설계 원칙 — 계약 구현체를 늘리지 않는다.** Python 은 랜드마크 추출만 하고, 스트림 조립은
앱과 동일한 `SkeletonStreamBuilder`(Kotlin), 검증은 `cmd/validate`(Go) 하나로 통일한다.
계약 구현이 갈라지면 앱·서버·파이프라인이 서로 다른 데이터를 "유효"하다고 판단하게 된다.

## 설치 (1회)

```bash
python3 -m venv .venv-pipeline
.venv-pipeline/bin/pip install mediapipe opencv-python

mkdir -p pipeline/models
curl -L -o pipeline/models/pose_landmarker_full.task \
  "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_full/float16/latest/pose_landmarker_full.task"
```

`.venv-pipeline/` 과 `models/*.task`(9MB 바이너리)는 gitignore 대상이다.

## 사용

```bash
# 전체 흐름 (추출 → 조립 → 검증)
.harness/runners/extract-reference.sh coach_forehand.mp4

# 스윙 구간만 (편집 컷을 피해 좁힐 때)
.harness/runners/extract-reference.sh coach_forehand.mp4 12.0 14.5
```

## 품질 리포트 읽는 법

추출기가 내는 수치가 레퍼런스로 쓸 만한지 판정하는 근거다.

| 항목 | 의미 · 판단 |
| --- | --- |
| `인물검출` / `스캔` | 낮으면 인물이 잘렸거나 너무 멀다 |
| `토폴로지불완전` | 33개 미만 프레임. 계약 INV-4 를 만족 못 해 버려진다 |
| `채택률` | 실질 수율. 낮으면 구간·앵글을 바꾼다 |
| `평균 visibility` | 낮으면(<0.7) 가림·흐림이 많아 신뢰도가 낮다 |
| **`불연속(편집 컷 의심)`** | **한 스윙이 컷을 넘어가면 계약은 통과해도 쓸모없다.** 반드시 구간을 좁힌다 |

## 권리 근거는 필수다

레퍼런스는 타인의 자세를 제품의 기준으로 쓰는 자산이다. 등록 시 **권리 근거**(자체 촬영 /
명시적 허락 / CC 라이선스)를 함께 기록한다 — 근거 없는 레퍼런스는 등록하지 않는다.
허락받은 영상이라면 **원본 파일을 직접 받는 편이 낫다**: 플랫폼 재인코딩·편집 컷이 없어
수율과 품질이 올라가고, 플랫폼 약관 문제도 생기지 않는다.

## 한계 (2026-07-30)

- **실영상 검증 미완** — 조립·검증(후반부)과 실패 경로는 확인했지만, 실제 사람이 나오는
  영상으로 추출 품질을 측정한 적이 없다. 첫 실영상에서 채택률·visibility 기준선을 잡아야 한다.
- 단일 인물(`num_poses=1`) 고정. 코치+수강생이 함께 나오는 구간은 레퍼런스로 쓰지 않는다.
- `capture.source` 는 계약 열거값이 `{on_device, tracking_camera}` 뿐이라 영상 추출 소스를
  정확히 표기할 값이 없다 — 계약 소유자와 합의 필요 (현재는 앱과 동일 파이프라인 가정).

### Mac 서브 라켓 재구성

`detect_racket.py VIDEO RAW_JOINT_DIRECTORY MODEL OUTPUT.jsonl`는 원래 영상의 해시와 길이를 확인하고 선수의 손 주변에서 라켓을 찾는다. 이 실험은 Python 3.11, MediaPipe 0.10.21, NumPy, ffmpeg/ffprobe와 앱의 `efficientdet_lite0_int8.tflite`를 사용했다. 결과는 30Hz에서 선택한 원본 PTS, 픽셀 박스, 점수, 근접한 손 후보이다. 두 손이 가까우면 후보는 실제 쥔 손과 다를 수 있다.

`racket_track.py`는 원본에서 표시한 손잡이·헤드 중심과 가림 구간을 시간축에 맞춘다. `racket_face.py TRACK.json SPANS.json FACE.json`는 일부 장면의 테두리 너비로 화면에 보일 면의 기울기 크기를 정한다. 깊이를 알 수 없어 축은 영상 평면에 놓고, 기울기의 부호는 하나의 표시 방향을 선택했다. 근거가 없는 시점에서는 라켓을 숨긴다. [서브 실험의 비교 기준](../.harness/solutions/2026-11-16-serve-stance-and-racket.md)
