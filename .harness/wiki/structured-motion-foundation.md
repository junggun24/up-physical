# 고정 골격·촬영 계약 기반 재구축

태그: **Fact / Intent / Procedure**, 2026-11-17.

## Fact

- `structured_body.py`는 새 고정 골격과 6D 회전→SO(3)→FK 디코더다. v2 중점 관절과 동일한 스키마가 아니다.
- `structured_fit.py`는 알고 있는 정답 3D에 매 프레임 회전을 맞추는 표현력 진단이다. 골반 경로와 클립의 중간 뼈 길이를 정답에서 가져온다. RGB 추론, 새 사람 일반화, 체형 추정 능력을 평가하지 않는다.
- MPS에서 400step씩 실행한 걷기86프레임/균형90프레임/펀치90프레임의 동일 정답 평균 피팅 잔차는 각각1.122/4.093/2.583mm였다. 실행 시간은12.714/9.554/9.151초, 최대 수치적 뼈 길이 편차는 약1.20e-7m 이하였다. 접지·해부학적 관절 제한·비틀림 정확도는 미검증이다.
- 결과는 `research/runs/structured-foundation-{walk,balance,punch}-v1/fit.json`에 보존한다. 이 수치를 기존 실제 영상 복원 성능과 비교해 개선율로 보고하지 않는다.
- `capture_manifest.py`는 로컬 파일 SHA256, 촬영/사람/원본 해시 분할 누수와 명시된 데이터·권리 상태를 검사한다. `metadata_ready`는 선언된 체크리스트와 바이트 무결성만 뜻한다. 법률 판단과 실제 RGB·3D 정합 검증 플래그는 항상 false다.
- 동일 촬영의 다른 카메라·잘라낸 클립은 같은 capture_id를 사용한다. 같은 사람의 여러 촬영은 같은 subject_group_id를 사용한다. 원본 동작 SHA256은 source_hashes로 유지하며 공용 리그/캘리브레이션 해시는 동작 원본으로 넣지 않는다. ID 선언 오류·별도 재인코딩은 자동 판별하지 못한다.
- 장소·카메라 공유는 경고다. 경고가 없는 것만으로 독립 촬영 시험이 성립하지 않으며, 모든 분할을 unassigned로 둔 초안은 평가 세트가 아니다.
- 실제 로컬 inventory는 CMU 모캡3개만 `mocap_only`로 기록했다. 파일3개의 해시가 일치했고 RGB·캘리브레이션·동기화·신규 권리 검토가 빠져 준비 게이트가 거부했다. 장면/카메라를 모르면 null로 남긴다.

## Intent

좌표 회귀 출력에 사후 보정을 넣어 성능을 좋게 보이게 하는 대신, 다음 모델의 출력 구조와 데이터 증거부터 준비한다. 고정 길이는 필요한 구조적 성질이지만 자세 정확도 자체는 아니다. 기존 TCN·실제 영상 실패 결과는 변경하지 않는다.

## Procedure

```sh
.venv-motion/bin/python -m research.motion_lab.capture_manifest research/data/capture-manifest-existing-v1.json
.venv-motion/bin/python -m research.motion_lab.capture_manifest research/data/capture-manifest-existing-v1.json --require-ready
```

두 번째 명령은 현재 inventory에서 의도대로 exit1이다. 신규 촬영 manifest는 파일이 있는 공통 디렉터리 아래에 놓고 자산 경로를 그 디렉터리 기준으로 쓴다. 절대 경로·`..`·외부로 나가는 symlink·URL을 거부한다. JSON에는 schema_version과 clips, 각 클립에는 clip/capture/subject_group/scene/camera ID, split, label_kind, rights, pairing, source_hashes, assets를 명시한다. 예시는 로컬 inventory와 `test_capture_manifest.py`를 참고한다.

첫 실제 RGB 학습 전에 동기화 잔차·재투영·가림·관절 매핑 검수 기준을 별도로 고정해야 한다. 현재 게이트는 동기화 수치를 기록했는지만 확인하며 측정 잔차의 품질 기준을 대신하지 않는다.
