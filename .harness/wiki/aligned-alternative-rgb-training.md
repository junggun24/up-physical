# 다른 무료 RGB·3D 자료의 정합 검수

## Intent

2026 HUM4D의 준비 자세 영상·움직이는 라벨·대상 인물 문제를 반복하지 않는다. 다른 자료는 원본 RGB, 공개 카메라, 시간 대응, 실제 움직임을 먼저 확인한 뒤 작은 Mac 학습에 사용한다. 무료 다운로드, 상용 이용, 정확한 3D 정답은 서로 다른 조건이다.

## Fact — 후보 검토, 2026-11-17

사용자는 추가로 **“다 사용해! 데이터 수집 힘들어”**라고 답하여 무료 연구 전용 자료도 이번 실험에 허용했다. 연구 조건은 그대로 유지한다. MPI-INF-3DHP를 다중 카메라 마커리스 재구성 벤치마크 기반 주 실험으로, 먼저 확보한 Thermal-IM을 추정 라벨 비교 실험으로 분리했다. MPI-INF-3DHP도 광학 마커 측정 정답이라고 표현하지 않는다.

- **Thermal-IM:** [공식 README](https://github.com/ZitianTang/Thermal-IM)는 데이터 자체에 BSD-3-Clause를 명시한다. RGB-Thermal의 RGB 영상은 1920×1080·15fps, RGB-Depth의 RGB 영상은 640×480·15fps다. 공개 `intri.npz`와 클립별 `info.npz`에 카메라 정보가 있고, `pose_3d`는 RGB-Thermal RGB 카메라 좌표계, `pose_2d`는 그 이미지 평면이다. 실제 작은 원본 클립과 카메라 자료를 확보하여 검수하기 전에는 이용 가능/정합 성공으로 보지 않는다.
- **Thermal-IM 라벨의 한계:** [원 논문 Appendix A](https://arxiv.org/html/2304.13651#A1)는 두 RGB 카메라의 단안 추정, 스케일 정합, EasyMocap/SMPL 최적화·평활화, 실패 자세 군집 제거로 3D를 만든다고 설명한다. 광학 모션캡처 정답이 아닌 추정 라벨이다. 논문의 데이터 설명에 따르면 2D는 3D의 투영이므로, 공개 2D와의 재투영 오차는 독립 정확도 검증이 아니다. 이 자료를 사용할 경우 추정 라벨 기반 실험으로 명시한다. SMPL/EFT 모델 자산을 새로 받거나 교사 모델을 실행하는 범위는 아니다.
- **활동 구간 확인:** Thermal-IM 논문은 인물이 정지하는 구간이 많다고 설명한다. RGB 자체에서 움직임을 확인해야 한다. 논문의 과제는 과거 3초 자세 예측이지만, 이번 모델의 과제는 현재 RGB→현재 자세이므로 과거 예측용 오프셋을 가져오지 않는다.
- **MPI-INF-3DHP:** 공식 배포의 실제 라이선스는 자료를 이용한 방법·모델까지 비상업적 이용으로 제한한다. 사용자의 연구 실험 허용은 이 조건을 제거하지 않는다. 해당 원본과 실험 가중치를 상용 모델과 분리한다.
- **CMU-MMAC:** 상용 목적을 허용하는 공식 조건과 광학 모션캡처가 후보가 된다. 작은 원본 영상·관절·카메라·시각 파일을 실제로 확보하여 같은 촬영임을 확인하기 전에는 대안의 정합 성공을 주장하지 않는다.

## Procedure — 원본 확보 후의 승인 기준

1. 공식 데이터 조건과 원본 URL·버전·SHA-256을 저장한다. 데이터 라이선스와 코드/가중치 라이선스를 구분한다.
2. 원본 RGB 프레임 시각, 라벨 인덱스, 단위, 카메라 좌표계와 왜곡 모델을 기록한다. 공개 공식 대응을 우선하며, 검증 프레임으로 보정 값을 맞추지 않는다.
3. 움직이는 구간의 시작·중간·끝 RGB를 실제로 보고 대상 인물, 왼쪽/오른쪽, 팔·다리 움직임과 투영을 대조한다. 추정 2D 또는 AI 시각 판단은 수작업/측정 정답으로 바꾸어 기록하지 않는다.
4. 자료별 어댑터와 회귀 검사를 추가한다. 기존 수작업/측정 기반 완전 정합 gate를 느슨하게 바꾸거나 출처 투영을 독립 정답으로 위장하지 않는다.
5. 사전 고정한 96px·5프레임·속도 손실0.03·최대1,200step/180초 프로토콜로 작은 RGB 전용 모델을 Mac에서 학습한다. 한 촬영만 검증됐으면 `reproduction_only`로 제한한다.
6. 전역 학습 평균 자세와 촬영별 정적 oracle, 속도 오차·움직임 크기, 저장 체크포인트의 독립 CPU 재추론을 비교한다. 학습 라벨 재현 오차를 미사용 영상 정확도로 표현하지 않는다.

## Fact — Thermal-IM 실제 실행

`research/data/thermal_im/source/`에 공식 46,250,545바이트 클립 ZIP, `intri.npz`, `meta.csv`, README, BSD 고지를 보존했다. ZIP SHA-256은 `a840de23970bc377bad1476cd66c9519e600b5005f516dfde4cdc69a343f6302`다. 메타데이터의 원본 클립 `20220613_1_split1`은 actor1·room1·scene1·train이다. 원본 379개 RGB 프레임과 379개 BODY25 라벨이 대응하며 실제 RGB 디코딩 PTS는 15fps·0..25.2초다.

`thermal_im.py`는 원본 해시·단위 가정·공식 카메라·실제 프레임 수/PTS를 매번 검사한다. BODY25에서 엉덩이/어깨 중점 골격으로 옮기고 카메라→Y-up에 행렬 `diag(1,-1,-1)`(det=+1)을 사용한다. 머리/목 표시 프록시는 감독에서 제외한다. 숫자 NPZ는 `allow_pickle=False`로만 읽고 압축 해제 크기를 제한한다. 기존 `paired_gate_passed`는 **false**이며, 수작업 독립 정합으로 승격하지 않는다.

공식 K의 핀홀 투영과 공개2D의 p95 차이는 약2.34e-13px다. 이는 2D가 같은3D의 투영이라는 출처 일관성이다. 공식 왜곡 계수를 적용하면 공개2D 대비 p95 약22.13px로 달라지므로, 두 모델을 그대로 기록하고 보정을 피팅하지 않았다. 원본 RGB의 인물은 휴대폰 잡기→몸 숙이기/앉기→일어나 걷기를 실제로 수행하며, 공개 관절도 대체로 같은 시각의 인물을 따른다. 이는 두 에이전트의 이미지 시각 검토이며 수작업 관절 GT가 아니다.

별도 이미지 전용 MediaPipe 검사에서 고정 30프레임·346개 가시 관절의 같은 프레임 평균 오차는28.92px, −3초는110.63px, +3초는133.76px였다. ±1프레임은29.51/29.59px로 차이가 작다. 이 검사는 이전 자료 같은 큰 시간 불일치에 대한 반증이며, 정확한 프레임 동기화나 참3D 정확도를 인증하지 않는다. 오프셋을 선택/수정하지 않았다.

학습 전 고정한 원본 프레임0..329(330개)의 보수적인 prefix를 사용했다. 329/330은 여전히 보이며350도 대부분 보인다. 378은 가구/문틀에 일부 가려진다. 따라서330을 가림의 정확한 시작점이라고 주장하지 않는다. 입력은 전체 RGB96×96·5프레임 창이며, 하나의 촬영이라 미사용 평가는 없다.

실제 Mac MPS에서37,990개 파라미터를 무작위 초기화하여1,200step·81.91초 학습했다. 속도 손실0.03, 배치8, seed17을 변경/재시도하지 않았다. 별도 CPU 저장 가중치 재추론은330개 원본 프레임·4,620관절에서 검증됐다.

| 같은 학습 촬영의 진단 | 자체 RGB 모델 | 정적 학습 평균/oracle |
| --- | ---: | ---: |
| 평균 관절 오차 / 학습 중앙 torso 길이 | 13.99% | 29.54% |
| 목표 대비 RMS 속도 | 69.16% | 0% |

하나의 촬영이므로 전역 평균과 촬영별 평균 oracle은 같다. 오차는 정적 기준보다52.63% 작고 사전의 집계 재현 기준을 통과했다. **실제 미사용 동작을 잘 복원한다는 뜻은 아니다.** 시각적으로 서기/앉기 변화는 보이지만 frame60의 상체 숙임과 휴대폰 잡는 팔 자세는 부정확하다. 원본 동작 주석으로 나눈 휴대폰·앉기 구간 속도 비율은 각각18.6%·17.0%로, 집계 수치가 작은 움직임의 부족을 숨긴다.

출처 문서에서 미터 단위를 명시한 근거를 확보하지 못했다. 모델 내부 `_m` 필드는 한 source unit=1m라는 미확인 가정을 가진다. 물리적 mm 정확도로 보고하지 않고 위 torso 정규화 값과 속도 비율을 사용한다. CPU와 학습 보고서 평균 오차 차이는2.60e-9source unit, 저장 MPS preview와 CPU 예측 최대 차이는1.19e-7source unit이다. 이는 저장/계산 재현 검사이며 품질 증거와 분리한다.

주요 로컬 근거:

- `research/runs/thermal-im-candidate-audit-v1/source-audit.json`
- `research/runs/thermal-im-candidate-audit-v1/raw-and-source-projection.png`
- `research/runs/thermal-im-independent-timing-v1/report.json`
- `research/runs/real-rgb-thermal-im-mac-v1/report.json`
- `research/runs/real-rgb-thermal-im-mac-v1/independent-cpu-review.json`
- `research/runs/real-rgb-thermal-im-mac-v1/rgb-target-prediction-contact-sheet.png`
- `research/runs/real-rgb-thermal-im-mac-v1/USAGE.md`와 `DATASET-LICENSE.txt`

## Review

- 가장 어려운 결정: 자체 투영의 낮은 오차를 실제 정합/정확도와 구분하면서, 원본 RGB·별도 이미지 추정·공식 현재 프레임 계약을 종합해 제한된 추정 라벨 재현 실험만 진행한 것.
- 거절한 대안: 공개2D를 수작업 GT로 위장하기, 왜곡/시간을 확인 프레임에 맞춰 최적화하기, 집계 기준 통과만으로 모든 동작 품질을 승인하기.
- 가장 불확실한 부분: 추정3D의 실제 깊이·해부학적 관절 정확도와 단위, ±1프레임 정도의 정합, 미사용 인물/촬영 일반화.

## Fact — MPI-INF-3DHP 실제 실행

연구 전용 자료 허용 후 공식 S1/Seq1의 camera0 RGB·`annot.mat`·`camera.calibration`을 확보했다. `annot3`는 카메라 좌표계의 mm이며, 신체를 정규화한 `univ_annot3`를 대신 쓰거나 외부 파라미터를 두 번 적용하지 않는다. 28관절의 공식 이름 순서와 `cameras` 셀 대응에서 팔다리를 골라 중점17관절로 옮긴다. 이 라벨은 다중 카메라 마커리스 재구성 벤치마크이며 광학 마커 측정/수작업 관절 정답이라고 표현하지 않는다.

선정한 원본 frame200..439의240프레임에서 원본 K 재투영의 p95는1.449px, 최대1.743px다. 공개2D는 출처 일관성 검사이며 독립 정답이 아니다. 별도 이미지 전용 MediaPipe20개 고정 프레임·203개 가시 관절에서 같은 프레임 평균27.30px, −1초75.28px, +1초92.89px였다. 두 에이전트의 실제 RGB 시각 검사에서도 팔을 올린 런지→서기→돌기의 관절/시각 대응을 확인했다. 정확한 프레임 수준 물리 동기화/관절 해부학 정확도는 인증하지 않는다.

원본 AVI PTS가 비단조여서 정렬/보정하지 않았다. 공식 zero-based 프레임 번호·25Hz 명목 시계를 명시적으로 선택하고 원시 PTS를 별도로 보존했다. 별도 ffmpeg CLI와 PyAV의 native YUV 프레임 MD5를 최초440개 ordinal에서 비교하여 **전부 일치**함을 확인했다. 이 검사도 물리 시계 측정은 아니다. 전체6416프레임 tail을 디코딩하여 검수했다고 주장하지 않는다.

96px·5프레임 창·속도 손실0.03·배치8·seed17·37,990파라미터의 작은 자체 모델을 Mac MPS에서1,200step·86.49초 학습했다. 창 stride2로118개 창을 구성하며, 겹침을 제거한 실제 평가 대상은239개 원본 프레임·3,346관절이다. 같은 촬영의 마지막 선정 프레임 하나가 창에 포함되지 않는 것은 미사용 평가 분할을 만들지 않는다.

| 같은 학습 촬영의 진단 | 자체 RGB 모델 | 정적 학습 평균/oracle |
| --- | ---: | ---: |
| 골반 기준 평균 관절 오차 | 234.1mm | 214.1mm |
| 목표 대비 RMS 속도 | 16.15% | 0% |
| 평균 속도 오차 | 0.21094m/s | 0.21236m/s |

**사전 품질 기준 실패다.** 초기 평균 오차389.9mm에서 줄었지만 정적 기준보다 나쁘고 움직임이 크게 부족하다. 정합을 검수한 다른 자료에서도 현재 작은 모델/학습 설정의 재현 실패를 확인했다. 용량, 학습 시간, 손실, 표현력 중 하나가 원인이라고 확정하지 않는다. 설정을 바꿔 같은 평가 구간에 반복 피팅하지 않았다. 미사용 촬영/인물 평가나 상용 품질 성공은 없다.

자료·방법·학습 가중치는 공식 비상업 연구 조건을 따른다. 사용자가 연구 실험을 허용했어도 상용 이용 권리가 생기지 않는다. 현재 로더는 검증한 S1/Seq1 subset 전용이며 임의 `source_dir`를 다른 사람/촬영으로 일반화해서 쓰기 전에 원본 신원·해시 기반 manifest가 필요하다. 현재 촬영 ID를 바꿔 가짜 미사용 분할을 만들지 않는다.

주요 로컬 근거:

- `research/runs/mpi3dhp-source-alignment-v1/source-audit.json`
- `research/runs/mpi3dhp-independent-alignment-v1/report.json`
- `research/runs/mpi3dhp-independent-alignment-v1/decoder-crosscheck.json`
- `research/runs/real-rgb-mpi3dhp-mac-v1/report.json`
- `research/runs/real-rgb-mpi3dhp-mac-v1/independent-cpu-replay.json`
- `research/runs/real-rgb-mpi3dhp-mac-v1/reproduction-contactsheet.jpg`
- `research/runs/real-rgb-mpi3dhp-mac-v1/reproduction.mp4`
- `research/runs/real-rgb-mpi3dhp-mac-v1/experiment-provenance.json`와 `source-snapshot/`

저장 가중치의 별도 CPU 재추론 평균 오차는234.064131975mm, 정적 oracle214.135637148mm, 속도 비율16.146953%다. CPU와 MPS 보고서 평균 오차 차이1.677e-8m로 저장/추론 재현은 통과했다. 실제 RGB·원본 라벨·저장 모델 재생 그림과239프레임 영상을 생성했고, 두 에이전트가 같은 평균 자세에 가까운 출력을 독립적으로 확인했다. 가중치를 같은 정답에 맞춰 후처리/회전·스케일 정합하지 않았다.

## Fact — 최종 코드 검증

두 자료 어댑터의 코드 동결 후 저장소 루트에서 실제 실행했다.

- `bash .harness/runners/check-motion-lab.sh` — 216tests·10.747초·OK, Python skip0.
- `env GOCACHE=/private/tmp/up-physical-aligned-alternative-qa-go-cache bash .harness/runners/check.sh` — build·vet·test·정상 fixture3개·의도한 비정상 fixture2개 모두 통과.

실행 요약과 검증 코드 해시는 `research/runs/aligned-alternative-verification-v1/report.json`, 실제 전체 Python stdout/stderr 로그는 같은 폴더 `python-tests.log`에 보존했다. Go stdout은 도구 실행 결과에서 확인했으며 별도 전체 로그 파일은 저장하지 않았다. 임시 `GOCACHE`는 sandbox의 사용자 캐시 쓰기 제한을 피하기 위한 로컬 경로다. 실행 중 배포, 설치, 외부 DB·오브젝트 저장소 E2E, 커밋·푸시는 하지 않았다. 기능 게이트 통과를 모델 품질 통과로 표현하지 않는다.
