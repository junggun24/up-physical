# RGB·3D 정합 검수와 시간 창 로더

태그: **Fact / Intent / Procedure**, 2026-11-17.

## 계약과 해석

`paired_capture.py`는 실제 영상 PTS, 명시된 교정·동기화·관절 정의, 독립 2D 표식의 정합을 검사한다. `rgb_dataset.py`는 같은 대응 관계로 RGB·3D 시간 창을 반환한다. `paired_demo.py`는 직접 작성한 움직이는 막대 골격 영상을 실제 코덱으로 저장·디코딩하는 시험이다.

단안 재투영 일치만으로 깊이 정확도를 증명할 수 없다. 합성 영상과 3D는 같은 수학 장면에서 생성되므로 합성 검사는 파일·시간·좌표 처리의 일관성 증거다. 실제 촬영 교정, 사람 동작 정확도, 새로운 사람에 대한 일반화를 검증한 결과가 아니다.

## 촬영분 입력

- `motion-lab-paired-capture-v1` descriptor는 해시로 연결한 전체 촬영 manifest, clip_id, 용도, 2D 주석과 명시적 정책을 참조한다.
- 용도는 `measured_training` 또는 `synthetic_fixture`다. 합성 시험은 `--allow-synthetic`/`allow_synthetic=True`를 명시해야 하며 `measured_training_ready=false`로 남는다.
- manifest의 RGB·pose_3d·calibration·synchronization은 로컬 파일이어야 한다. 절대 경로, `..`, 디렉터리 밖 symlink, URL을 거부한다. 파일 해시는 검사 전후 확인한다.
- 전체 manifest에서 촬영·사람·원본 해시의 분할 누수를 먼저 확인한다. 그 다음 선택 촬영분의 단위·좌표축·원본 PTS·교정/동기화·권한 검토 기록을 검사한다. 작성자의 권리 승인을 법적 판단으로 대체하지 않는다.
- 3D `source_id`/`subject_id`는 manifest의 `capture_id`/`subject_group_id`와 같아야 한다. 관절 정의도 3D provenance와 pairing·주석에서 정확히 같아야 한다. 이름만 비슷한 리그를 자동 변환하지 않는다.

교정 schema는 `motion-lab-pinhole-calibration-v1`이다. `image_size=[W,H]`, 픽셀 K, `R_world_to_camera`, 미터 단위 `t_world_to_camera_m`를 기록한다. 카메라는 OpenCV의 x오른쪽/y아래/+Z깊이이며 회전은 행렬식 +1인 정규직교 행렬이다. 초기 구현은 명시적으로 왜곡을 제거한 고정 핀홀, upright SDR·정사각 픽셀만 지원한다. 교정을 재사용한 채 영상을 임의로 회전/크롭하지 않는다.

시계 schema는 `motion-lab-affine-sync-v1`이며 변환은 다음과 같다.

```text
pose_timestamp_us = scale * absolute_decoded_video_pts_us + offset_us
```

영상 시작 시각을 임의로 0으로 바꾸거나 FPS로 대체하지 않는다. 서로 다른 동기화 사건 두 개 이상과 근거가 필요하다. 사건 시각의 잔차를 직접 계산하고 영상 구간을 덮는지 검사한다. 모델 결과를 보고 오프셋을 자동 탐색하지 않는다.

2D 주석 schema는 `motion-lab-paired-2d-v1`이다. 각 주석은 실제 디코딩 영상 시각과 17개 픽셀 좌표·boolean 마스크를 포함한다. 실측용 gate에는 독립 수작업 주석이 필요하다. 검출기 추정·합성 주석을 실측 gate 승인에 쓰지 않는다. 목/머리 9·10번은 표시 근사점과 혼동되지 않도록 정확도·감독 마스크에서 제외한다.

## 정합 정책과 배치

정책에는 동기화 잔차, 3D/영상 최대 시간 간격, 재투영 p95, 전체 프레임·관절 대비 최소 커버리지, 최소 주석 프레임 수를 명시한다. 정책과 해시를 결과에 남긴다. 이번 합성 fixture의 임계값은 시험용 공학적 기준이며 촬영 품질의 범용 표준이 아니다.

3D는 양쪽 시각의 관절이 모두 유효할 때만 선형 보간한다. 외삽·긴 간격은 결측으로 남긴다. 관절 마스크의 false 자리는 유한 placeholder이며 학습 손실에서 제외해야 한다. 루트 상대 3D는 루트도 유효해야 감독한다. 실제 영상 시각의 큰 공백이나 결측 루트를 넘어 시간 창을 만들지 않는다.

배치는 `rgb[B,T,3,H,W]`, 월드/루트 상대 3D와 각각의 마스크, 원본 PTS·time_base·두 시계의 시각, 교정 행렬, 2D 주석/재투영과 감독 마스크, 출처 해시를 포함한다. RGB는 CPU float32 0..1이며 전체 프레임을 결정적으로 resize한다. `align_corners=False`의 픽셀 중심 변환을 K와 2D에도 동일하게 적용한다. 크롭·미러링·학습용 랜덤 증강은 아직 없다.

초기 로더는 짧은 촬영분을 CPU 메모리에 보관한다. 원본 RGB 캐시와 resize된 단일 float32 시간 창의 크기를 사전 제한한다. 배치·worker·중간 연산의 전체 메모리 보장은 아니다. 대규모 스트리밍 로더나 GPU 처리 속도를 검증한 것은 아니다. 데이터셋 생성 때 현재 파일로 정합 검사를 다시 수행하며 저장된 과거 통과 JSON만 믿지 않는다.

## 실행

저장소 루트에서 실행한다. 출력 경로는 매번 새로 지정한다.

```sh
.venv-motion/bin/python -m research.motion_lab.paired_demo --output research/runs/rgb-pairing-demo-new
.venv-motion/bin/python -m research.motion_lab.paired_capture research/runs/rgb-pairing-demo-new/clean/paired-capture.json --allow-synthetic --output research/runs/rgb-pairing-demo-new/recheck.json
```

실제 촬영분은 합성 opt-in 없이 descriptor를 검사한다. 영상·3D·주석·교정·동기화 자료를 별도로 확보하고 사람의 검수를 받아야 한다. 기존 CMU 모캡 inventory는 RGB 쌍이 없으므로 이 로더의 실측 학습 자료가 아니다.

## 검증과 환류

선택 촬영분 준비 검사 우회와 일부 캐시 프레임만 넣어 커버리지를 부풀리는 우회를 독립 재현한 뒤 수정했다. 전체 manifest 누수 검사 후 선택 촬영분 준비를 확인하며, 캐시를 재사용할 때도 실제 영상의 전체 디코딩 PTS·time_base·프레임 수와 비교한다. 두 번째 순회는 RGB 변환 없이 시각만 확인한다.

최종 합성 실행은 `research/runs/rgb-pairing-demo-v2/`다. 12개 가변 간격 프레임의 원본 시각 5,000,000~5,367,000µs를 보존했고 10개 창·RGB 배치 `[2,3,3,48,48]`를 읽었다. 정상 재투영 p95는 0px, +100ms 동기화 오염은 잔차 불일치로 거부, +0.5m 카메라 이동 오염은 p95 약15px로 거부됐다. 세 모듈의 현재 코드 해시가 summary와 일치하는 것을 별도로 확인했다. `measured_training_ready=false`, 실제 검수 RGB·3D 쌍은0개다.

최종 연구 테스트165개(7.418초, skip0)와 Go build/vet/test·fixture gate가 통과했다. 실제 Node·Three.js·GLB 회귀도 실행했다. Go는 새 임시 GOCACHE를 썼고 DB·스토리지 실통합 시험은 활성화하지 않았다. 음수 원본 PTS 보존과 캐시 부분집합 거부를 독립 회귀로 추가했다.
