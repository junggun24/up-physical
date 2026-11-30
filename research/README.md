# Independent motion research

영상의 2D 관측에서 3D 동작을 복원하는 시간 모델을 무작위 가중치부터 학습하는 연구 도구다.
현재 앱·서버와 분리되어 있다. 공개 실영상에서 2D 추출, 자체 3D 추정과 캐릭터 재생을 연결했다.
실내 연구 벤치마크 결과가 있으며 일반 영상의 깊이 정확도와 테니스·상용 품질은 미검증이다.
아래 명령은 저장소 루트에서 실행한다. 추가 결제나 자동 네트워크 호출은 없다.

## 2026-11-30 걷기 및 깊이 평가

GPJATK 사선 보행에서 앱 검출 2D와 모션캡처 기준 2D를 비교했다. 앱 검출 입력의 발목 깊이 평균 절대 오차는 P16-S3에서 42.76→34.70mm, P16-S4에서 45.59→36.52mm였다. 다른 참가자의 평가와 발 떼기 결과는 [GPJATK 보행 실험](../.harness/solutions/2026-11-30-calibrated-gait-progress.md)에 있다.
빠른 동작과 가림의 새 영상에서 150mm 정확도 90%는 아직 실증되지 않았다. [빠른 동작과 가림 평가](../.harness/solutions/2026-11-24-fast-occluded-joint-fusion.md)

## 2026-11-23 카메라 보정 기반 자체 시간 모델

같은 S8 영상 600프레임을 비교했다. 기존 연구 모델과 공통으로 반환한 프레임에서
3D 관절 오차는 278.3→184.7mm, 속도 오차는 0.720→0.522m/s였다.
테니스·기기·배포 평가를 위한 기준과 실험 재현 명령은 [카메라 보정 기반 복원 기록](../.harness/wiki/calibrated-temporal-lifting.md)을 참조한다.

## 이전: 바닥 입력 수정·6인 재학습·새 S8 검증 —3D 품질 실패

실제 바닥 자세 검출을 개선하고 TRAIN S1..S6 12,800frame·VAL S7 600으로 MacCPU12,000step/663.422초 학습했다. 선택9,000step은 VAL220.777mm의 **진단용**이며 품질 기준을 통과하지 않았다. 선택 후 새S8 primary600과 사전 등록 floor150을 별도로 검증했다. 이후 튜닝하지 않았고 앱/서버/기존 default로 승격하지 않았다.

| 같은 미사용 영상 | 이전→새 반환 | 공통 point 가중 관절 오차 이전→새 | 전체native PCK150 이전→새 |
| --- | ---: | ---: | ---: |
| primary600 | 566→575/600 | 241.0→276.0mm, 공통566frame | 36.83→32.88% |
| 별도floor150 | 142→150/150 | 539.7→512.5mm, 공통142frame | .76→10.24% |

Primary 정확도는 악화했고, floor도 실제 prone를 standing처럼 복원했다. PCK는 누락을 실패로 세는 전체 GT 분모이며 조건부 오차와 구분한다. 두 전체 pipeline 비교로 한 요소의 인과 효과를 주장하지 않는다. Controlled seen floor 입력 S3 53→116/130·S5 10→137/150과 negative0은 실제 입력 개선이며3D 성공 보증이 아니다. MediaPipe/YOLOX는2D frontend로만 사용하며 외부3D 교사/image.z/world3D는 쓰지 않았다.

[최종결과·제한·재현명령](../.harness/wiki/floor-expanded-motion.md), [미사용floor비교영상](runs/floor-expanded-motion-mac-v1/final-S8-paired-test/supplemental-floor/source-render-separate-supplement-v1/S8-separate-floor-source-GT-old-new.mp4), [의자동작비교](runs/floor-expanded-motion-mac-v1/final-S8-paired-test/source-render-paired-v2/S8-Seq1-cam0-q3.mp4), [실제1024스쿼트](runs/floor-expanded-general-resolution-public-api-v1/squat-native1024x576/RGB-crop-own3D-front-side.mp4).

### 새 진단용 frozen API 실행

기존 환경에서 실행한다. cache/output은 아직 존재하지 않는 디렉터리여야 한다.

```sh
cd '/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab'
PYTHONPATH=. .venv-motion/bin/python - <<'PYCODE'
import torch
from research.motion_lab.floor_motion_pipeline import load_floor_motion_pipeline

torch.set_num_threads(2)
pipeline = load_floor_motion_pipeline(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/floor-expanded-motion-mac-v1/frozen-pipeline",
    device="cpu",
)
result = pipeline.predict_video(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/video-squat/player/video.mp4",
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-floor-squat-cache",
    output_dir="/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-floor-squat-output",
)
print(result["prediction_3d"].shape)
print(int(result["prediction_valid_mask"].sum()))
PYCODE
```

실제1024/640 영상에서300/300 반환과 같은 PTS를 확인했지만, squat 깊이와 옆으로 뻗은 다리는 여전히 부정확했다. 해상도 간 예측 차이 평균3.492mm는 GT 오차가 아니다. 한 사람·upright/SAR1/native각변16..4096·자동 구간1..2048frame을 지원하며 회전 metadata/비정방pixel은 거부한다. 현재 missing은 false mask/NaN이다. 출력은 root-relative17joint/metres로 skin/twist/손 방향/전역 이동을 검증하지 않았다.

**이번 자료와 학습 weights는 비상업 연구 전용이며 상용 이용할 수 없다.** 같은 연구실의 새 S8 사람 검증이며 임의 환경의 일반화 증명이 아니다. 독립 raw GT 재점수와 old/new public CPU 재현 차이0,136source SHA 동일, Python323/Go 필수 gate 통과를 기록했다. 최초 외부 ffprobe SIGABRT 실패와 isolated/전체 재통과 로그도 보존했다. 기능 검사 통과와3D 품질 실패를 분리한다.

## 이전: 동적 인물 입력·3명 학습·새 사람 검증 — 품질 기준 실패

고정2048 crop 대신 실제 영상의 인물을 따라가는 MediaPipe image2D frontend와
자체299,361 parameter RGB+2D temporal/FK 모델을 연결했다. MP image.z/world3D·외부3D
교사는 사용하지 않는다. TRAIN S1/S2/S3 4,800프레임, VAL S4 500, 최종 S5 1,000을
사전에 분리했고,4개 시간 구간의 여러 동작을 사용했다(공식 동작 class 라벨 없음).

Mac CPU에서6,000step·370.964초 학습했다. VAL에서 선택된 step2,000은225.4mm로
사전 품질 기준을 통과하지 못한 **진단용** checkpoint다. 동결 후 S5는 한 번만 평가했다.

| 새 S5 구간 | 예측 반환 | 조건부 관절 오차 | 같은 point의 TRAIN 평균 | 결과 |
| --- | ---: | ---: | ---: | --- |
| q1 걷기·회전 | 250/250 | 194.3mm | 246.1mm | 깊이·평면 기준·속도 실패 |
| q2 바닥·일어서기 | 110/250 | 138.9mm | 173.3mm | 관측44%·속도·부분 동작 실패 |
| q3 의자·숙임 | 250/250 | 144.1mm | 280.8mm | 속도·후반 팔 실패 |
| q4 쪼그림·균형 | 250/250 | 175.4mm | 239.1mm | 속도 실패 |

조건부 clip 평균은163.2mm지만 전체1,000개 중860개에만 pose를 반환했다.
q2의138.9mm는 누락140개를 포함한 전체 동작의 정확도가 아니다. 실제 보이는 pushup
자세를 놓쳤으며,4구간 모두 속도 오차 기준에 실패했다. 정지 붕괴를 줄이고 입력 지원을
넓혔지만 **고품질3D 일반화가 해결됐다고 할 수 없다.** S5를 본 뒤 재학습하지 않았다.

[상세 결과·한계](../.harness/wiki/tracked-multisubject-motion.md),
[S5 걷기 영상](runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q1.mp4),
[S5 바닥 자세 누락 영상](runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q2.mp4),
[실제 스쿼트 입력 영상](runs/tracked-general-resolution-public-api-v2/squat-native1024x576/RGB-crop-own3D-front-side.mp4)을 참고한다.
독립 raw MAT 재채점·전체4clip CPU cache 재추론은 저장 결과와 차이0이었다.
당시 Python280개·skip0 및 Go build/vet/test/fixture를 통과했다. 기능 검증과3D 품질 판정은 별개다.

### 동결된 public video API 실행

기존 `.venv-motion` 환경에서 저장소 루트 기준으로 실행한다. cache/output 경로는 아직
없는 새 디렉터리를 사용한다. 이 예시는 실제 실행한 것과 같은 native1024×576 자료다.

```sh
cd '/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab'
PYTHONPATH=. .venv-motion/bin/python - <<'PY'
import torch
from research.motion_lab.tracked_motion_pipeline import load_tracked_motion_pipeline

torch.set_num_threads(2)
pipeline = load_tracked_motion_pipeline(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/tracked-motion-temporal-coherent-mac-v3/frozen-pipeline",
    device="cpu",
)
result = pipeline.predict_video(
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/video-squat/player/video.mp4",
    "/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-tracked-squat-cache",
    output_dir="/Users/changsoft/Documents/ChatGPT/춉/up-physical-motion-lab/research/runs/my-tracked-squat-output",
)
print(result["prediction_3d"].shape)  # [native_frames,17,3]
print(int(result["prediction_valid_mask"].sum()))
PY
```

출력은 TRAIN 고정 신체 길이의 pelvis-relative metres다. 현재 missing/문맥 부족은
`prediction_valid_mask=False`·3D NaN이며, 그럴듯한 정지 캐릭터로 채우지 않는다.
몸의 전역 이동 경로·bone 축 twist·손 방향·skin character 품질을 검증한 출력은 아니다.
한 인물을 추적하며 여러 사람의 identity reID는 지원하지 않는다.
upright·SAR1·native 각변16..4096px를 지원하고 회전 metadata/non-unitSAR는 명시적으로 거부한다.
자동 처리 구간은 최대2,048프레임이며 긴 영상은 `source_frame_indices`로 연속 구간을 지정한다.

실제1024×576·640×360 스쿼트는 각각300/300 반환했고, 같은 frame/PTS의 예측 차이는
평균3.93mm였다. 이는 resize 민감도이며 GT 정확도가 아니다.322×240 CMU 걷기는
154개 중74개를 반환하고 확인된 빈 화면80..153은 모두 null이었다.
실제 deep/side-leg 스쿼트의3D는 여전히 부정확했다. MPI 자료/학습 가중치는 **비상업 연구 전용**이다.
이전 E2와 원본 자료는 보존했다. 아래는 과거 실험 기록이다.

## 이전 E2 검증: 미학습 실제 영상에서 실패

E2를 바꾸지 않고 각239개 새 프레임을 실제로 검사했다.

| 미사용 분할 | E2 평균 오차 | 원래 train mean 오차 | 움직임 비율 |
| --- | ---: | ---: | ---: |
| S1 같은 촬영의 다른 시간 | 424.0mm | 339.1mm | 32.8% |
| S2 다른 사람·촬영 | 257.5mm | 239.9mm | 21.5% |

**두 분할 모두 실패했다.** S1은 고정 crop이 인물을 놓치고, S2는 점수 대상 팔다리 관절이
모두 안에 있어도 잘못된 팔 올림/다리 자세에 머물렀다. 기존42.9mm는 학습 재현 값이다.
일반 실영상 복원이 해결된 모델로 사용할 수 없다. 기존 스쿼트1024×576·걷기322×240은
native2048×2048 계약 위반으로 거부돼, 해당 영상의3D 정확도를 측정한 것으로 세지 않는다.

[미사용 검증 기록](../.harness/wiki/rgb-recovery-unseen-evaluation.md),
[S1 실제 비교 영상](runs/rgb-unseen-s1-temporal-v1/frozen-e2-unseen.mp4),
[S2 실제 비교 영상](runs/rgb-unseen-s2-person-v1/frozen-e2-unseen.mp4)을 참고한다.
재학습·ROI·품질 규칙·신체 비율·시간 보정은 하지 않았고 원본 E2를 보존했다.

## 학습 재현 기록: RGB 평균 자세 붕괴 회복 E2

기존 MPI 자료·라벨·239개 학습 프레임을 유지한 채 입력을 고쳤다. 전체 영상96px 대신
원본 RGB의 고정 인물 영역을 먼저 잘라96px로 줄이고, 거의 흰 프레임은 같은5프레임 안의
유효 RGB 문맥으로 복구한다. 모델·optimizer·loss를 유지한 비교다.

같은 학습 촬영의 평균 관절 오차는 **234.1→42.9mm**, 목표 대비 움직임은69.16%다.
속도·팔/다리/동작 변화의 사전 기준과 저장 CPU 재추론도 통과했다. 고정 ROI의 이 촬영
재현 결과이며 후속 미사용 평가는 위 기록처럼 실패했다. 상용 품질 주장은 없고 연구 조건은 유지한다.

`native_window`를 시간순 native uint8 RGB `[5,2048,2048,3]` 배열로 준비해 호출한다.

```python
from research.motion_lab.rgb_quality import load_rgb_quality_bundle

predictor = load_rgb_quality_bundle(
    "research/runs/rgb-recovery-e2-rgb-quality-mac-v1", device="cpu"
)
result = predictor.predict_native_rgb_with_quality(native_window)
# result["prediction_3d"]: CPU [5,17,3], pelvis-relative metres
# result["rgb_quality"]: RGB-only quality flags and interpolation details
```

잘못된 해상도·전처리/가중치/code hash와5개 전부 불량인 입력은 거부한다.
[원인·동결 비교·결과](../.harness/wiki/rgb-mean-pose-recovery.md),
[원래 E0와 선택 E2 직접 비교 영상](runs/rgb-recovery-e2-rgb-quality-mac-v1/final-e0-vs-e2.mp4),
[짧은 비교 그림](runs/rgb-recovery-e2-rgb-quality-mac-v1/compact-contactsheet.jpg)을 참고한다.
이하 초기 MPI 실패·이전 데이터 실험은 보존한 과거 기록이다.

## 다른 정합 자료로 다시 학습

2026 HUM4D를 제외하고 새로운 자료를 별도로 조사·확보했다. 사용자의 추가 허용으로
비상업 연구 자료도 사용할 수 있으며, 해당 조건은 데이터·가중치에 유지한다.
다중 카메라 마커리스 재구성 벤치마크인 MPI-INF-3DHP를 주 실험으로,
Thermal-IM은 추정 라벨 비교로 분리한다. MPI도 광학 마커 측정 정답은 아니다.

MPI-INF-3DHP는 공식 카메라와 실제 RGB·관절의 대응을 검수하고 Mac MPS1,200step·86.49초
학습했다. **현재 작은 모델은 재현 품질 기준에 실패했다.** 같은 학습 촬영에서 평균 관절
오차234.1mm로 정적 평균214.1mm보다 나쁘고, 목표 대비 움직임 크기도16.15%다.
자료 정합 확인과 모델 학습 실행을 완료했지만 3D 복원 품질을 개선했다고 주장하지 않는다.
저장 체크포인트의 별도 CPU 재추론과 실제 RGB·원본 라벨·예측 비교 영상을 확인했다.
검수240프레임 중 창 stride2의 실제 평가 대상은239프레임이며, 전부 같은 학습 촬영이다.

Thermal-IM은 공식 BSD-3-Clause의 실제 RGB330프레임으로 Mac MPS1,200step·81.91초
학습을 완료했다. 학습 torso 길이 대비 평균 오차13.99%(정적 평균29.54%),
목표 대비 움직임 크기69.16%이며 별도 CPU 저장 가중치 재추론도 확인했다.
서기/앉기 변화는 따라가지만 상체 숙임과 팔 자세가 부정확하고, 미사용 평가는 없다.
3D는 게시자의 추정 라벨이며 물리 단위도 명시되지 않아 mm 정확도로 주장하지 않는다.

```sh
.venv-motion/bin/python -m research.motion_lab.thermal_im \
  research/data/thermal_im/source/subset-visible-prefix-v1.json \
  --output research/runs/thermal-im-source-audit-new.json
```

이 명령은 이미 확보한 로컬 원본의 해시·현재 프레임·카메라 출처 일관성을 다시 검사한다.
독립 수작업 정합 gate로 승격하지 않는다. 원본 검수·추정 라벨의 한계·실제 학습 근거는
[다른 자료의 정합·학습 기록](../.harness/wiki/aligned-alternative-rgb-training.md)에 있다.

## HUM4D 프레임·카메라 정합과 재학습 차단

추가 원본 조사에서 기존 jump RGB 첫64개는 대부분 정적인 T-pose였고, 게시된3D 변화와
물리적으로 같은 시각이라고 검증하지 못했음을 확인했다. 원본 PKL 단위 변환·Run 마지막12행
삭제는 확인했지만 실제 FPS·카메라 시계·모캡 월드 등록은 해결하지 못했다.
고정 카메라/시간 후보를 새 확인 픽셀에서 검사했으며 p95 약98px(검출2D)·134px(AI 주석)로
사전 기준을 통과하지 못했다. **이번 정합 수정과 실제 재학습은 완료하지 않았다.**

새 `hum4d_retrain_guard`는 저장된 통과 플래그 대신 원본·주석에서 오차와 전역 픽셀 분리,
고정 후보·해시를 다시 확인한다. 실패하면 trainer callback 전에 거부한다.

```sh
.venv-motion/bin/python -m research.motion_lab.hum4d_retrain_guard \
  research/runs/hum4d-registration-retrain-guard-v1/review.json \
  --output research/runs/hum4d-registration-retrain-guard-v1/decision-new.json
```

현재 exit1은 의도한 차단 결과다. [정합 조사·결과](../.harness/wiki/hum4d-registration.md)와
[필요한 원본 정보 초안](../.harness/plans/2026-11-17-hum4d-author-questions.md)을 참고한다.
아래 기존 공개 자료 학습 명령은 역사적 진단의 재현용이며, 정합을 고친 새 학습 절차가 아니다.

## 무료 실제 RGB 자료의 작은 학습 진단

[HUM4D 공식 페이지](https://parkyeeun23.github.io/HUM4D/)의 CC BY 4.0 공개 자료에서 실제
점프·제자리 달리기 RGB 128프레임과 게시자가 제공한 SMPL-retargeted numeric `joints24`를
확보했다. 별도 SMPL 신체 모델이나 사전 학습 가중치는 사용하지 않는다.
`public_rgb_data`는 원본 NPZ의 이미지 파일명·인덱스·시각·파일 해시 대응을 검사한다.
NPZ object 메타데이터는 pickle opcode의 문자만 읽고 Python 객체를 실행하지 않는다.

**완전한 기하 정합은 미검증이다.** 공개 보정에서 MoCap 월드→RGB 카메라 외부 파라미터와
이미지 크기 차이의 근거를 확보하지 못했다. 따라서 기존 `paired_capture` 통과 자료로
등록하지 않고, 명시적으로 허용한 학습 재현 진단에만 사용한다. `reproduction_only`는
미사용 인물·촬영 평가를 실행하지 않으며 결과를 일반화 정확도로 보고하지 않는다.

```sh
.venv-motion/bin/python -m research.motion_lab.public_rgb_data \
  research/data/raw/hum4d/single-person-subset-v1.json \
  --output research/runs/hum4d-audit-new/report.json

.venv-motion/bin/python -m research.motion_lab.rgb_training \
  --published-manifest research/data/raw/hum4d/single-person-subset-v1.json \
  --allow-published-dataset --evaluation-protocol reproduction_only \
  --output research/runs/hum4d-rgb-new --device mps \
  --image-side 64 --window-size 5 --batch-size 8 --channels 16 \
  --steps 1000 --max-seconds 180
```

이 명령은 로컬에 준비한 원본과 subset manifest를 사용하며 다운로드하지 않는다.
출력 폴더는 새로 지정한다. 자료 출처·제한·실제 학습 결과는
[무료 실제 RGB 학습 기록](../.harness/wiki/free-real-rgb-training.md)에 남긴다.

## 독자 RGB 엔진 재구축 준비

[재구축 계획](../.harness/plans/2026-11-17-independent-rgb-motion-rebuild.md)에 따라
고정 골격·회전 FK와 촬영 manifest 검증기를 별도로 추가했다. 기존 TCN을 교체하지 않는다.
새 디코더의 모캡 맞춤은 **정답 3D를 사용하는 표현력 검사**다. 실제 RGB 복원 성능 향상이 아니다.
실행 결과·제약은 [기반 검증 기록](../.harness/wiki/structured-motion-foundation.md)에 있다.

```sh
.venv-motion/bin/python -m research.motion_lab.structured_fit \
  --sequence research/data/processed/v2/cmu-02-01.json \
  --output research/runs/structured-foundation-walk-new/fit.json \
  --device mps --steps 400 --max-seconds 45 --max-frames 90

.venv-motion/bin/python -m research.motion_lab.capture_manifest \
  research/data/capture-manifest-existing-v1.json
```

기존 CMU inventory는 모캡3개만 포함하며 완전한 정합 검수를 통과한 RGB·3D 쌍은0개다.
`capture_manifest`에 `--require-ready`를 붙이면 현 자료를 의도대로 거부한다(exit1).
`metadata_ready`는 입력 메타데이터·파일 해시 검사이며 실제 정합이나 법적 권리의 승인이 아니다.
inventory와 결과는 로컬 데이터 경로에 보존하며, 새 clone에서는 촬영 manifest를 직접 준비해야 한다.

## RGB·3D 정합 검사와 학습용 로더

[정합·로더 계획](../.harness/plans/2026-11-17-rgb-3d-alignment-loader.md)에 따라
실제 디코딩 PTS·시계 변환·교정·관절 정의·마스크를 검사하는 `paired_capture`와
시간 창 Dataset `RGBPoseDataset`을 추가했다. 전체 manifest의 분할 누수를 먼저 검사하고,
영상 resize와 같은 픽셀 중심 변환을 카메라 K·2D 주석에도 적용한다.
초기 지원은 upright SDR·정사각 픽셀·왜곡을 제거한 고정 핀홀 영상이다.

```sh
.venv-motion/bin/python -m research.motion_lab.paired_demo \
  --output research/runs/rgb-pairing-demo-new

.venv-motion/bin/python -m research.motion_lab.paired_capture \
  research/runs/rgb-pairing-demo-new/clean/paired-capture.json \
  --allow-synthetic --output research/runs/rgb-pairing-demo-new/recheck.json
```

출력 경로는 매번 새로 지정한다. 직접 작성한 합성 영상으로 12개의 가변 간격 원본 PTS를
보존하고 RGB 배치 `[2,3,3,48,48]`·3D 배치를 읽었다. 잘못된 동기화·카메라 이동은 거부됐다.
이것은 CPU 데이터 경로 검사이며 실제 촬영 정합·새 영상 3D 정확도·GPU 학습 성능의 증거가 아니다.
완전한 실측 정합 gate를 통과한 RGB·3D 쌍은 아직0개이며 합성 자료는 명시적 opt-in과 `measured_training_ready=false`를 유지한다.
초기 로더는 짧은 영상의 RGB와 단일 float32 창 크기를 제한해 CPU 메모리에 보관한다.
대규모 스트리밍·다중 worker/배치 전체 메모리는 별도 작업이다.
계약·촬영 자료 준비·최종 실행 결과는 [정합 기록](../.harness/wiki/rgb-3d-pairing.md)에 있다.

**최신 실영상 결과:** 학습하지 않은 스쿼트·걷기 촬영분을 고정 모델로 검사했다.
입력 2D 검출 좌표와의 일관성은 높았지만, 원시 3D의 뼈 길이가 불안정했다.
스쿼트의 오른쪽 허벅지 추정 길이는 최장/최단 5.70배 차이 났다. 현재 실영상 3D 복원은 안정적이지 않다.
비교 재생기는 스쿼트 `http://127.0.0.1:8791/`, 걷기 `http://127.0.0.1:8792/`다.

**모캡 재현 v2:** 관절 정의·학습을 수정한 뒤 학습한 모캡3동작의 골반 기준 재현 기준을 통과했다.
실제 영상 일반화는 미검증이다. 소수 동작 비교 재생기는 `http://127.0.0.1:8790/`에서 실행한다.

**2026-11-17 품질 실패 확인:** 기존 200 step TCN은 실제 영상에서 평균 자세에 가깝게
붕괴했다. 어깨 폭 평균 약 1.8cm, 영상의 골반 상대 2D 움직임 크기 유지율 약 6%다.
재생 기능 통과를 동작 복원 품질 통과로 해석하면 안 된다. 원시 출력은 실패 자료로 보존한다.

별도 `constrain` 실험은 2D 관측·가정 뼈 길이·시간 제약을 결합한다. 순수 TCN의 개선이나
측정된 깊이가 아니다. 관측에 맞춘 결과라 재투영 오차가 작아도 실제 3D 정확도를 증명하지 못한다.
관련 원인은 `.harness/solutions/2026-11-17-tcn-mean-pose-collapse.md`에 기록했다.

```sh
.venv-motion/bin/python -m research.motion_lab constrain \
  --reconstruction research/runs/video-squat/reconstruction-final.json \
  --observations research/runs/video-squat/observations.json \
  --output research/runs/video-squat/reconstruction-constrained-final.json \
  --steps 800 --max-seconds 30
```

순수 모델/제약 결합 결과의 골격 붕괴·2D 움직임 진단은
`research.motion_lab.quality.audit_reconstruction(observations, reconstruction)`을 사용한다.
`passed`는 임의의 붕괴 경보에 걸리지 않았다는 뜻이며 실제 깊이 정확도 인증이 아니다.
브라우저 검사는 `review.mjs URL OUTPUT [passed|failed|any]`로 기능 검사와 진단 상태를 분리한다.

## 현재 구현 범위

- 명시적인 17관절·미터·마이크로초·결측 마스크·출처 계약.
- 로컬 CMU 원본 ASF/AMC를 순기구학으로 변환하고 가상 카메라에 투영.
- 임의 초기화한 작은 비인과 TCN: `2D xy + confidence + observed + delta_seconds → 골반 기준 3D`.
- CPU/CUDA/MPS 장치 선택, 짧은 학습, source 분리 검증, 체크포인트 재개와 결과 JSON.
- 장치·단위·학습 출처를 기록하며 요청한 GPU가 없으면 실패한다. `auto`는 실제 선택한 장치를 보고한다.
- MediaPipe 등 추정 모델 출력은 독립된 3D 학습 정답으로 받지 않는다.
- 실제 로컬 영상의 image landmark만 추출해 자체 체크포인트에 입력하고, 원본과 같은 시각에 중립 GLB 캐릭터로 재생한다.

17관절은 `motion_lab.data.JOINT_NAMES`에 고정한다. 세계 좌표는 오른손 좌표계,
X-right/Y-up/Z-forward이며 투영 카메라는 +Z 깊이와 위쪽 양수 y를 사용한다.
화면의 아래쪽 양수 픽셀 좌표와 혼동하지 않는다. 신체 전체 이동과 절대 척도 복원은 이번 모델의 목표가 아니다.

## Mac 환경

시스템 Python과 기존 앱 환경을 변경하지 않고 별도 환경을 만든다.

```sh
python3.11 -m venv .venv-motion
.venv-motion/bin/python -m pip install --no-cache-dir -r research/requirements-motion-lab.txt
.venv-motion/bin/python -m research.motion_lab doctor --device cpu
.venv-motion/bin/python -m research.motion_lab doctor --device mps
```

확인한 Mac은 M1 Pro GPU 16코어·메모리 16GB다. Python 3.11.15 / PyTorch 2.6.0 /
NumPy 1.26.4에서 작은 MPS forward/backward를 확인했다. 제한된 실행 환경에서는
MPS 장치가 보이지 않을 수 있다. 실제 장치 접근이 가능한 프로세스에서 다시 검사하되,
CPU 대체 실행을 GPU 학습으로 보고하지 않는다. MPS peak 메모리는 제공하지 못하면 `null`로 남긴다.

1080 PC의 OS·드라이버·VRAM은 아직 확인하지 않았다. 그 PC에는 Pascal을 지원하는
PyTorch/CUDA 빌드를 선택한 뒤 `doctor --device cuda`를 실행한다. Mac용 환경 고정 파일을
NVIDIA GPU 호환성 검증으로 간주하지 않는다. 설정된 경우 같은 CLI를 SSH로 실행할 수 있다.

## 실제 영상에서 캐릭터까지

Mac의 기존 격리 환경에 무료 영상 의존성을 추가하고 로컬 뷰어 도구를 준비한다.
PyAV 16.0.1의 이번 Mac wheel은 macOS 14 이상이다. 새로운 PC의 호환성은 별도 확인한다.

```sh
.venv-motion/bin/python -m pip install --only-binary=:all: --no-cache-dir -r research/requirements-video.txt
npm install --prefix research/viewer --ignore-scripts --no-audit --no-fund
```

다음 파일은 Git에 포함하지 않는 로컬 입력이다. 이번 실행에서는 기존 앱의 공개 샘플과
중립 자산을 복사했다. 새 checkout에서는 직접 준비해야 한다.

- `research/data/video/full-body-motion.mp4`: DVIDS Lateral Squat Wave의 10초 발췌.
  기존 앱 `assets/samples/NOTICE.txt`에 출처·public-domain 안내가 있다.
- `research/data/models/pose_landmarker_full.task`: 공식 MediaPipe Full 모델.
  이번 SHA-256은 `5134a3aad27a58b93da0088d431f366da362b44e3ccfbe3462b3827a839011b1`.
- `research/data/assets/athlete.glb`: 기존 CC0 MakeHuman 기반 Court Athlete.
  모델 출처는 기존 `pipeline/athlete.md`에 있으며 라켓·수동 서브 보정은 사용하지 않는다.
- `research/runs/mac-final-resumed/checkpoint.pt`: 자체 학습한 200 step 체크포인트.

```sh
MPLCONFIGDIR=research/data/matplotlib-cache .venv-motion/bin/python -m research.motion_lab extract2d \
  --video research/data/video/full-body-motion.mp4 \
  --model research/data/models/pose_landmarker_full.task \
  --duration-seconds 10 --max-fps 30 \
  --output research/runs/video-squat/observations.json

.venv-motion/bin/python -m research.motion_lab reconstruct \
  --observations research/runs/video-squat/observations.json \
  --checkpoint research/runs/mac-final-resumed/checkpoint.pt \
  --device mps --output research/runs/video-squat/reconstruction-final.json

.venv-motion/bin/python -m research.motion_lab build-player \
  --reconstruction research/runs/video-squat/reconstruction-final.json \
  --observations research/runs/video-squat/observations.json \
  --video research/data/video/full-body-motion.mp4 \
  --output research/runs/video-squat/player-final

.venv-motion/bin/python -m research.motion_lab serve-player \
  --directory research/runs/video-squat/player-final --port 8788
```

기존 출력은 덮어쓰지 않는다. 재실행할 때는 새 출력 파일/폴더를 사용한다.
재생 주소는 **http://127.0.0.1:8788/** 이다. Host 검사 때문에 `localhost` 별칭은 사용하지 않는다.
일반 `python -m http.server`는 영상 Range 요청을 처리하지 않아 탐색이 실패할 수 있으므로
전용 `serve-player`를 사용한다. 서버는 loopback에만 바인딩하며 업로드·경로 탈출·외부 Host/Origin을 거부한다.
플레이어·영상·Three.js·GLB는 이 폴더에서만 읽으며 재생 중 외부 요청은 없다.

추출은 MediaPipe **2D image landmark만** 사용하고 z/world 좌표를 읽지 않는다.
파생 골반/몸통/목/머리는 명시적인 2D 근사점이다. 다인·결측은 관측 마스크로 남긴다.
실제 디코더 PTS를 보존하고 요청 구간이 EOF를 넘거나 HDR·지원하지 않는 회전이면 명확히 실패한다.
추론은 골반 중심·y 반전·초점거리 정규화를 사용한다. `--focal-px` 미지정 시 영상 높이를
초점거리로 가정하고 `metric_scale_known=false`를 기록한다. 미터 척도·깊이를 측정한 결과가 아니다.
완전 결측·관측 부족·긴 공백은 문맥을 끊고 자세를 `null`로 유지한다.

캐릭터는 고정 뼈 길이와 표시용 비틀림으로 구동한다. 골반의 부정확한 좌표축이 몸통을 옆으로
눕히지 않도록 몸통 상방축을 우선하는 표시용 골격 맞춤을 적용한다. 원시 3D 좌표는 변경하지 않는다.
실제 GLB의 8개 팔다리 뼈 방향이 원시 추정 방향과 일치하는지 별도로 검사했다.
손가락·발 접지·라켓·얼굴·전신 이동은 복원하지 않는다.
현재 모델은 적은 모캡 자료로만 학습해 원본과 자세 차이가 크다. 보기에 움직인다는 사실을 정확도 개선으로 해석하지 않는다.

실제 브라우저 검증은 설치된 Chrome으로 실행할 수 있다. 별도 브라우저 다운로드는 없다.

```sh
node research/viewer/review.mjs http://127.0.0.1:8788/ research/runs/video-squat/browser-final
```

이는 헤드리스 SwiftShader의 기능·동기화 검사이며 실제 GPU 렌더 FPS 측정은 아니다.
원본 회전/비제로 시작 PTS는 단위 검사 범위이며 실제 브라우저 실험은 upright SDR 샘플로 수행했다.

### 환경 확인에서 남은 경고

PyAV 14.4는 이 환경에서 소스 빌드와 pkg-config를 요구해 설치가 실패했다. 바이너리 wheel이 있는
16.0.1로 변경했다. `pip check`는 MediaPipe 0.10.21의 내부 WHEEL 메타데이터가 x86_64로 기록돼
arm64에서 unsupported 경고를 반환한다. 메타데이터를 고쳐 통과를 위장하지 않았으며,
실제 arm64 import와 CPU 2D 추출은 성공했다. 이 경고와 다른 장치 호환성은 구분해 기록한다.

## 원본 데이터 준비

CMU 원본의 [이용 안내](https://mocap.cs.cmu.edu/)와 [FAQ](https://mocap.cs.cmu.edu/faqs.php)를
확인하고 출처·이용 근거를 기록한다. 사이트 전체 크롤링이나 가공 데이터 조건의 추정은 하지 않는다.
데이터, 가중치, 실험 로그, 가상환경은 `.gitignore`에 지정된 로컬 경로에 둔다.

이번 실험은 다음 공식 원본 세 파일만 사용한다.

- `https://mocap.cs.cmu.edu/subjects/01/01.asf`
- `https://mocap.cs.cmu.edu/subjects/01/01_01.amc`
- `https://mocap.cs.cmu.edu/subjects/01/01_02.amc`

로컬 위치는 `research/data/raw/cmu/01/`이다. 다운로드할 경우 시스템 curl의 인증서 검증을
유지한다. Python urllib의 인증서 검증 오류를 우회하기 위해 TLS 검증을 끄지 않는다.
원본 해시는 변환 결과 provenance에 기록한다.

```sh
.venv-motion/bin/python -m research.motion_lab import-cmu \
  --asf research/data/raw/cmu/01/01.asf \
  --amc research/data/raw/cmu/01/01_01.amc \
  --fps 120 --source-id cmu-original-01-01 --subject-id cmu-subject-01 \
  --source-url https://mocap.cs.cmu.edu/subjects/01/01_01.amc \
  --license 'CMU original; free for all uses; no direct data resale; https://mocap.cs.cmu.edu/' \
  --output research/data/processed/cmu-01-01.json
```

두 번째 trial은 AMC 파일·source ID·URL·출력 이름의 `01_01`/`01-01`을 `01_02`/`01-02`로
바꾸어 별도 변환한다. 기존 출력 덮어쓰기는 거부한다. `--fps`는 실제 파일의 메타데이터에서
읽은 값이 아니라 사용자가 명시한 시간 해석이다. 이번 실험은 CMU의 120Hz를 사용했고 그 가정을 보존한다.
`length 0.45`는 0.45미터가 아니라 CMU의 인치 기반 규약으로 해석해 `0.0254/0.45`를 곱한다.
지원하지 않는 축/채널 형식은 조용히 추측하지 않고 거부한다.

## 짧은 학습과 재개

```sh
.venv-motion/bin/python -m research.motion_lab train \
  --train research/data/processed/cmu-01-01.json \
  --validation research/data/processed/cmu-01-02.json \
  --output research/runs/mac-initial --device mps --steps 100 --max-seconds 60

.venv-motion/bin/python -m research.motion_lab train \
  --train research/data/processed/cmu-01-01.json \
  --validation research/data/processed/cmu-01-02.json \
  --output research/runs/mac-resumed --device mps --steps 200 --max-seconds 60 \
  --resume research/runs/mac-initial/checkpoint.pt

.venv-motion/bin/python -m research.motion_lab evaluate \
  --checkpoint research/runs/mac-resumed/checkpoint.pt \
  --sequences research/data/processed/cmu-01-02.json --device mps
```

`--steps`는 재개 이후 추가 횟수가 아닌 누적 목표다. 다른 데이터/분할/모델 설정으로 재개하는 것은
거부하고 출력은 새 폴더에 쓴다. 기본 학습은 가상 카메라 방향과 관측 누락을 바꾼다.
`--fixed-camera --dropout 0`은 작은 데이터 과적합 진단에만 사용하며 실제 영상 성능으로 보지 않는다.
학습/평가를 시간 한도 안에서 마치지 못하면 성공을 꾸미지 않고 오류나 제한 상태를 보고한다.
원래 장치와 다른 장치에서 재개하면 수치 결과가 완전히 같다고 보장하지 않는다.

학습 결과는 `checkpoint.pt`와 `report.json`에 저장한다. 보고서에서 장치·파라미터 수·출처·
초기/학습 후 MPJPE·실제 학습 step 시간·메모리와 평가 범위를 확인한다. 허용한 체크포인트 스키마만
`weights_only=True`로 읽는다. 장치 프로브와 순전파/역전파 성공은 동작 정확도의 증거가 아니다.

## 결과 해석

이번 두 trial은 같은 subject이므로 사람 독립 시험이 아니다. 학습과 검증을 원본 trial 단위로
분리해도 다른 사람에 대한 일반화는 주장할 수 없다. 검증은 모델 선택용이며 최종 미사용 시험 집합과 다르다.
정확한 카메라로 투영한 관절은 실제 영상 검출의 블러·가림·좌우 혼동을 재현하지 않는다.
따라서 보고된 MPJPE는 **투영 모캡 라벨에 대한 오차**이며 실제 단안 영상의 3D 오차가 아니다.
같은 동작/인접 창/증강본을 이름만 바꿔 분할하지 않는다.

실제 영상 품질을 판단하려면 수작업 2D 기준과 별도 3D 참조가 필요하다. 손목 급가속·임팩트 시각을
유지하는지와 반전·정지 감소를 함께 검증한다. 현재 연구 출력은 기존 앱의 33관절 저장 계약과 호환되지 않는다.

## 관절·학습 v2와 소수 모캡 동작 재현

v1 실패 결과와 별도로 `skeleton_v2.py`·`dataset_v2.py`·`model_v2.py`·`training_v2.py`를 추가했다.
골반/가슴/척추를 영상과 같은 중점 정의로 통일하고 원본 시간·AMC 프레임 번호를 남겨30Hz로 변환한다.
목·머리는 서로 다른 측정 지점이므로 감독·정확도 검사에서 제외한다. 지표는 골반을 제외한14개
core body 관절에 대해 계산한다. 목·머리는 캐릭터 표시를 위한 파생점이다.

v2는 무작위 가중치부터 학습한다. XY 입력 연결·2D 속도·31프레임 시간 문맥을 사용하고,
학습33프레임의 중앙3출력에3D 위치·깊이·뼈길이·재투영·정답 속도 손실을 적용한다.
사후 IK나 정답 대체를 사용하지 않는다. XY 연결은 가정한4m 깊이의 모델 구조상 prior이며
모델 추정 정확도와 카메라 캘리브레이션을 의미하지 않는다.

첫 시험은 CMU subject02의 `02_01` 걷기, `02_04` 점프/균형, `02_05` 펀치/타격이다.
같은 사람·같은 소스의 이상적 투영2D를 학습·재현하므로 실제 영상이나 새로운 사람의 검증이 아니다.
이번 학습은 모캡 투영2D를 사용하며 재생 화면은 **모캡 정답 vs 학습 모델 추정**이다.
패키지에 동기화된 RGB는 포함하지 않는다. 별도 공식 참고 영상은 굽힘 방향의 시각 확인에만 사용했다.
위치 오차5cm 이하 등 사전 판정 기준은
`.harness/plans/2026-11-17-tcn-v2-small-reproduction.md`에 고정했다.

```sh
.venv-motion/bin/python -m research.motion_lab.training_v2 train \
  --sequences research/data/processed/v2/cmu-02-01.json \
    research/data/processed/v2/cmu-02-04.json research/data/processed/v2/cmu-02-05.json \
  --output research/runs/canonical-v2-3motion-3000 \
  --device mps --steps 3000 --channels 128 --blocks 3 --batch-size 32 --max-seconds 600

.venv-motion/bin/python -m research.motion_lab.training_v2 predict \
  --checkpoint research/runs/canonical-v2-3motion-3000/checkpoint.pt \
  --sequences research/data/processed/v2/cmu-02-01.json \
    research/data/processed/v2/cmu-02-04.json research/data/processed/v2/cmu-02-05.json \
  --output research/runs/canonical-v2-3motion-3000/paired-predictions.json --device mps
```

별도 `reproduction.py`는 원시 모델 출력과 모캡 정답의3D 위치·RMS 속도·움직임·뼈 길이를
계산하고 같은 GLB 표시 규칙으로 비교한다. 정적 평균 자세나 단순히 부드러운 출력은
재현 통과를 대신하지 못한다. 체크포인트의 코드 해시가 바뀌면 v2 추론은 거부한다.
새 실행에는 새 출력 폴더를 지정한다. resume은 동일 자료·구성·코드 정체성에서만 가능하다.

실제 Mac 실험: 315,684파라미터를 `mps:0`에서3,000step/166.15초 학습했다.
별도 평가에서 걷기/점프·균형/펀치의 골반 기준14개 관절 평균 오차는 각각1.282/1.452/2.184mm였고
사전 재현 기준을 모두 통과했다. 같은 학습 자료를 이상적으로 투영한 입력에 대한 수치이며
실제 영상·새 인물·새 동작 정확도가 아니다. 전신 이동·점프 높이·접지는 포함하지 않는다.

최종 비교 재생기는 `research/runs/canonical-v2-3motion-3000/player-native-rh`에 있다.
표시의 앞뒤를 뒤집던 단일Z축반사를 제거하고 native 오른손XYZ로 모캡과 원시 모델을 비교한다.

```sh
.venv-motion/bin/python -m research.motion_lab serve-player \
  --directory research/runs/canonical-v2-3motion-3000/player-native-rh --port 8790
```

같은 실행 폴더의 `independent-reproduction-qa.json`, `independent-checkpoint-replay.json`,
`browser-native-rh/review.json`에 전체 동작 판정·별도CPU재추론·실제Chrome 검증을 기록했다.
상세 변경·수치·범위는 `.harness/plans/2026-11-17-tcn-v2-small-reproduction.md`를 따른다.

## 고정 TCN v2의 실제 영상 검사

`video_inference_v2.py`는 가중치와 기존 학습 코드를 바꾸지 않고 실제 MediaPipe XY·신뢰도·마스크를
모델에 입력한다. 목·머리 입력을 제외하고 중점을 재계산하며 실제 PTS를 유지한다.
30Hz ±1% 안에서 NTSC29.97도 허용하고 결측·비지원 시간 간격은 문맥을 끊는다.
초점거리는 화면 높이, 기준 깊이는4m로 사전 고정했다. 영상별 카메라 탐색·신체 맞춤·IK는 적용하지 않았다.

```sh
.venv-motion/bin/python -m research.motion_lab.video_inference_v2 \
  --observations research/runs/video-squat/observations.json \
  --checkpoint research/runs/canonical-v2-3motion-3000/checkpoint.pt \
  --output research/runs/unseen-real-v2/squat/reconstruction-new.json --device mps
```

`real_video_qa.py`는 입력 검출 좌표와의 재투영·움직임·기하를 진단한다.
이 입력은 사람이 주석한2D 정답도 아니며 실제3D 정답도 없다. 따라서 높은 일관성을
깊이 정확도나 신체 형상 성공으로 판정하지 않는다. 잘못된 깊이가 영상 게이트를 통과할 수 있는 회귀도 있다.
사전 영상 게이트를 보존하고 별도 `geometry-findings-final.json`에 구조 변동을 기록했다.

스쿼트300/300 표본에서 입력 움직임99.24% 보존·재투영 평균1.133px였지만 허벅지 길이5.70배 변동이 있었다.
걷기는 사람이 화면 밖으로 나가 후반이 비어 있으며150표본 중74개를 추론했다.
골반·어깨 관측 조건을 만족한74개에서는 모두 추론했다. 나머지 결측을 모델 실패로 단정하지 않는다.
걷기에서도 저신뢰·미관측 팔 관절 추정과 뼈 길이 불안정이 관찰됐다.

`real_video_player.py`는 원본 영상·검출2D·모델 재투영·native RH 캐릭터/원시골격을 함께 표시한다.
2D 일관성 통과와 별개로3D 구조 경고를 표시한다. 최종 패키지는
`research/runs/unseen-real-v2/{squat,cmu-walk}/player-final`에 있다.

```sh
.venv-motion/bin/python -m research.motion_lab serve-player \
  --directory research/runs/unseen-real-v2/squat/player-final --port 8791
```

세부 사전 조건·수치·한계는 `.harness/plans/2026-11-17-tcn-v2-unseen-real-video.md`를 따른다.
이 실행에는 추가 학습·가중치 변경·커밋·푸시가 없다.

## 검증

```sh
bash .harness/runners/check-motion-lab.sh
```

데이터 계약·단위/FK·투영·분할·요청 장치 실패·실제 gradient·작은 과적합·체크포인트 재개를 검사한다.
테스트 fixture는 직접 작성한 합성 자료이며 CMU 원본이나 개인 영상은 포함하지 않는다.
추가로 영상 PTS/회전/매핑/EOF, 추론 문맥과 입력 해시, 플레이어 자격/출처,
로컬 서버의 Range·경로·Host·Origin을 검사한다. 현재 연구 테스트는 238개다.
원시 TCN 붕괴, 제약 결합의 결측·입력 변경·시간 제한, 실제 GLB 팔꿈치 평면 회전,
비교 패키지 경계 및 진단 요약 manifest도 회귀로 검사한다.
실제 GLB 표시 회귀 검사는 Node·로컬 Three.js·중립 GLB가 없으면 실행되지 않았다고 명시해 건너뛴다.
이번 Mac에서는 해당 자산을 준비해 이 검사도 실제 실행했다.
별도 1080 장치와 Android 앱 실행은 아직 검증하지 않았다.
