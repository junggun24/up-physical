# 동적 인물 입력과 여러 사람 3D 학습

구현·Mac 학습·동결 후 새 S5 평가는 실행했지만 **고품질3D 기준은 실패**했다. 선택 모델은 진단용이다.
최신 필수 검증은 Python280개·6.284초·OK·skip0, Go build/vet/test/fixture 통과이며 최종 source SHA가 같다.
확인한 실패와 temporal-noise 해결 근거를 [solution](../solutions/2026-11-17-tracked-multisubject-motion.md)에 환류했다.

## Fact — 최종 결과

Mac CPU의 실제6,000step·370.964초 run을 완료했다. 같은32 TRAIN step의 CPU1.738초/MPS6.399초 비교로 CPU를 골랐다. VAL의 최저 macro오차 step2,000(225.384mm)을 동결했지만 모든 사전 조건을 통과한 후보가 없어 **diagnostic-only**다. 최종 step6,000의VAL은238.175mm였다. 자동 연장 없이 종료했고 S5는 이 하나의 가중치로만 primary 평가했다.

| S5 구간/관찰 동작 | native/반환 | 조건부 FK오차 | 같은 point TRAIN mean | 같은 point planar | 깊이 MAE/zeroZ | 판정 |
| --- | ---: | ---: | ---: | ---: | ---: | --- |
| q1 걷기·회전 | 250/250 | 194.27mm | 246.08mm | 174.07mm | 128.12/127.04mm | FAIL: planar·깊이·속도 |
| q2 pushup·일어서기 | 250/110 | 138.88mm | 173.32mm | 161.13mm | 71.49/124.37mm | FAIL:44%반환·속도·일부 팔/다리 |
| q3 의자·숙임 | 250/250 | 144.13mm | 280.75mm | 303.24mm | 68.10/136.21mm | FAIL:속도·후반 팔 |
| q4 쪼그림·균형 | 250/250 | 175.43mm | 239.08mm | 248.46mm | 91.43/151.50mm | FAIL:속도 |

전체1,000 native frame·14,000 GT core joint point를 모두 유지하고860개 frame에 반환했다. clip 동일가중 **163.18mm는 반환 subset에 조건부**다. q2의140개 missing을 빼서 전체 동작의 성능이라고 하지 않는다. q2 전체 GT point에서 TRAIN mean331.04mm/planar319.49mm이지만, 모델138.88mm와 공정하게 비교하는 baseline은 같은 반환 subset173.32/161.13mm다. 모든 원본/조건부 baseline을 보고서에 별도로 보존했다.

GT 대비 RMS속도는 q1/q2/q3/q4=0.952/0.800/2.107/1.270배다. 그러나 평균 속도 오차는0.880/0.765/0.347/0.407m/s로, 같은 edge 정적 오차0.738/0.665/0.213/0.271m/s의90% 이하라는 기준을 **모두 실패**했다. 움직인다는 사실이 올바른 시간·방향 복원이라는 뜻은 아니다. q1은 zeroZ/planar보다 나빠 깊이 개선도 통과하지 못했다.

실제4개 source/crop/GT/예측 그림을 독립적으로 봤다. q2 처음4682·중간4807의 눈에 보이는 pushup/낮은 자세를 놓쳤고, q3 의자는 팔/몸통 방향이 어긋났다. q1/4도 움직이지만 팔/다리와 방향이 원본과 다르다. 다음에 해결할 확인된 문제는 compact pose 검출 누락과 깊이·방향·시간 오차이며 자료 양 하나가 유일 원인이라고 단정하지 않는다. S5를 본 뒤 수정/재학습하지 않았다.

실제 결과:

- [걷기/회전 영상](../../research/runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q1.mp4)
- [pushup 누락 영상](../../research/runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q2.mp4)
- [의자/숙임 영상](../../research/runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q3.mp4)
- [쪼그림/균형 영상](../../research/runs/tracked-motion-temporal-coherent-mac-v3/final-S5-test/source-render/S5-Seq1-cam0-q4.mp4)
- [public API 실행법](../../research/README.md#동결된-public-video-api-실행)

## Check — 독립 최종 재현/누수 검수

`tracked-multisubject-independent-final-qa-v1/report.json`에서 source MAT를 별도17관절로 구성하고 metric/planar 계산을 독립 구현했다.4clip의12개 핵심 수치는 primary와 차이0이었다. hash-bound public `predict_cache`로4clip 전체 CPU 재추론도 차이0, source ID/time/mask 일치,140개 missing은 전부NaN, root0·bone 최대오차1.282e-7m였다. 이는 고정 image-only feature의 CPU 재현이며 RGB detector를 다시 실행했다고 하지 않는다. 전체1,000개를 유지하고 체크포인트/통계/ROI/test fit이나PA정합을 하지 않았다.

최종 bundle SHA는 `51f073362e55cbfa6629d25bfb62c97d80ba87734fe732b3390875a1daeadb63`, 선택 checkpoint SHA는 `98e95b8c9427ba2fbfde1ad83cf5d2f88f1ca67649bb6c32590f719f4f57d829`다. bundle 구성 파일은 QA 전후 동일하고 현재 전체 module/test/runner SHA가280개 통과 기록과 일치했다. 최종 primary consumed marker는1회이며 독립 replay/재채점은 선택에 쓰지 않았다.

## Check — 실제 여러 해상도 public API

같은 동결 bundle의 `predict_video`로 실제1024×576·640×360 스쿼트300개씩과322×240 걷기154개를 처리했다. 스쿼트 양쪽300/300개를 반환했고 native/resize의 원래 rationalPTS가300개 모두 같았다. 같은 frame 예측 차이는 평균3.933mm·p9512.631mm·최대45.812mm로 **resize 민감도이며 GT 정확도가 아니다**.3D GT가 없어 정확도/PASS를 계산하지 않았다.

CMU154개 중74개를 반환하고, 이미 확인한 빈 화면80..153의74개는 모두 null이었다. 실제 스쿼트의 deep/side-leg 자세는 예측이 서 있는 모양에 가까워 부정확했다. 자동 crop/일반 해상도 지원과3D 품질을 분리한다. 실제 report는 `tracked-general-resolution-public-api-v2/report.json`이며 [스쿼트 비교 영상](../../research/runs/tracked-general-resolution-public-api-v2/squat-native1024x576/RGB-crop-own3D-front-side.mp4)과 [걷기/부재 영상](../../research/runs/tracked-general-resolution-public-api-v2/CMU-walk322x240/RGB-crop-own3D-front-side.mp4)을 보존했다. 이 두 자료는 알려진 frontend 개발 사례이며 blind S5와 섞지 않는다.

## Intent / 범위

[사전 계획](../plans/2026-11-17-tracked-multisubject-motion.md)에 따라 고정 crop을 image-only 인물 추적으로 바꾸고, RGB+image2D/conf/mask·상대dt를 받는 자체3D TCN/FK를3명으로 학습한다. MediaPipe2D frontend는 사전 학습 자산이며, 자체3D는 무작위 초기화다. image.z/world3D·3D 교사·GT bbox/관절/root/사람ID를 predictor 입력으로 쓰지 않는다. 입력·모델·자료를 함께 바꾼 pipeline 개선이며 한 요소의 일반적 인과 효과를 입증했다고 하지 않는다.

## Fact — source·split 동결

`research/runs/tracked-multisubject-protocol-v1/source-segments-frozen.json` SHA는 `561097f11d8cfbd00adabd57d601ae4c9b9d23341d46ff040940435defd90169`다. TRAIN은S1/S2/S3 4,800 native프레임, VAL S4 500, 최종S5 1,000이다. frame 수/실제25·50fps의1/8·3/8·5/8·7/8 중심에 TRAIN12초·VAL/FINAL5초를 고정했다. 공식 activity label은 없어 raw에서 관찰한 걷기/회전·숙임/바닥·의자·쪼그림/균형 동작으로 설명한다.

20개 raw source-only 그림을 실제로 확인했고 구간/역할/원본 SHA를 독립 검수했다. 선택 GT invalid0이며 S3의 RGB 없는 마지막 GT행은 선택되지 않는다. 이후 invalid가 있다면 mask로 남기고 source구간을 옮기거나 어려운 frame을 삭제하지 않는다. Source2D camera consistency는20clip p95최대2.246px, joint최대15.584px였다. 이는 source3D 투영과 출처2D의 일관성이고 독립 수작업/광학 마커 정확도 인증은 아니다.

S1/S2는 이전 작업에서 이미 본 사람으로 이번에는 TRAIN이다. S4는 선택에 사용하는 VAL이고 blind test가 아니다. S5의 raw source 품질 검수는 허용하지만 tracking quality/3D 결과로 모델·전처리를 선택하지 않는다. 최종 checkpoint/config/source freeze 후 하나의 checkpoint로만 평가한다. 알려진 스쿼트1024×576·CMU걷기322×240은 tracking 설계에 사용된 호환성/정성 사례이며 blind3D 일반화 증거가 아니다.

독립 registry는 `split-registry-frozen.json`, 실제 join검수는 `independent-registry-audit.json`에 있다. v1 join의20개 source/역할/fps/구간/cache hash는 계획과 일치했고 person/capture/range누수0이었다. S5 cache는 opaque hash만 확인했고 feature/quality를 읽지 않았다.

최종 v2 join `supervised-manifest-v2.json` SHA는 `de802640a0ca7ee4d711ad00f172f5da6bc0bac2c22572b99c76604fbc1e1bff`다. 독립 `independent-v2-registry-audit.json`에서 동일20개 source/역할/fps/구간과 opaque cache manifest hash를 확인했고4,800/500/1,000 native 및 사람/capture/source split 분리가 유지됐다. S5 tracking manifest는 byte hash만 계산했고 JSON 품질/feature 배열은 열지 않았다.

## History — v1 입력 실패를 먼저 중단

IMAGE frontend의 TRAIN 유효관측4,143/4,800=86.31%, S4 VAL emit coverage58.8%였다. 사람 존재에도 웅크림·의자 기대기·바닥 자세를 놓치는 false-negative를 raw로 확인했다. missing을 전부 사람이 사라진 올바른 abstention으로 부르지 않는다.

MPS v1의 마지막 관찰 로그는200step·45.87초였고 이후EXIT130으로 종료됐다. 정확한 전체 프로세스 시간은 확인되지 않았으며 완료 학습/선택 모델이 아니다. 알려진 입력 실패에600초를 모두 쓰지 않고, TRAIN/VAL 근거로 frontend를 개선하도록 기술 계획을 수정했다. 당시 S5는 sealed였고 원본20구간·3D 모델/loss·기준을 바꾸지 않았다. 당시 계획했던 조건부 연장은 이후 철회하고 최종 수정 run은600초/6,000step 한 단계로 종료했다.

같은 Full자산/.5 confidence/body8의 TRAIN IMAGE→VIDEO probe는 웅크림36→95/100, 의자36→84/100, 바닥16→41/100이었다. 개선됐지만 충분하지 않다. CMU empty80..153의 phantom은0이었다. 새VAL/S5 결과 전에 모든clip의 고정2초 RGB-only preroll을 동결했다. 추가RGB는 TRAIN800·VAL200·FINAL400이며 frontend에만 쓰고 own3D 입력/GT/loss/점수 core4,800/500/1,000은 유지한다. Full/Heavy VIDEO 비교도 같은5개 TRAIN/알려진 부재 사례와 같은 preroll에서 수행한다.

Full/Heavy의 동일 preroll 비교에서는 Heavy가 높은 image body/torso presence를 반환해도 관절 visibility8개 미만이라는 이유로 실제 사람을 버리는 경우를 확인했다. 존재 여부와 관절 관측 가능성을 분리하는 수정을 TRAIN/알려진 부재 사례로 검증했다. occluded 관절은 feature xy/conf/mask0을 유지하고 image ROI 추정과 관측 feature를 구분한다. S5 품질을 보고 선택하거나 coverage/3D 기준을 낮추지 않는다.

Presence 분리 후 Heavy VIDEO1의 TRAIN hard pose는100/100·100/100·87/100이었다. 바닥 Full62/100보다 좋아졌고 작은 probe를100%로 만들기 위한 ROI retry는 추가하지 않는다. Heavy VIDEO1+presence(body8/torso3)+.5 confidence+2초preroll을 선택했고 CMU empty negative와 S4 각clip emit90% 이상을 확인한 후 실제 학습했다. 동결 hash와 최종 결과는 위에 기록했다.

v2 effective backend는 top-level `running_mode=VIDEO`, `num_poses=1`, `model_variant=Heavy`, 별도 presence policy를 사용한다. 내부 `image_tracking`은 역사적 v1 crop/white/EMA 설정을 보존하므로 `detector_mode=IMAGE_CPU_num_poses2`와 `min_visible_body_joints=8` 문자열이 남아 있다. 이 legacy 필드를 v2 runtime 모드나 사람 존재 판정이라고 해석하지 않는다. 실제 v2는 `PresencePersonTracker`와 VIDEO1 backend로 override하며 새 schema/config/code/asset hash를 고정한다.

독립 S4 실제 cache 검수에서 전체500개를 유지하고 q1/q2/q3/q4의 emit은125/124/125/125개(100/99.2/100/100%)였다. 독립 구현한 source/time/state barrier·9/4 tail·최소5관측 window가 실제 공용 helper와 일치했다. `independent-val-frontend-v2-audit.json`에 기록했다.12개 실제 입력 crop을 본 `independent-VAL-v2-input-crops.jpg`에서도 걷기/팔들기/숙임/의자/균형 자세에서 인물을 따라가는 것을 확인했다. 이는 입력 검증이며 자체3D의 정확도나 S5 일반화 통과를 뜻하지 않는다. CMU empty80..153은 Full/Heavy 모두 raw pose/valid0이었다.

TRAIN 전체 image-person-present는4,633/4,800(96.52%), own3D temporal context까지 갖춘 emit 가능 frame은4,620/4,800(96.25%)다. missing raw 사례를 실제로 보니 S1 카메라 왼쪽으로 일부 이탈, S2 완전히 빈 화면, S3 눈에 보이는 compact pushup detector miss가 섞여 있었다. 전체 native coverage가 사람 부재의 올바른 null도 포함하며 모든 missing이 detector false-negative인 것은 아니다. 관측되지 않은 관절을 pose feature로 채우거나 원본 구간을 삭제하지 않았다.

## Procedure — 평가에서 숨기지 않을 것

현재 missing은 언제나 null이다. 짧은≤3개 gap의 masked context는 허용하지만 state2/긴lost/시간·sourceID gap을 넘지 않는다.9개 중5개 이상 RGB관측·현재valid일 때만 pose를 내고, run<9는 insufficient-context다. 이 helper를 data/train/eval/publicAPI에서 공유한다. GT mask는 이 판단에 들어가지 않는다.

전체 native 예측 coverage90%·조건부 FK오차/속도·팔/다리·고정 bone·TRAIN-fitted planarXY/zeroZ 대비 깊이 기준을 함께 판정한다. missing을 빼서 좋은 frame만의 평균을 전체clip 성공처럼 보고하지 않는다. TRAIN 통계는 사람/구간 균형 mean·median이고 VAL/FINAL body/mean/scale/PA fitting은 없다. 독립 TRAIN mean/body reference와 구현 차이는 각각2.11e-8m·3.29e-8m였다.

다양한 native 픽셀 크기의 upright/SAR1만 지원하고 metadata회전/non-unitSAR는 별도 decodeguard에서 거부한다. 자동 회전/SAR 변환을 구현했다고 하지 않는다. MPI 원시 비단조PTS와 ordinal/fps시계, 일반영상의 원래monotonicPTS를 구분한다.

감독과 정확도 범위는17관절의 위치·깊이·고정 bone 및 skeleton 재생이다. 관절 위치만으로 bone 축 twist나 손 방향을 확정할 수 없어 해당 회전/skin character 품질을 GT로 검증했다고 하지 않는다. 동시에 여러 인물의 identity를 보존하는 reID 기능도 없고,3명을 학습했다는 것은 한 번에3명을 추적한다는 뜻이 아니다.

새 frontend·실제 완료 학습·VAL선택·S5단일 평가·고정 feature CPU 재현·실제 영상·전체 게이트는 위 최종 결과에 기록했다. 품질 판정은 FAIL이다.

## History — 실제 v2 자체3D 학습도 정지 collapse

새 frontend의 실제 MPS 학습은1,393step·190.879초(VAL 포함)에서 safe stop했다.299,361 parameter 모델의 최신 S4 macro오차274.329mm이고4clip 모두 TRAIN mean보다 나빴다. 목표 대비 RMS속도0.000177~0.000932배여서 움직임 복원을 성공이라고 할 수 없다. `tracked-motion-mac-v2`에 checkpoint/optimizer/RNG와 실패 기록을 보존했고 당시 S5는 열지 않았다.

독립 `tracked-collapse-independent-diagnosis-v1/{report.json,fresh-init-report.json}`는 같은8개 TRAIN window에서4가지 noise 상태의 loss gradient/속도를 측정했다. fresh init의 weighted velocity/FK-position gradient 비는 clean0.096→dropout0.703→augmentation1.344→combined1.898이었다. checkpoint1393의 clean FK속도는0.000152m/s 대GT0.7784m/s이고 dropout만 켜면0.1021m/s가 되어 stochastic variation을 동작 회복과 구분해야 했다. 이는 noise가 학습 gradient를 바꾸는 실제 증거이며 단일 batch만으로 유일 원인을 확정한 것은 아니다. feature/head 및 controlled overfit 근거로 좁힌 변경을 승인하고 다시 학습했다. source/split/기준과 선택 전 S5 seal을 유지했다.

시간공유 Dropout1d와 window-shared joint noise/dropout을 함께 적용한 독립 반사실 진단은 같은 fresh batch의 velocity/position gradient 비를1.898→0.1006으로 줄였다(clean0.0959). 같은 TRAIN window160step에서는 old/locked 모두 실제 동작을 학습했고 최종 old30.68mm 대locked32.90mm여서 최종 우월/유일 원인을 증명하지 않았다. 이 근거로 시간공유 noise만 수정하는 좁은 실험을 승인했고 loss/lr/body/source/split/품질 기준은 유지했다.

실제32 균형 TRAIN step의 CPU1.738초 대MPS6.399초를 확인해 Mac CPU를 선택했다. 최종 run `tracked-motion-temporal-coherent-mac-v3`는 fresh seed17·6,000step/370.964초로 완료됐고 자동 연장하지 않았다. backend/학습 step도 달라질 수 있으므로 이전 MPS 대비 변화의 전체를 noise 하나의 인과 효과라고 하지 않는다. S5는 새 선택 checkpoint를 동결하기 전까지 열지 않았고 이후 위에 기록한 한 번의 primary 평가만 했다.

## Check — source 동결 시 기능 게이트

`research/runs/tracked-multisubject-verification-v1/report.json`과 원시 log에 새 기능의 전체 검증을 보존했다. `bash .harness/runners/check-motion-lab.sh`는276개·15.021초·OK·skip0, `GOCACHE=/private/tmp/up-physical-tracked-multisubject-qa-go-cache bash .harness/runners/check.sh`는 build/vet/test/fixture 모두 통과했다. 두 검사 전후 전체 research module/test와 runner SHA가 같았다. 이는 기능/계약 검증이고3D 품질을 인증하지 않는다. 최종 결과 생성 후 현재 source SHA를 이 동결 기록과 다시 비교하며 source가 바뀌면 필요한 게이트를 새로 실행한다.

이후 fully-occluded presence 회귀와 source-only 학습 coverage 보고/회귀를 보강한 최종 동결에서 Python 전체를 다시 실행해 **277개·6.892초·OK·skip0**를 확인했다. `tracked-multisubject-verification-v2/report.json`과 `python-tests.log`가 실제 기록이며 실행 전후 SHA 및 담당자의 absolute freeze 이후 현재 SHA가 모두 일치했다. 변경 범위는 trainer와 두 Python test이고 Go/source runner는 그대로여서 기존의 실제 Go 통과 기록을 유지한다.

시간공유 noise/version/legacy load 수정 뒤 최종 Python 전체는 **280개·6.284초·OK·skip0**이며 `tracked-multisubject-verification-v3/{report.json,python-tests.log}`에 보존했다. 변경된 model/trainer/두 test를 포함해 실행 전후 source SHA가 일치했다. Go와 runner를 바꾸지 않은 Python 변경이어서 이전 실제 Go 통과는 영향을 받지 않는다.
