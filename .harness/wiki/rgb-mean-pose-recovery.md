# RGB 평균 자세 붕괴 회복 실험

## Intent / 계약

기존 MPI-INF-3DHP 자료·라벨·원본 해시·프레임 대응을 유지하고, 실제 출력이 평균 자세에 가까운 이유를 분리한다. 새 사용자 승인과 실행 전 동결한 비교·집계/부분 동작 기준은 [회복 계획](../plans/2026-11-17-rgb-mean-pose-recovery.md)에 있다. 기존 실패 run은 그대로 보존하며 새 run에만 학습한다. 모든 결과는 같은239개 학습 프레임200..438의 재현 진단이며 비상업 연구 조건과 미사용 일반화 한계를 유지한다.

## Fact — 독립 원인 조사

`research/runs/mean-pose-diagnosis-v1/`의 원본·기존 코드/가중치 snapshot으로 검사했다.

- 기존 평균 오차234.064mm·목표 대비 RMS 속도16.15%를 저장 가중치로 재현했다.
- 영상 native RGB→기존96px 경로의240개 실제 픽셀이 별도 직접 디코딩 경로와 bitwise 일치했다. 최대 차이0이다. 기존 입력의 축소 경로가 엉뚱한 영상을 읽은 것은 아니다.
- 원본 frame346은 거의 흰 영상이며 실제로 사람이 보이지 않는다. native RGB 평균0.99859·표준편차 약0.01743이다. 원본 그림을 두 검토자가 실제로 확인했다.
- 기존 모델의 예측 속도 에너지99.9982%가 source343..349 중 하나를 건드리는 인접 edge에 집중됐다. 그 외 edge의 예측 RMS 속도는0.0002935m/s, 목표는0.4060m/s였다. 기존16.15%를 정상적인 동작 학습으로 해석할 수 없다. 이 수치는 진단이며 전체239프레임/원래 점수를 삭제·수정하지 않았다.
- 고정8창의 위치 gradient norm0.01057, 가중 속도 gradient norm6.676e-6으로 모두 유한했다. “gradient가 전혀 없다”는 원인은 확인되지 않았다. 서로 다른 크기가 붕괴를 일으켰다는 인과 주장도 아직 하지 않는다.
- 기존 고정 신체 길이를 사용해 정답12자세를 직접 FK 맞춤한 평균 오차는15.344mm였다. 일부 알려진 자세를 표현할 수 있다는 검사이며 RGB 네트워크 성능이나 참3D 정확도는 아니다.

원본 흰 프레임이 특징 분산과 예측 움직임을 지배한 현상은 확인됐다. 전체 영상에서 인물이 작게 보이는 입력 문제, 학습 신호·최적화 문제 중 무엇이 붕괴를 일으켰는지는 후속 고정 비교로 확인한다. 자료 전체를 새로 수집하거나 프레임/정답을 삭제하는 것으로 넘기지 않는다.

## Procedure — 고정 비교와 독립 QA

- E1은 원본 RGB에서 고정 `[750,750,1750,1750)` crop을 먼저 수행하고96px로 줄이는 것만 바꾼다. 기존 모델·seed17·optimizer·loss0.03·118개 창·239개 실제 프레임은 같다. GT bbox나 관절·시각/동작 ID 입력은 없다.
- E2는 E1과 동일한 설정에서 RGB-only 흰 저대비 프레임 감지와 입력5프레임 이웃 보간만 바꾼다. 기준은 평균≥.98·표준편차≤.03·RGB 모든 채널≥250/255인 pixel비율≥.99다. 한쪽 이웃은 복사, 전부 흰 창은 오류로 거부한다. 별도 모듈로 E1 추론 계약을 보존한다.
- 모든 프레임·라벨과 집계 기준을 유지한다. 흰 프레임 주변/나머지 edge의 움직임은 별도 진단으로 보고한다.
- 사전에 고정한 집계·팔/다리/시간3분할·295→391 손 높이/무릎 각도 기준은 `research/runs/rgb-mean-pose-recovery-protocol-v1/score_recovery.py`에서 원본 주석을 다시 읽어 계산한다. 완전 정답 참조는 통과하고 정적 평균 참조는 거부하는 계산 self-check를 실행했다. 이는 scorer 검증이며 모델 성공이 아니다.
- 같은 폴더의 원본 `protocol-lock.json` 및 `protocol-e2-lock.json`에 새 학습 결과를 보기 전의 계획/계산 코드 hash와 스냅샷을 보존했다.

## Fact — E1 native crop만 변경

`research/runs/rgb-recovery-e1-native-roi-mac-v1/`에 원본과 같은 모델/seed/loss/optimizer/window를 유지한1,200step·85.16초 MPS 실행을 보존했다. 새 wrapper의 전체 영상 모드는 기존96px 입력과 같으며, crop 모드에서도 원본 해시·label·mask·시각·118창/239프레임 동일성을 재확인했다. 추론 API는 native uint8 RGB5장만 받고 정답·frame index를 받지 않는다. 전처리/가중치/code hash를 묶어 잘못된 whole-frame96 입력을 거부한다.

독립 scorer가 원본 주석을 다시 읽어 확인한 값:

| 같은239개 학습 프레임 | E0 전체 영상 | E1 native crop |
| --- | ---: | ---: |
| 평균 관절 오차 | 234.064mm | 56.325mm |
| 목표 대비 RMS 속도 | 16.15% | 68.87% |
| 평균 속도 오차 | 0.21094m/s | 0.19692m/s |
| 흰 프레임 문맥 외 RMS 속도 비율(진단) | 약0.0723% | 70.45% |

팔·다리 전체 및 시간3분할의8개 기준과 손 높이/무릎 각도 변화 기준은 모두 통과했다. 손 변화 크기는 목표의94.67%, 무릎은117.03%로 방향도 일치했다. 하지만 속도 오차가 사전 기준0.19112616m/s를 넘어서 **전체 품질 기준은 실패**다. 결과를 본 뒤 기준을 느슨하게 바꾸지 않았다.

흰 프레임 문맥의 예측 속도 에너지 비율은 E0의99.9982%에서 E1의7.83%로 줄었다. 나머지 edge 속도 비율70.45%와 실제 그림에서도 런지→서기→팔 내리기가 보여, 이번 제한된 seed/자료 비교에서 crop 입력 변경이 실제 동작 재현을 크게 개선했다. 일반적인 인과 효과나 미사용 정확도를 입증한 것은 아니다. 후기 회전·팔/다리 상세 자세는 아직 부정확하다.

별도 native RGB→bound CPU API로4개 고정 창(시작200/294/344/388)의 중앙 예측을 다시 계산했으며, 저장된 전체 CPU 결과와 차이0이고 원본 입력도 변하지 않았다. 전체118창의 CPU/MPS 최대 차이도1.79e-7m였다. 이는 계산/추론 재현 검사다.

E2의 이미 동결한 RGB 규칙을 실제96px crop239장에 적용하면 **frame346만 표시**되고3개 학습 창에 걸친다. 해당 crop은 평균1·표준편차0의 완전 흰 영상이다.5장 전부 흰 창은 없으며 프레임/라벨을 삭제하지 않는다. 규칙은 E1 결과 전에 고정했고 검사 실행은 E1 결과 뒤임을 별도 기록했다.

근거: `independent-acceptance.json`, `independent-native-cpu-spots.json`, `cpu-bound-replay.json`, `reproduction-contactsheet.jpg`; RGB 규칙 검사 `research/runs/rgb-mean-pose-recovery-protocol-v1/white-rgb-preflight.json`. E2 결과와 최종 게이트는 아래에 있다.

## Fact — E2 선택, 실험 종료

E2는 crop·모델·seed·optimizer·loss·원본 **118창/239프레임**을 그대로 두고, 이미 고정한 RGB 품질 판정/문맥 보간만 추가했다. `research/runs/rgb-recovery-e2-rgb-quality-mac-v1/`에1,200step·92.62초 MPS 실행, 가중치, 전처리/품질 bundle, 코드 snapshot과 실제 실행 인자를 분리 저장했다. 기존 E0/E1도 그대로 남아 있다.

독립 scorer의 전체239프레임 결과:

| 사전 고정 항목 | E2 관찰 | 판정 |
| --- | ---: | --- |
| 평균 관절 오차 < 정적214.136mm | 42.911mm | 통과 |
| 목표 대비 RMS 속도 ≥50% | 69.16% | 통과 |
| 평균 속도 오차 ≤0.19112616m/s | 0.1709345m/s | 통과 |
| 팔/다리 전체·시간3분할8기준 | 모두 만족 | 통과 |
| 손 높이 변화 방향·목표 크기50..150% | 95.43%, 같은 방향 | 통과 |
| 무릎 각도 변화 방향·목표 크기50..150% | 101.62%, 같은 방향 | 통과 |

전체 품질 기준이 통과했고 E0 대비 평균 오차가81.67% 작다. 흰 문맥 외 속도 비율도70.59%, 속도 오차0.16242m/s로, 단일 흰 프레임에만 반응해서 집계 속도가 커진 것이 아니다. 이 진단은 프레임/라벨을 빼거나 전체 기준을 대체한 점수가 아니다.

별도 native RGB-only bound CPU API4개 창의 중앙 출력은 저장된 전체 CPU 결과와 차이0이고 원본 입력도 변하지 않았다. frame346 표시와 보간도 원본 RGB-only 규칙과 일치했다. 전체118창 CPU 재추론과 MPS 첫 preview 최대 차이는1.34e-7m였다. target/frame index를 predictor/품질 복구에 전달할 API가 없고, 새 회귀는 정답/인덱스를 바꿔도 같은 RGB 복구를 하는지 검사한다.

실제 그림/영상에서 E0의 거의 정적인 출력과 달리 런지·팔 올리기→서기·팔 내리기 변화를 확인했다. frame343의 팔 모양과 후기 신체 방향/팔다리 상세 차이는 남는다. 같은 촬영 재현 기준이 통과했으므로 E2를 선택하고 E3 샘플링·구조/손실 변경이나 추가 장시간 학습은 하지 않았다. 이는 예산 부족에 따른 중단이 아니라 사전 기준에 따른 종료다.

### 사용 가능한 저장 모델 API

저장소 루트에서 준비한 `native_window`는 **uint8 RGB `[5,2048,2048,3]`** 배열이다.5개 원본 프레임을 시간순으로 넘긴다. 고정 ROI는 이 촬영 전용이며 다른 영상의 자동 인물 추적기가 아니다.

```python
from research.motion_lab.rgb_quality import load_rgb_quality_bundle

predictor = load_rgb_quality_bundle(
    "research/runs/rgb-recovery-e2-rgb-quality-mac-v1", device="cpu"
)
result = predictor.predict_native_rgb_with_quality(native_window)
points = result["prediction_3d"]  # CPU [5,17,3], pelvis-relative metres
flags = result["rgb_quality"]
```

입력 해상도/형식/창 길이와 bundle의 가중치·전처리·code hash가 다르면 거부한다.5장 전부 표시되면 명시적으로 오류를 반환한다. 낮은 품질에서 그럴듯한 자세를 만들어 성공으로 보고하지 않는다. E1 crop-only loader로 E2를 읽는 것도 거부한다.

주요 산출물(E2 run 기준):

- `final-e0-vs-e2.mp4` / `compact-contactsheet.jpg`: 실제 RGB·reference·원래 E0·선택 E2 비교. 저장 예측만 렌더하며 새 학습/정답 후처리는 없다.
- `reproduction.mp4`: E1/E2 비교 원본239프레임·25fps 영상.
- `independent-acceptance.json` / `independent-native-cpu-spots.json`: 독립 전체 점수/입력 전용 API 재추론.
- `cpu-bound-replay.json` / `native-replay-quality-reports.json`: 전체 창 CPU 재현과 실제 quality flag.
- `quality-bundle.json` / `experiment-provenance.json` / `source-snapshot/`: 올바른 모델 사용 계약·출처·복구 가능한 코드 버전.

## Fact — 최종 검증 / 한계

코드 동결 후 `bash .harness/runners/check-motion-lab.sh`는230tests·8.851초·OK·skip0이었다. `env GOCACHE=/private/tmp/up-physical-aligned-alternative-qa-go-cache bash .harness/runners/check.sh`는 build·vet·test·정상 fixture3개·의도한 비정상 fixture2개를 모두 통과했다. 두 명령의 실제 전체 stdout/stderr와 코드 hash는 `research/runs/rgb-recovery-verification-v1/{python-tests.log,go-check.log,report.json}`에 저장했다.

원본 자료·라벨·명목 프레임 시각을 유지했고 정답 root/관절/bbox/시간 ID는 predictor 입력이 아니다. 단일 연구용 인물·촬영의239개 학습 프레임 결과다. 임의 실영상·미사용 인물/카메라 일반화, 독립 측정 참3D 정밀도·접지/전역 이동·리깅 twist/상용 품질은 확인하지 않았다. 고정 사람 crop을 다른 촬영에 그대로 쓰면 인물을 놓칠 수 있다. 비상업 연구 조건을 상용 권리로 바꾸어 설명하지 않는다.

## 후속 Fact — 미사용 평가 실패

위 E2 학습 재현 뒤, 원본 모델을 고정한 실제 미사용 평가를 수행했다. 같은 촬영의 새 시간은424.0mm 대 정적339.1mm, 다른 사람/촬영은257.5mm 대 정적239.9mm로 모두 실패했다. 고정 crop 문제와 다른 사람에 대한 거의 정적인 출력을 확인했다. 위42.9mm를 일반 실영상 복원 성공으로 해석하지 않는다. 상세: [미사용 검증](rgb-recovery-unseen-evaluation.md).
