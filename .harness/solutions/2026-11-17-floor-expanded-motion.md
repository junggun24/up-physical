# Floor target을 분리하고 확대 학습의 실제 실패를 남기기

**Fact:** RGB 바닥 관측을 개선하고6인 재학습과 새 S8 검증까지 실행했지만3D 품질은 실패했다. Primary의 공통 point 관절 오차는241.0→276.0mm, 전체native PCK는36.83→32.88%로 악화했다. 별도 미사용 floor150개를 모두 관측해도 prone를 standing으로 복원했다. 새 bundle은 진단용이며 default로 승격하지 않았다.

## 문제와 확인된 수정

Heavy pose는 가려진 prone를 놓쳤다. ROI/rotation으로 recall을 높이면 ceiling을 사람으로 잡았고, 두frame 확인도 기존 primary의 배경 오탐을 막지 못했다. Cropped person-class proof는 실제 chair를 score.747로 지지했다. Aggregate PCK와 negative를 통과했어도 이 후보를 채택하지 않았다. INT8 역시 negative false2개를 늘려 기각했다.

최종 whole-native YOLOX target을 필수 seed로 삼고 current RGB의 FB-LK/RANSAC으로 최대2초 연결한 뒤, fresh MP pose가 그 target과 맞아야 반환했다. Flow/pose로 semantic TTL을 연장하지 않았고 stale 좌표를 관측으로 반환하지 않았다. Flow-only feature identity 보존, white prepare-once reset, hardreacquire crop/EMA reset, source unsigned wrap과 pre-NPZ bounds를 TDD로 검증했다. Old v2/core는 수정하지 않았다.

Controlled floor S3 53→116/130, S5 10→137/150과 negative0으로 입력 practical LOCK을 했다. 좋은2D 관측은 자체3D의 깊이·방향·시간 정확도를 보장하지 않았다.

## 재현 가능한 검증 구조

56개 source 구간을 먼저 동결하고 TRAIN6명12,800 / VAL S7 600 / FINAL S8 600을 분리했다. TRAIN/VAL52개 실제 cache와 S8 source-only spec을 학습 join에 두었다. 선택 bundle 동결 후 실제 S8 cache SHA를 별도 registry로 bind했다. 추가 floor150도 학습 전에 RAW만으로 동결해 같은 campaign의 별도 진단으로 평가했다. Primary와 합치지 않았다.

Mac CPU12,000step·663.422초, VAL best9,000의220.777mm는 품질 실패라 diagnostic_only였다. 기준을 완화하거나 S8 결과로 튜닝하지 않았다. 두 전체 pipeline의 같은 GT point 오차와 전체native PCK/missing을 함께 보고했다. 독립 raw MAT mapping과 두 public CPU API의 재현 차이0을 확인하고 source·weights·assets를 snapshot/hash로 보존했다.

## Compound

- Coverage와 집계 PCK 외에 실제 target과 per-frame gross outlier를 확인한다. 다른 물체에 높은 confidence를 반환한 것을 성공으로 세지 않는다.
- 전체native 분모, common/new-only/old-only와 같은 run의 인접edge를 명시한다. 반환 subset이 달라진 모델의 조건부 평균만으로 품질 개선을 주장하지 않는다.
- 자료와 frontend 개선이 좋은3D로 이어진다고 가정하지 않는다. 이번 악화의 정확한 원인은 아직 분리하지 않았고 추가 원인 ablation은 실행하지 않았다.
- 모듈 source가 같으면 fresh gate를 반복하지 않고 마지막 hash를 확인한다. 최초 ffprobe SIGABRT와 재통과를 모두 남겼다. Python323개와 Go가 통과해도3D 품질 실패는 그대로다.

[실측·영상·public API](../wiki/floor-expanded-motion.md), [계획·완료 체크](../plans/2026-11-17-floor-expanded-motion.md). 자료와 weights는 비상업 연구 전용이며 상용 이용할 수 없다. Global translation·skin character·twist·손 방향·모든 촬영 환경의 일반화는 검증하지 않았다.
