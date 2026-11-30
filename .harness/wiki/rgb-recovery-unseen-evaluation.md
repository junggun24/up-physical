# 고정 E2의 미학습 실제 영상 검증

## Intent / 사전 계약

선택한 E2의 같은 학습239프레임 재현 성공을 미사용 일반화로 확대하지 않는다. [사전 계획](../plans/2026-11-17-rgb-recovery-unseen-evaluation.md)에 따라 모델·native ROI·RGB 품질 규칙·신체 길이·시각·카메라 정합 방법을 고정하고 새 영상에서만 평가한다. 새 예측 후에는 해당 자료가 이미 본 평가 자료이며, 같은 자료로 미세조정해 다시 미사용이라고 부르지 않는다.

S1/Seq1/camera0의600..838은 같은 사람/촬영의 다른 시간이다. S2/Seq1/camera0의200..438은 독립 사람/촬영이며 출처를 실제 확인한다. 각240개 원본 선정에5프레임 stride2창을 적용해 실제239개를 평가한다. 다른 camera의 같은 동작을 독립 촬영으로 이름 바꾸지 않는다.

비교하는 정적 pose는 오직 원래 학습239개200..438에서 만든 평균이다. test 평균/body 길이·정답 root/bbox·PA/rotation/scale 맞춤은 쓰지 않는다. 사전 집계·팔/다리/시간3분할 기준과 실제 raw RGB/prediction 검토를 함께 기록한다.

## Fact — 모델/기준 보존과 입력 지원 한계

새 예측 전에 `research/runs/rgb-recovery-unseen-protocol-v1/`에 계획 snapshot, E2 checkpoint/bundle/config/module hash, training-only 평균 pose/원본 SHA를 저장했다. 같은 float32 누적으로 원래 training baseline을 재현했고 새 GT를 baseline 추정에 쓰지 않았다.

추가로 기존 실제 스쿼트1024×576·CMU 걷기322×240에서 각5개 원본 RGB를 E2 API에 넣었다. 둘 다 native2048×2048 입력 계약 위반으로 명시적으로 거부됐다. resize나 crop/모델 변경을 하지 않았으며, 해당 두 영상의 3D 예측/정확도를 검사한 것으로 세지 않는다. 자료: `research/runs/unseen-rgb-input-contract-v1/report.json`.

## Fact — 실제 미사용 평가 둘 다 실패

새 인물을 제대로 복원하는 모델로 검증되지 못했다. E2의 기존42.9mm는 같은 학습239프레임 재현 값이며, 아래 미사용 구간의 결과와 구분한다.

| 평가 분할, 각239프레임 | Frozen E2 MPJPE | Frozen train mean MPJPE | 목표 대비 RMS 속도 | 판정 |
| --- | ---: | ---: | ---: | --- |
| S1 같은 사람·같은 촬영의 다른 시간600..838 | 423.956mm | 339.056mm | 32.84% | 실패 |
| S2 독립 사람·촬영200..438 | 257.458mm | 239.931mm | 21.47% | 실패 |

두 clip 모두 평균 자세보다 오차가 크고, 집계3개 사전 기준을 모두 실패했다. 속도 오차는 S1이0.732846m/s(정적0.692818), S2가0.280914m/s(정적0.275084)였다. 평가를 보고 crop/모델/손실/신체 비율/기준을 고치지 않았다. 테스트 평균 pose를 baseline으로 쓰거나 test 정답에 회전·scale·PA 피팅하지 않았다.

### 입력 실패와 모델 일반화 실패의 구분

S1의 실제239프레임에서138프레임은 직접 팔다리 관절 일부가 고정 crop 밖이고77프레임은12개 모두 밖이다. 전체 관절 중57.601%만 안에 있다. 실제 raw/crop에서 걷고 돌아가는 인물을 고정 ROI가 놓쳐 마지막에는 배경만 들어가는 것을 확인했다. 현재 pipeline의 명확한 입력 coverage 실패다. 사람이 보이는 frame719에서도 팔/다리가 reference와 달라 crop만 원인이라고 단정하지 않는다.

S2의 실제239개 프레임에서는12개 직접 팔다리 관절 중심이 모두 ROI 안에 있다. 일부 뒤 신발 픽셀은248/296에서 잘리고 선정 tail439의 발목도 밖이지만439는 점수 대상이 아니다. 이 구분을 반영해도 모델은 실제 서기/손 동작/걷기를 따라가지 못하고 팔을 올리고 다리를 벌린 자세에 머물렀다. S2 실패를 인물이 완전히 잘린 탓으로 돌릴 수 없다. 현재 학습의 다른 사람 일반화가 부족하다는 실제 반증이다. 모든 원인을 모델 크기·신체 길이 등 하나로 확정하지 않는다.

### Source 정합과 실행 검증

- 두 source의 원본 RGB·공식 camera0 `annot3`·카메라 투영을 먼저 확인했다. S1의 새 구간은 실제840프레임 prefix를 디코딩하고 **새600..839의240개** native YUV hash를 ffmpeg/PyAV 사이에서 비교해 모두 일치했다. 이를 모든840개 hash를 새로 비교했다고 표현하지 않는다. S2는 최초440개 native hash가 모두 일치했다. 비단조 AVI PTS는 정렬/수정하지 않고 공식25Hz frame ordinal을 썼다.
- 실제 raw와 투영을 독립 시각 검토했다. source2D는 독립 수작업 GT가 아닌 source3D 투영이다. 물리적 정확 시계/광학 마커 정확도 인증은 아니다.
- S2 전체 파일의2830..2838에는 nonpositive-depth9개가 있지만 선택200..438에는0개다. 평가 reader는 모든 선정 프레임을 검증하고 그대로 유지했으며, 범위 밖 오류 때문에 유리한 test만 골라 남기지 않았다. 기존 S1 전용 loader/strong gate는 바꾸지 않았다.
- 독립 scorer가 원본 주석과 고정 train mean을 다시 읽어 각239개 점수를 계산했다. 최초 보고서 metadata 변수 충돌은 수정했고 점수 함수 AST는 같음을 확인했다. `selected-reader-correction.json`/`metadata-bug-correction.json`에 실제 실패·수정을 기록했다.
- 독립 native RGB-only API를 각4창에서 CPU로 다시 실행해 저장 예측과 일치, 입력 불변·E2 원본 hash 유지를 확인했다. S1 표시0, S2 새 frame325 표시/복구가 고정 RGB 규칙과 일치했다. absolute frame ID나 정답을 predictor/품질 복구에 넣지 않았다.

주요 산출물:

- S1: `research/runs/rgb-unseen-s1-temporal-v1/{evaluation.json,independent-acceptance.json,independent-native-replay.json,compact-contactsheet.jpg,frozen-e2-unseen.mp4}`
- S2: `research/runs/rgb-unseen-s2-person-v1/{evaluation.json,independent-acceptance.json,independent-native-replay.json,compact-contactsheet.jpg,frozen-e2-unseen.mp4}`
- 모델/기준 보존: `research/runs/rgb-recovery-unseen-protocol-v1/frozen-protocol.json`와 `frozen-training-mean.npz`
- 독립 source 검수: `research/runs/unseen-rgb-source-audit-v1/`
- 기존 스쿼트/걷기 입력 거부: `research/runs/unseen-rgb-input-contract-v1/report.json`

## Fact — 최종 기능 게이트 / 남은 한계

`bash .harness/runners/check-motion-lab.sh`는238tests·8.306초·OK·skip0, `env GOCACHE=/private/tmp/up-physical-aligned-alternative-qa-go-cache bash .harness/runners/check.sh`는 build·vet·test·정상 fixture3·의도한 비정상 fixture2를 모두 통과했다. 실제 전체 로그·코드 hash·원래 E2와 source/baseline 불변 확인은 `research/runs/rgb-unseen-verification-v1/{python-tests.log,go-check.log,report.json}`에 저장했다.

기능 게이트 통과는 미사용 자세 복원 성공이 아니다. 이번 실제 품질은 두 분할 모두 실패했고, native1024×576/322×240의 기존 실제 영상도 현재 API로 직접 지원하지 못했다. 일반 영상용 사람 탐지/추적·크기/카메라 변화와 다른 사람 동작을 해결했다고 하지 않는다. 연구 조건·source markerless reference·골반 기준/고정 body/전역 이동 부재 한계를 유지한다. 원본/model 변경·재학습·튜닝·설치·커밋·푸시·배포는 하지 않았다. 이 두 clip은 이후 이미 본 평가 자료로 취급한다.
