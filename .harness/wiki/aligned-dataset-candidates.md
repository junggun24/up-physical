# 정합 가능한 무료 RGB·3D 후보의 실제 배포 검수

## Intent

2026-11-17에 공식 배포 조건, 실제 파일 구성, 카메라·시간 대응을 따로 확인했다. 무료·공개 라이선스만으로 RGB와 정확한 3D 정답이 함께 제공된다고 판단하지 않는다. 아래 조사는 새 모델의 학습·정합 성공 증거가 아니다.

## Fact — 공개 조건과 접근성

| 후보 | 공식 조건·실제 배포 확인 | 이번 작업의 제한 |
| --- | --- | --- |
| [Cambridge-Imperial APE](https://labicvl.github.io/APE.html) | 공식 페이지가 **데이터 자체**를 MIT로 명시한다. 245개 시퀀스, 7명, 7개 동작의 RGB·깊이·15관절이 제공된다. 공식 Box 공개 다운로드는 HTTP 200, `ape.tar.gz` 3,723,356,792바이트, byte-range 지원을 실제 확인했다. 앞 4MiB에서 `APE/boxx04/imageNNNNN.jpg`, `depthNNNNN.jpg`를 확인했다. | 실제 RGB가 있지만 [원 논문](https://labicvl.github.io/docs/pubs/Yu_CVPR_2013.pdf)의 3D는 Kinect 추정 관절이다. 광학 모션캡처 정답이 아니다. 공식 페이지·MATLAB 스크립트에 검증 가능한 K/R/T가 없어, RGB 카메라 정합을 확정하지 않았다. |
| [MPI-INF-3DHP](https://vcai.mpi-inf.mpg.de/3dhp-dataset/) | 공식 toolkit ZIP의 `license.txt`를 직접 읽었다. 데이터와 이를 이용한 방법·모델은 비상업적 이용으로 제한된다. 사용자가 연구 자료 사용을 허용한 뒤 공식 S1/Seq1 `vnect_cameras.zip` 446,845,323바이트, `annot.mat` 105,891,060바이트, `camera.calibration`을 실제로 받았다. | 다중 카메라 **마커리스 재구성** 벤치마크 정답이다. 마커 기반 광학 측정 정답이라고 표현하지 않는다. 작은 단일 촬영 재현 실험으로 제한한다. |
| [CMU Panoptic](https://github.com/CMU-Perceptual-Computing-Lab/panoptic-toolbox) | 공식 toolbox는 비상업·연구용으로 제한한다. `171204_pose1_sample`의 RGB 프레임과 coco19 JSON은 같은 프레임 번호로 대응하며 카메라 JSON이 있다. 3D는 여러 RGB의 OpenPose 기반 재구성이다. | 광학 마커 정답이 아니다. 이번 확인에서 SNU 공식 미러는 연결 실패/시간 초과, CMU HTTPS는 인증서 검증 실패였다. TLS 검증을 끄지 않았고 원본 자료를 확보하지 못했다. |
| [TotalCapture](https://cvssp.org/data/totalcapture/) | 공식 설명에 동기화된 다중 영상·IMU·Vicon과 카메라 보정이 있다. | 연구용·상업 이용 금지, 등록·기관 동의가 필요하므로 즉시 이용 가능한 자료로 선택하지 않았다. |
| [UCOPhyRehab++](https://zenodo.org/records/17935737) | 공식 Zenodo API의 데이터 라이선스는 CC BY 4.0이다. OptiTrack 3D JSON은 230,334,280바이트, `samples.zip`은 326,836,604바이트다. 샘플 ZIP의 마지막 128KiB로 중앙 디렉터리 490개 항목을 검사했다. | 실제 샘플은 실루엣·광류·분할 5종뿐이고 **RGB 영상이 없다**. [원 논문](https://pmc.ncbi.nlm.nih.gov/articles/PMC13365497/)은 사생활 보호 때문에 Zenodo에 RGB를 공개하지 않는다고 명시한다. 기존 RGB의 공개·상용 허용을 이 라이선스에서 추론하지 않았다. |
| [Synchronized Marker-based and Markerless Motion Capture](https://zenodo.org/records/18377667) | 공식 API는 CC BY 4.0, OptiTrack C3D와 두 시점의 markerless 자료를 제공한다. 최신 버전은 [19720803](https://zenodo.org/records/19720803)이다. v1 `03_markerless_data.zip` 485,784,173바이트의 중앙 디렉터리 358개 항목을 실제 검사했다. | 설명에 동기 영상이 언급되지만, 실제 검사한 markerless ZIP은 사람·앞/옆·동작별 **CSV**이며 RGB 영상은 0개다. 최신 메타데이터는 크기가 거의 같은 ZIP과 45KB 코드 파일을 보이며, 최신 ZIP의 전체 내용은 검사하지 않았다. 설명만 보고 RGB 학습 자료로 선정하지 않았다. |

## Fact — APE 프레임 정의와 미확인 사항

- 공식 `thyReadData.m`은 행 `a`의 관절과 `image%05d.jpg`의 인덱스 `a - 1`을 대응시킨다. `depth00567.jpg`는 568번째 프레임이라는 공식 설명과 일치한다.
- `thyReadSkel.m`은 프레임 수 뒤 각 행의 frame/person 값과 15개 관절의 위치·회전·신뢰도를 읽는다. 신뢰도 0은 누락/가림이다. 이 값을 버리고 항상 첫 번째 사람을 정답으로 선택하는 방식으로 바꾸지 않는다.
- 카메라 내부 파라미터, RGB-깊이 변환, 투영 왜곡, 단위와 실제 시각 대응의 재투영 검수는 끝나지 않았다. Kinect 기본 초점거리·시야각을 대입해 정합 확정으로 기록하지 않는다.
- 전체 APE 아카이브는 내려받지 않았다. 앞부분만 검사했기 때문에 아카이브 전체에 보정 파일이 없다고 단정하지 않는다.

## Procedure — 후속 선정 기준

실제 RGB, 데이터 사용 조건, 촬영/프레임 대응, 카메라 모델, 움직이는 사람을 모두 확인한 후보만 다음 단계로 보낸다. 추정 3D·그 투영 2D의 일치는 내부 일관성 검사이며 독립적인 3D 정확도나 수작업 정합 검수를 대신하지 않는다. 데이터 파일의 공개 조건과 코드·교사 모델·SMPL 자산의 조건도 별도로 기록한다.

## Fact — 실제 MPI-INF-3DHP 부분집합의 정합

- 원본 SHA-256·URL·바이트 크기: 로컬 `research/data/mpi_inf_3dhp/source/download_provenance.json`. RGB ZIP에서 카메라 0의 `video_0.avi` 58,333,426바이트만 풀었으며 다른 카메라를 전부 디코딩하지 않았다.
- 실제 `annot.mat`은 `cameras`가 0부터 시작하는 카메라 대응 배열, `frames`가 0..6415인 프레임 배열이다. `annot3`의 28관절 카메라 좌표를 쓰며, 투영과 일치하지 않는 신체 정규화 배열 `univ_annot3`는 쓰지 않는다. 보정 파일 K는 2048×2048 영상용이며 radial=0이다. 카메라 좌표인 `annot3`에 extrinsic을 다시 적용하지 않는다.
- 길이는 mm→m로 1/1000 변환한다. 이 단위 변환과 프레임 순번 대응은 [SPIN 저자의 원본 전처리 코드](https://github.com/nkolot/SPIN/blob/master/datasets/preprocess/mpi_inf_3dhp.py)에서도 확인했다. SPIN/SMPL 자산이나 학습 가중치를 받거나 실행한 것은 아니다.
- 선택한 원본 프레임 200..439의 240개에서 `annot3`→K 투영과 `annot2`의 차이는 중앙값 0.003789px, p95 1.448945px, 최대 1.743121px였다. 이 값은 **원본 라벨 내부 일관성**이다. 독립 2D 수작업 정답이 아니므로 기존 완전 정합 gate는 false로 유지한다.
- `research/runs/mpi3dhp-source-alignment-v1/source-alignment-contactsheet.jpg`의 실제 RGB 6장을 검토했다. 한 사람이 팔을 들고 런지한 뒤 일어서서 회전하며, 관절 투영이 해당 사람의 팔다리를 따른다. 이 시각 검토를 사람의 수작업 관절 측정으로 기록하지 않았다.
- AVI의 실제 디코더 PTS는 순번 0→1, 1→2, 2→5, 3→4 등으로 순번과 다르고 일부가 감소한다. 이를 정렬하거나 제거하지 않는다. 공식 README가 권고하는 순차 영상 프레임 추출과 `frames` 배열에 따라 **프레임 순번/25Hz의 명목 시각**을 명시적으로 선택하고, raw PTS·time_base·역전 수는 별도로 보존한다. 물리적 시계의 정확한 동기화를 측정했다는 주장은 하지 않는다.
- 별도 검수의 `research/runs/mpi3dhp-independent-alignment-v1/decoder-crosscheck.json`은 ffmpeg와 PyAV의 첫 440개 네이티브 YUV 프레임 MD5가 440/440 일치함을 기록한다. 독립 2D 검출기 비교에서도 같은 순번의 평균 오차 27.30px가 ±25프레임의 75.28/92.89px보다 작았다. 검출기 비교를 수작업 정답이나 정밀 물리 동기화 측정으로 바꾸어 표현하지 않는다.

## Fact — Mac 재학습 결과: 동작 재현 품질 미달

`research/runs/real-rgb-mpi3dhp-mac-v1/`에서 실제 Mac MPS로 사전 고정한 1,200 step을 86.49초에 수행했다. 전체 영상 96×96 축소, 5프레임 창, stride 2, 채널 16, 배치 8, seed 17, 속도 손실 0.03을 사용했다. 선택한 240프레임 중 창 118개가 실제로 포함한 고유 학습 프레임은 **239개(200..438)**다. 439는 원본 정합 검수에만 포함됐다. 학습에 사용한 촬영의 재현이며 미사용 촬영/인물 검증은 없다.

| 고유 학습 프레임 기준 | 결과 |
| --- | --- |
| 초기 관절 오차 | 389.90mm |
| 학습 후 관절 오차 | 234.06mm |
| 학습 평균 자세를 고정 출력한 기준선 | **214.14mm — 모델보다 좋음** |
| 모델/정답 RMS 속도 비율 | **16.15% — 움직임을 크게 억제함** |
| 속도 오차 | 모델 0.21094m/s, 정적 기준선 0.21236m/s |
| 저장 체크포인트의 별도 CPU 재추론 | 관절 오차 차이 1.68×10⁻⁸m, 239프레임 일치 |

관절 정의·카메라·순번 대응이 검수된 다른 실제 자료로 재학습은 수행했지만, 이 작은 RGB 모델이 동작을 제대로 재현했다고 판정하지 않는다. RGB 입력을 검게 바꿨을 때 출력은 달라지지만, 입력 의존성이 있다는 사실은 정확도나 충분한 동작 재현의 증거가 아니다.

- 실제 RGB·벤치마크 목표 3D·저장 모델의 CPU 예측: `reproduction.mp4`(239프레임, 25fps)와 `reproduction-contactsheet.jpg`. 25°의 같은 고정 시점으로 표시하며, 회전/스케일/PA를 정답에 맞추지 않았다. 예측은 거의 정적이고 구부러진 팔 자세를 유지한다.
- 원본 보고서·가중치는 `report.json`, `checkpoint.pt`, 별도 검증은 `independent-cpu-replay.json`이다. `experiment-provenance.json`은 정확한 명령, 고정 전처리, 라이선스/원본/코드 SHA-256을 보존한다. `source-snapshot/`의 코드 6개와 `replay_render.py`도 로컬 실행 기록에 남겼다.
- 96px 입력에서 원본 투영 관절 상자의 높이는 중앙값 32.70px(29.12..36.46), 너비는 중앙값 12.98px였다. 작은 입력과 제한된 모델 등이 후보 원인이지만 **원인을 입증한 비교 실험은 하지 않았다**. 결과를 보고 모델이나 학습 설정을 추가 조정하지 않았다.
- 단위 검사 `research.tests.test_mpi_inf_3dhp` 8개가 통과했다. unsigned 프레임 순번 역전/범위 초과와 AVI PTS 역전의 회귀 검사를 포함한다. 작성한 fixture 검사는 실제 포즈 품질 검수와 구분한다.
- 비상업 연구용 자료와 이 자료로 학습한 모델에는 상업 이용 제한이 이어진다. 원본 자료·가중치·실행 산출물은 로컬 무시 경로에 두고 Git에 추가하지 않았다.

## Procedure — 같은 고정 프로토콜 재실행

기존 출력 경로를 덮어쓰지 않도록 새 경로를 지정한다. Mac에서 MPS를 볼 수 있는 네이티브 Python 프로세스로 실행한다. 저장된 `experiment-provenance.json`은 실제 실행 명령을 보존한다.

```python
from research.motion_lab.mpi_inf_3dhp import MPI3DHPDataset
from research.motion_lab.rgb_training import train_rgb

data = MPI3DHPDataset(
    "research/data/mpi_inf_3dhp/source/S1/Seq1",
    frame_indices=list(range(200, 440)), allow_research_only=True,
    image_size=(96, 96), window_size=5, stride=2,
    clock_basis="official_zero_based_frame_ordinal_25hz",
)
report = train_rgb(
    data, None, "research/runs/real-rgb-mpi3dhp-new-run",
    allow_published_dataset=True, evaluation_protocol="reproduction_only",
    device="mps", steps=1200, max_seconds=180, velocity_loss_weight=0.03,
)
```
