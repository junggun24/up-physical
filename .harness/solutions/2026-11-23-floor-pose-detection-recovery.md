# 바닥 동작에서 누락된 인물의 2D 재검출

**Fact · 2026-11-23.** MuPoTS-3D의 기존 채점 291개 인물 프레임을 같은 MediaPipe 영상 설정으로 재생했다. 기존 상태 배열과 재현 상태 배열이 모두 일치했다. 148개 누락에는 모두 대상 인물의 몸통 위치와 매칭되는 원시 자세 후보가 없었다. 해당 조건은 기준 몸통 관절과 후보 관절 간 평균 거리/몸통 길이 0.40 이내로 검사했다. 몸통 신뢰도만 낮았던 누락과 인물 배정 충돌은 각 0개였다.

**Procedure.** [재검출](../../research/motion_lab/floor_pose_reacquisition.py)은 현재 RGB에서 YOLOX 사람 영역을 얻고, 자세가 없는 영역을 확대해 0°·90°·−90°를 검사한다. 이후 전체 프레임의 회전도 검사할 수 있다. 새 후보의 몸통과 신체 관절이 사람 영역에 맞는지 확인하고 이미 검출된 인물과 중복되면 제외한다. 결과 좌표는 원본 영상으로 변환한다. 3D 평가는 양쪽에 같은 시계, 가중치와 필터를 적용했다. 기준 2D 좌표는 재검출 후보가 생성된 뒤 채점용 인물 매칭에 사용했다.

**Fact.** 이전 영상에서 검출 143/291→243/291, 150mm 이내 17.41→34.38%였다. 공통 속도·깊이 오차는 1.14956→0.81355m/s, 133.61→132.93mm였다. 전체 검출 기준은 1.14956→1.29145m/s, 133.61→136.96mm였다.

**Fact.** 3DPW의 학습에 포함되지 않은 2명, 원본 240프레임에서 모든 바닥 동작 점수 구간을 RGB 검출 전에 고정했다. 바닥 175개 인물 프레임에서 검출 175→175, 150mm 이내 53.62→53.62%, 속도 0.70005→0.70005m/s, 깊이 104.31→104.31mm였다. 고정 영상 구간의 진입·이탈을 포함한 299개 인물 프레임에서 검출 285→294, 150mm 이내 46.68→48.06%였다. 공통 속도 0.69821→0.68860m/s, 공통 깊이 94.055→94.092mm, 전체 속도 0.69821→0.69997m/s, 전체 깊이 94.055→94.094mm였다.

**Fact.** 같은 3DPW 영상에 90° 회전을 적용한 통제 실험에서 검출 175→175, 150mm 이내 52.76→52.76%, 속도 0.66319→0.66319m/s, 깊이 105.06→105.06mm였다. 인물 수는 두 시퀀스가 공유하는 기준 체형 파라미터를 대조해 집계했다. 인물 프레임은 같은 시각의 서로 다른 인물을 각각 센다. 오차는 골반 상대 카메라 좌표를 기준으로 한다.

**Procedure.** [원인 재현](../../research/runs/floor-detection-work-2026-11-23/missing-reasons.json), [이전 영상 재검증](../../research/runs/floor-detection-work-2026-11-23/prior-recovery-comparison.json), [3DPW 동결](../../research/runs/floor-detection-work-2026-11-23/frozen-3dpw-evaluation.json), [3DPW 바닥 구간](../../research/runs/floor-detection-work-2026-11-23/3dpw-floor-detection-evaluation.json), [진입·이탈 포함](../../research/runs/floor-detection-work-2026-11-23/3dpw-full-context-evaluation.json), [90° 통제](../../research/runs/floor-detection-work-2026-11-23/3dpw-roll90-evaluation.json). 3DPW 자료는 [연구용 이용 조건](https://virtualhumans.mpi-inf.mpg.de/3DPW/license.html)을 따른다.
