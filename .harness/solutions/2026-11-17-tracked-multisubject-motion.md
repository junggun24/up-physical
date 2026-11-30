# 동적 person 입력·여러 사람 학습의 입력 개선과 남은3D 실패

## Fact — 결과

인물을 따라가는 image-only crop/여러 upright-SAR1 해상도와3명 TRAIN 자체3D 학습을 구현했다. Mac CPU6,000step·370.964초 후 VAL 선택 step2,000을 동결해 S5 한 번 평가했다. **품질 기준은 실패**다.1,000개 중860개만 반환했고 조건부 macro163.18mm였다.140개를 놓친 q2의138.88mm를 전체 pushup 동작의 성능으로 부르지 않는다.4clip 모두 속도 오차 기준을 통과하지 못했고 q1은 planar/깊이도 실패했다.

[최종 수치·실제 영상](../wiki/tracked-multisubject-motion.md), [실행 API](../../research/README.md#동결된-public-video-api-실행)를 현재 동작의 기준으로 삼는다. source/split과 사전 기준은 [계획](../plans/2026-11-17-tracked-multisubject-motion.md)에 있다.

## 확인한 문제와 선택

1. **사람 존재와 관절 관측을 구분했다.** visible8개 미만이라는 이유로 실제 body/torso presence가 높은 사람을 버렸다. 별도 presence body8/torso3+.5 gate를 사용하고 perjoint visibility가 부족하면 해당xy/conf/mask는0으로 유지했다. ROI의 추정 occluded image 좌표를 관측 feature라고 표시하지 않았다. Heavy VIDEO1+2초 RGB-only 과거 문맥을 TRAIN/VAL로 선택하고 S5 결과는 사용하지 않았다. S4 emit58.8%→99.8%지만 새 S5 compact pushup에서는 여전히 누락됐다.
2. **정지 붕괴를 실제로 확인하고 중단했다.** MPS v2는1,393step·190.879초 후 S4 macro274.33mm, GT 대비 속도 약0.0002~0.0009배였다. 단순히 오래 학습하지 않고 checkpoint/optimizer/RNG를 보존해 진단했다.
3. **시간독립 noise의 velocity-gradient 부작용을 검증했다.** 동일 fresh TRAIN8window에서 weighted velocity/FK-position gradient 비는1.898이었다. dropout과2D joint noise/dropout을 시간축에 공유한 독립 반사실은0.1006(clean0.0959)으로 줄였다. 같은 TRAIN motion160step은 old/locked 모두 학습해 데이터/FK 경로의 기본 도달 가능성을 확인했지만 최종 locked의 우월을 증명하지는 않았다. 이 근거로 Dropout1d와 window-shared augmentation만 수정하고 loss/lr는 유지했다.
4. **실제 더 빠른 Mac backend를 골랐다.** 같은32 균형 TRAIN step CPU1.738초 대MPS6.399초였다. 최종 CPU run은6,000step을 완료했고 자동 연장하지 않았다. backend와 완료step도 달라 전후 전체 차이를 noise 하나의 고립된 효과라고 주장하지 않는다.

## 검증 경계

TRAIN S1/S2/S3 4,800·VAL S4 500·최종 S5 1,000을 source hash/시간 구간으로 동결했다. body/mean/planar는 TRAIN-only이고 GT bbox/관절·MP image.z/world3D·camera·사람ID를 predictor에 넣지 않았다. missing은 null, GT가 tracking/window/emit을 결정하지 않았다. S5 선택/통계 fit·PA정합·검증 후 finetune은 없다.

독립 source MAT mapping/metric/planar 재채점은4clip12개 수치가 primary와 차이0이었고, 동일 image-only cache4clip CPU forward도 차이0이었다.1,000개 ID/time 보존·140개 NaN·root0·고정 bone 최대1.282e-7m를 확인했다. 실제 native RGB→detector→public API는 별도의1024×576/640×360/322×240 자료에서 실행했다. resize 평균 차이3.933mm는 GT 정확도가 아니다.

Python 전체280개·6.284초·OK·skip0: `research/runs/tracked-multisubject-verification-v3/{report.json,python-tests.log}`. 영향이 없는 Go build/vet/test/fixture의 실제 통과 기록은 `tracked-multisubject-verification-v1/go-check.log`에 있다. 최종 source SHA와280개 검사 기록은 동일했다. 기능 게이트 통과를 품질 PASS로 바꾸지 않는다.

## 남은 한계

보이는 compact floor pose의 frontend false-negative, 깊이·방향·velocity 오차를 실제로 확인했다. 일반 실영상 deep/side-leg 스쿼트도 정확하지 않았다. 데이터 양 하나가 유일 원인이라고 단정할 근거는 없다.17관절 위치 감독은 bone twist/손 방향/skin character 품질이나 전역 root 이동을 검증하지 않는다. source3D는 마커리스 재구성 benchmark이며 물리 optical-marker 측정은 아니다. 한 사람 tracking·upright SAR1 범위이고 자료/학습 가중치는 비상업 연구 전용이다.

## Review

- 가장 어려운 판단: presence 개선으로 valid 수를 늘리면서 occluded 관절을 관측된 GT처럼 만들지 않고, S5 seal과 missing 계약을 유지하는 것.
- 기각한 대안: velocity 기준/loss를 약화하거나 GT crop/world3D·test body/PA fit으로 점수를 낮추는 것. 확인한 temporal-noise 원인에 좁혀 개입했고 품질 실패는 그대로 남겼다.
- 가장 불확실한 부분: 새로운 장면·체형·가림에서의 깊이/방향과 캐릭터 회전 품질. 이번 같은 촬영환경 새 S5도 기준 실패여서 일반화 성공으로 확장할 수 없다.
