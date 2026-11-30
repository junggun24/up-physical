# 동적 인물 입력·여러 사람 학습·새 사람 최종 검증

**최종 상태: 구현·Mac 학습·새 S5 검증은 실행 완료, 고품질3D 판정은 FAIL.** 아래 사전 승인/한도는 시간 순서의 기록이며 이후 revision으로 대체된 자동 연장은 실행하지 않았다.

최종 Mac CPU6,000step·370.964초, VAL 선택 step2,000은225.384mm의 진단용 checkpoint였다. 동결 후 S5 한 번:1,000 native 중860 반환, 조건부4clip macro163.177mm. q2는 보이는 pushup 자세를 놓쳐110/250 반환이며,4clip 모두 속도 오차 기준 실패, q1은 planar/깊이도 실패했다. S5 이후 수정/재학습하지 않았다. 별도 raw MAT 재채점/4clip 고정 feature CPU replay 차이0, source ID/time/mask 일치, source SHA는 최신 Python280개·skip0/Go 통과 기록과 일치한다.

[최종 결과·영상·한계](../wiki/tracked-multisubject-motion.md), [public API 실행법](../../research/README.md#동결된-public-video-api-실행), [비자명한 해결 근거](../solutions/2026-11-17-tracked-multisubject-motion.md)를 보존했다. 일반 해상도 스쿼트1024/640px는 각각300/300 반환, CMU의 확인된 빈 화면74개는 전부 null이었다. 이는 입력 기능 검증이며 실제 deep/side-leg3D 품질은 여전히 부정확하다.

승인: 사용자 / 2026-11-17 추가 요청 — 일반 해상도 영상에서 사람을 따라가는 입력을 만들고,3명·여러 동작으로 Mac 학습 후 새로운 사람에게 검증한다. 공개 비상업 연구 자료/기존 환경을 사용한다. 설치·유료 GPU/클라우드·커밋·푸시·배포는 범위 밖이다. 기존 E2 가중치·원본·실패 기록은 보존한다.

**승인(기술): eng-review CONDITIONAL / 2026-11-17.** 아래 설계의 TDD 구현은 즉시 진행한다. 실제 학습은 source/split·tracker 입력 계약·loss 계수·TRAIN 통계·VAL 선택 규칙을 동결하고 source-only 검수를 마친 뒤 실행한다. S5는 tracker 설정/전체 pipeline과 최종 checkpoint 동결 후 최종 평가에 한 번 사용한다. 사용자에게 같은 범위의 승인을 다시 요청하지 않는다.

## Fact / 목표

이전 E2는 학습239프레임42.9mm였지만 같은 촬영 새 구간424.0mm, 다른 사람257.5mm로 실패했다. 고정 crop은 움직이는 사람을 놓쳤고, 사람이 들어 있어도 일반화가 부족했다. 단순히 프레임/신체 비율을 GT에 맞춰 점수를 낮추지 않는다.

이번 변경은 입력·모델·학습 자료를 함께 개선하는 새 pipeline이다. 각 요소의 독립적인 인과 효과를 입증한 실험이라고 하지 않는다. 사전 학습 MediaPipe는 **image2D 좌표/신뢰도만** 제공하고, 자체3D 모델은 무작위 초기화부터 학습한다. MP image.z/world3D나 외부3D 교사/가중치·SMPL 자산을 사용하지 않는다.

## Source / split 동결

`research/runs/tracked-multisubject-protocol-v1/source-segments-frozen.json`

SHA-256: `561097f11d8cfbd00adabd57d601ae4c9b9d23341d46ff040940435defd90169`.

- TRAIN: S1/S2/S3 Seq1 camera0, 각4구간×12초. 총4,800 native프레임(S1/S2 25fps, S3 50fps).
- VAL: S4 Seq1 camera0,4구간×5초,25fps·500프레임. checkpoint 선택/단 한 번의 연장 판단에만 사용한다.
- FINAL: S5 Seq1 camera0,4구간×5초,50fps·1,000프레임. 모델/전처리 선택에 쓰지 않는다.
- S1/S2는 이전 작업에서 이미 본 사람이고 이번에는 TRAIN이다. S4는 VAL 선택에 쓴 뒤 blind test가 아니다. 새로운 blind3D 최종 검증은 S5만이다.
- 기존 스쿼트1024×576·CMU걷기322×240·S1 움직임 예시는 tracking 개발/호환성 점검에서 이미 본 입력이다. 자체3D 학습에는 넣지 않지만 blind 일반화 결과로 부르지 않는다.

실제 MAT에는 공식 activity label이 없다. 영상 frame 수N의1/8·3/8·5/8·7/8 중심을 **floor(N×분율)**로 고정했다. 길이L은 초×실제fps, 시작=center−floor(L/2), 끝=start+L이다. 이4개를 공식 동작4종이라고 이름 붙이지 않는다. raw source-only 그림에서 관찰되는 여러 자세/움직임을 별도로 기록한다.

GT 오류 때문에 구간을 이동하거나 어려운 프레임을 삭제하지 않는다. raw3D finite·카메라Z>0 관절만 GT mask를 가진다. 양 hip 중 하나가 invalid면 root-relative frame GT는 unscorable이다. GT mask는 loss·통계·점수에만 쓰며 tracker/NN 입력과 예측 유효성에 넣지 않는다. native 전체 개수·GT coverage·RGB 예측 coverage를 독립 보고한다. 전체 GT가 없는 clip은 source-unscorable이며 모델 성공이 아니다. 실제 선택한20구간은 현재 GT invalid0이다. S3의RGB12488장 대GT12489행 중 RGB 없는 마지막 GT행은 선택하지 않았고 원본에 그대로 남긴다.

## 이미지 전용 추적 / 시간 / missing 계약

- MediaPipe image.xy·visibility/presence만 사용해 현재 사람과 동적 bbox를 정한다. GT2D/GT3D/bbox/사람 ID를 tracking에 쓰지 않는다. world3D/image.z를 읽지 않는 회귀를 둔다.
- 서로 다른 **upright square-pixel native 해상도**를 지원하고 원래 PTS·fps·SAR/회전 메타데이터를 확인한다. 현재 tracker는 RGB HWC 좌표만 처리하므로 별도 video decode guard가 non-unit SAR/회전 영상을 명시적으로 거부해야 한다. 자동 SAR/회전 변환을 구현했다고 주장하지 않는다. 현재 MPI·DVIDS·이미 square-pixel로 변환된CMU는 SAR1/회전0이며 이 조건에서 crop 좌표 변환을 검증한다. MPI의 비단조 AVI는 공식 ordinal/fps 시계와 원시PTS를 별도 보존하고 임의 정렬하지 않는다.
- 현재 사람 없음/lost/ambiguous는 null pose다. 이전 bbox만 유지한 상태를 새로 관측한 valid pose처럼 쓰지 않는다. **짧은 missing≤3개는 masked context로 허용**하지만 현재 missing frame은 항상 null이다. state2(3개 초과 missing 뒤 재획득), 긴 lost, source frame ID/시각 gap은 hard barrier이며 다른 사람/재획득 전후를 연결하지 않는다.
- 모델 window9·stride4에 마지막 window를 추가한다. barrier 사이 run<9는 `insufficient_context`로 missing이다.9개 창 안에서 **현재 RGB-observed가 true이며 총5개 이상 RGB-observed**인 경우만 현재 frame pose를 낸다. 중간 missing을 GT/이전3D pose로 채우지 않는다. 이 image-only window/emit helper를 data·train·eval·public API에서 공유하며 GT mask가 창/유효성을 바꾸지 않는 회귀를 둔다.
- 실제 사람 부재가 있는 알려진 CMU 걷기에서는 missing이 정답 동작일 수 있다. 이 정성 검사를 benchmark의 사람 존재 clip coverage/3D 정확도와 섞지 않는다.
- S5 raw source의 신원/타이밍/GT 품질 검수는 허용한다. **S5 feature extraction 전 tracker config를 동결**하고, S5 tracking coverage나 모델 결과를 보고 threshold/ROI/clip을 고치지 않는다.

## 자체3D 설계 / 학습 고정값

- 약0.28M: RGB96 경량CNN + canonical17 image2D xy/conf/mask·image-only frame validity·상대dt →128 feature, residualTCN2블록(dilation1/2),9프레임.
- 주 출력은 자체6D 회전→고정 FK17관절이다. 직접XYZ 보조 head는 학습에만 사용하며 최종 결과를 GT에 맞춰 최적화하지 않는다.
- Loss: FK position MSE1, 직접XYZ 보조0.5, 실제dt velocity MSE0.03. 머리/목 display proxy는 감독/정확도에서 제외한다.
- Adam lr0.0025·weight decay1e-5·gradient clip5, batch8·seed17. 실제 첫 학습 전 구현 설정과 계획의 일치를 확인한다. 넓은 hyperparameter 탐색을 하지 않는다.
- Sampling은 사람→그 사람의4구간→window 균등이다. S3의50fps가 표본 수만으로 두 배 지배하지 않게 한다. person/clip ID는 sampler metadata일 뿐 NN feature가 아니다.
- TRAIN mean은 구간 평균→사람 평균→3명 평균으로 고정한다. FK 몸 길이도 TRAIN 유효 bone의 구간 중앙값→사람 중앙값→3명 중앙값이다. VAL/FINAL body/평균/카메라 fitting을 하지 않는다.
- TRAIN만 augmentation:9장 window 전체에 같은 brightness±.1·contrast[.8,1.2]·channel gain[.9,1.1]. crop image2D의[0,1] 폭 기준Gaussianσ.01 및 joint dropout.10(해당xy/conf/mask0), geometry flip 없음. 실제 cache xy는[-1,1]이므로 같은 noise는σ.02이며,[0,1]로 바꿔σ.01을 더하고 되돌리는 구현도 동등하다. root-centred x-right/y-up2D feature 변환을 명시한다. RGB 관측 교란이며 target 위치/시간/GT mask를 바꾸지 않는다.

## 3D·motion·coverage의 사전 기준

각 VAL/FINAL clip에서 native 전체 개수·유효 GT·유효 예측·공동 유효 point/edge를 함께 보고한다. MPJPE는 실제 반환 pose/GT 유효 point에 조건부지만 coverage를 숨기지 않는다. 사람 존재 benchmark clip의 **전체 native 예측 coverage≥90%**가 필수다. 누락을 빼서 낮은 오차만으로 clip 성공이라고 하지 않는다. 속도는 양 끝이 valid이고 같은 tracking run인 원래 인접 edge만 사용하며 gap을 연결하지 않는다.

clip별 조건:

1. FK MPJPE가 TRAIN-only mean과 TRAIN-fitted planarXY/zeroZ baseline 모두보다 작다.
2. 목표 대비 RMS 속도≥.5, 평균 속도 오차≤같은 edge 정적 기준의.9. GT RMS≤1e-6m/s이면 동작 회복은 식별 불가능이다.
3. 팔/다리 각각 전체 오차가 TRAIN mean보다10% 이상 작고, 시간3등분의 각 오차가 baseline110%를 넘지 않는다. source-GT 없는 부분은 unscorable로 표시한다.
4. 고정 FK bone 최대 오차≤1e-5m, 출력 유한·root-relative root0, 사람 없는 frame은 null이다.
5. z/depth MAE≤zeroZ baseline의90%. XY만 복사한 값을3D 성공으로 보고하지 않는다. planar가 더 좋거나 depth 기준을 못 넘으면 깊이 개선 미검증/3D 기준 실패로 기록한다.

Planar baseline은 augmentation 없는 **TRAIN MP image2D**의 root-centred xy→GT XY를 사람/구간 균형 weighted least squares(전역2×2·bias없음·rcond1e-8)로 한 번 fit한다. Z는0, 관측되지 않은 joint의XY는 TRAIN meanXY fallback이다. VAL/FINAL에서 재fit·신체/scale/PA 정합하지 않는다.

per-clip raw mm/p95·XYZ/depth·motion·coverage와 동일 가중 macro 평균을 모두 기록한다. 상대 기준 통과를 상용/물리 참3D 정확도로 확대하지 않으며 절대 오차가 크면 그대로 설명한다. 실제 raw/tracked input/reference/prediction 영상에서 사람 따라가기·동작·누락도 확인한다.

## GPU 시간·VAL 선택·FINAL 한 번

- 최초 학습 최대6,000step/600초. 학습/정기 VAL 계산을 포함한 실제 시간을 보고하며 데이터 다운로드/cache 시간은 별도로 기록한다.
- VAL은 step0 진단·매1,000step·단계 끝에서 평가한다. coverage/motion/depth 조건을 통과한 후보 중4clip macro FK-MPJPE가 최소인 checkpoint를 선택한다. 하나도 통과하지 않으면 최저 macro 후보를 실패 진단용으로 고정하며 성공처럼 표시하지 않는다.
- 연장은 **S5를 보기 전 한 번·최대600초**만 가능하다. 최초 단계 마지막 두 VAL에서macro MPJPE가5% 이상 개선 중이고 아직 VAL 기준을 못 만족하며 tracking coverage는 확보된 경우에만 같은 설정/optimizer·RNG state를 이어간다. tracking 부재를 더 오래 학습해서 해결한다고 하지 않는다. 설정/사람/clip을 바꾼 재시작은 이 연장이 아니다.
- 최종 checkpoint·전처리·TRAIN 통계·baseline·소스를 hash/snapshot으로 동결한 뒤 S5를 한 번 평가한다. 결과 실패 뒤 튜닝/다른 checkpoint 재시험은 하지 않는다. 동일 고정 가중치의 checksum/CPU spot replay와 저장 예측 재채점은 독립 검증이며 모델 선택에 쓰지 않는다.

## 독립 QA / 진행

- [x] 실제 source의20구간·역할·원본 hash와6,300 native frame을 동결.
- [x] raw source-only 그림에서 여러 움직임/사람·공식 frame/camera 대응 확인. source-only S5 raw 검토이며 tracking/3D 결과를 이용한 선택은 아니다.
- [x] tracker TDD·다양한 실제 해상도·SAR/PTS·lost/reacquire·image-only 입력 감사, S5 전 config 동결.
- [x] supervised join·모델/loss·balanced stats·TRAIN/VAL/FINAL 누수 회귀와 실제 Mac 학습.
- [x] VAL 근거 선택/연장 판단 기록·최종 checkpoint freeze.
- [x] S5 단 한 checkpoint 평가·독립 native CPU replay·3D/depth/부분/전체coverage·실제 영상 검토.
- [x] 알려진 스쿼트/걷기 형식 지원·같은 source resize 일관성 정성 검사(3D GT 없는 영상의 MPJPE 주장은 없음).
- [x] 새 코드 동결 후 Python 전체·Go 필수 게이트·문서/source/model hash 환류.

실행/검증 항목은 완료했고 최종 S5 품질 판정은 FAIL이다. 아래 revision은 당시 사전 승인·진단 경과를 보존하며, 현재 상태는 상단 최종 기록과 같다.

## 학습 전 입력 실패 개입 / revision 기록

v1 IMAGE frontend의 TRAIN RGB-valid는4,143/4,800(86.31%)이었다. 실제 보이는 웅크림·의자 기대기·바닥 자세가 missing으로 처리되는 false-negative를 확인했다. S4 VAL의 최종 emit coverage는58.8%(구간별100/79.2/20/36%)여서 가중치를 오래 학습해도90% 입력 기준을 통과할 수 없었다.

v1 실제 MPS는 중단 직전 마지막 관찰 로그가200step·45.87초였고 이후 EXIT130으로 종료됐다. 이 로그의 경과 시간을 전체 프로세스의 정확한 실행 시간이라고 하지 않는다. 완료 학습/선택 모델로 보고하지 않고 별도 진단 run으로 보존한다. S5 model/추적 품질은 계속 보지 않았다.

**승인(기술) revision / 2026-11-17:** TRAIN hard pose와 알려진 CMU exit에서 같은2D 자산의 IMAGE→VIDEO temporal tracking을 통제 비교한다. 필요하면 공식 Heavy2D 자산의 TRAIN-only probe를 할 수 있다. x/y/conf만 읽고 world/image.z 금지를 유지한다. VAL은 frontend 검증에 쓸 수 있지만 S5 입력/모델 결과를 보고 고치지 않는다. 실제 개선이 있을 때 frontend/config/cache/supervised join을v2로 새로 동결하며 원본20구간·사람 split·3D 구조/loss/판정 기준은 유지한다. 이는 성공할 때까지 기준을 바꾸는 반복이 아니라 확인한 입력 실패를 바로잡는 사전 개입이다.

VIDEO frontend는 MPI의 공식 ordinal/fps 또는 일반영상의 실제 monotonicPTS를 사용하고 clip 경계를 명시적으로 reset한다. 새 S5 feature extraction 전에 해당 config를 다시 고정하고 v1 S5 cache/품질을 열어 선택하지 않는다. 추가 geometry adapter는 frozen tracker를 바꾸지 않고 upright/SAR1 외 입력을 거부한다.

개선한 frontend로 새 실제 학습을 시작하기 전에 VAL RGB emit coverage guard를 통과해야 한다. 중단 v1을 포함한GPU 시간은 실제 사용량을 기록하고 원래 최대1,200초 범위로 관리한다. 새 initial은 최대600초, 이후 조건을 충족하더라도 남은 시간만큼만 한 번 연장한다.

중단 프로세스 전체 시간은 확인되지 않아 이후 연장은 보수적으로 **최대540초**로 제한한다. 정확하지 않은 누적 사용 시간을 계산해 보고하지 않는다. 최초/연장 판단 기준과 S5를 연장 판단에 사용하지 않는 규칙은 유지한다.

**Frontend 시간 문맥 추가 사전 동결:** 같은 자산/threshold의 TRAIN-only IMAGE→VIDEO 결과는 웅크림36→95/100, 의자 기대기36→84/100, 바닥16→41/100이었다. 알려진 CMU empty80..153에서 phantom은0이다. 일부는 좋아졌지만 아직 충분하지 않다. 새 VAL/S5 결과를 보기 전에 모든 quarter에 고정2초 RGB-only preroll을 정했다. 범위는 `[max(0,core_start−2×fps),core_start)`이고2D detector/tracker의 과거 문맥에만 사용한다. own3D 입력/GT/loss/TRAIN 통계/점수는 원래 core4,800/500/1,000개 그대로다. 추가 과거 RGB는 TRAIN800·VAL200·S5 400개이며 ordinal을 `frontend-preroll-locked.json`에 별도로 기록했다. 파일 시작에서는 가능한 과거만 쓰고 cold-start missing을 숨기지 않는다.

같은5개 TRAIN/알려진 부재 사례·같은2초 preroll에서 Full VIDEO와 공식 Heavy VIDEO를 비교할 수 있다. 바꾸는 것은2D 자산/temporal frontend이며 confidence/body8·source/core·3D 구조/loss/판정 기준을 낮추지 않는다. Heavy도 image xy/conf만 읽고3D 출력은 쓰지 않는다. S5 tracking/3D 결과는 계속 sealed이며 최종 선택에 쓰지 않는다.

**Person presence/관절 visibility 분리 개입:** 동일 preroll의 Full/Heavy 비교에서 Heavy가 실제 사람의 높은 body/torso presence를 반환해도 visible 관절8개 미만이라는 이유로 frame을 버리는 것을 확인했다. 사람 존재와 관절 관측 가능성을 분리한 새 명시적 gate를 TRAIN hard pose/CMU empty에서 검증한다. occluded 관절의 xy/conf/mask는0으로 유지하며 ROI에 사용하는 추정 image 좌표를 관측된 관절 feature로 표시하지 않는다. 이 변경은 source clip·3D loss·90% coverage/깊이·motion 기준을 낮추지 않는다. VAL은 frontend 선택에 사용할 수 있고 S5는 계속 sealed다. 실제 presence/box 정책과 Full/Heavy 선택, 새 config/source/asset hash를 freeze한 뒤 v2 cache를 생성한다.

독립 core/API 검수에서 predictor 입력은 여섯 개 image-only field이고 GT mask는 window/emit을 결정하지 않음을 확인했다. scorer에는 같은 emitted subset의 baseline 외에 전체 native GT-valid point의 TRAIN-static/planar baseline을 별도로 더해 누락된 어려운 프레임을 드러낸다. 조건부 XYZ 오차와 root norm도 기록한다. 이는 판정 기준 변경이 아닌 보고/입력 검증 보강이다.

**Frontend 선택 revision:** TRAIN hard pose의 presence 분리 probe에서 Heavy VIDEO1은 웅크림100/100·의자100/100·바닥87/100이었다. 바닥의 Full62/100보다 개선됐고 남은13개를 없애려고 작은 probe에 맞춘 ROI retry/추가 threshold 탐색을 하지 않는다. 선택 후보는 **Heavy VIDEO, num_poses1, presence body≥8/torso≥3, confidence.5, 고정2초 preroll, ROI retry 없음**이다. 실제 CMU empty negative와 S4 VAL 각clip emit≥.9를 확인한 뒤 같은 policy/config를 동결하고 새 cache/join으로 진행한다. source/GT/split/own3D/loss/판정 기준은 그대로다. S5 품질은 읽지 않는다.

**입력 guard 실제 통과:** CMU empty80..153은 Full/Heavy 모두 raw/valid0이고 S4 독립 emit 검수는125/124/125/125(500개 원본 중499개)로 각clip90% 이상이었다. GT/모델 예측 없이 자체 재구현한 temporal 창과 공용 helper가 일치했다.12개 S4 실제 crop도 인물을 따라가는 것으로 확인했다. 이 근거로 v2 cache/join 생성과 실제 Mac 학습을 진행한다. S5 tracking/모델 결과는 계속 sealed다.

**실제 v2 join 동결:** `supervised-manifest-v2.json` SHA `de802640a0ca7ee4d711ad00f172f5da6bc0bac2c22572b99c76604fbc1e1bff`의20구간을 독립 검수했다.4,800/500/1,000 native·역할·원본 hash·정확한 구간·cache opaque hash가 source plan과 일치하며 split 누수0이다. S5 feature/품질은 읽지 않았다. 완료 모델/일반화의 결과는 실제 학습·VAL선택·단일 S5 평가 후 기록한다.

## 실제 v2 학습 실패 / 좁힌 진단 revision

299,361 parameter 모델의 실제 MPS v2는1,393step·190.879초(정기/종료 VAL 포함)에서 safe-step stop했다. `tracked-motion-mac-v2/report.json`에 `interrupted_safe_step_boundary`와 checkpoint/optimizer/RNG가 보존된다. 최신 S4 macro274.329mm,4clip 모두 TRAIN mean보다 나빴고 GT 대비 RMS속도는0.000177~0.000932배로 거의 정지했다. 입력 coverage가 확보됐다고3D 학습 성공으로 보고하지 않는다. S5는 계속 sealed다.

원인 확인 없이 남은 시간을 같은 학습으로 쓰지 않는다. TRAIN-only 고정 batch에서 encoder/head변화·입력 gradient·FK 도달 가능성 및 noise/loss 상호작용을 진단한다. 독립8window CPU probe는 fresh init과 checkpoint1393에서 eval-clean/TRAIN-dropout-only/augmentation-only/combined를 동일 seed로 비교했고 각3.6초 이내였다. fresh init의 weighted velocity/FK-position gradient norm 비는0.096/0.703/1.344/1.898, checkpoint1393은0.00035/0.259/0.00393/0.261이었다. per-frame stochastic noise가 temporal gradient에 실제 영향을 준다는 근거지만 단일 batch로 전체 collapse의 유일 원인을 확정하지 않는다. 직접XYZ 보조 gradient도 크므로 별도 controlled overfit과 feature/head 진단을 함께 본다.

이후 변경은 진단으로 뒷받침하는 좁은 개입만 기술 승인/사전 고정한 후 실행한다. 새 hyperparameter/구조를 이미 승인했다고 하지 않는다. source/core/사람 split·GT 사용 경계·기존3D/coverage 기준·S5 seal은 유지한다. 새로운 code/test 변경이 생기면 해당 기능 및 필수 Python 게이트를 새로 실행한다. 최종 코드가 같다면 영향을 받지 않은 Go 게이트는 재실행하지 않는다.

**현재 GPU 한도 revision:** controlled TRAIN 진단으로 수정 근거를 확인한 뒤 승인되는 다음 한 단계는 **최대600초만** 실행한다. 이 단계에는 이전의 자동/조건부 연장540초 규칙을 적용하지 않는다. 추가 연장은 새 기술 검토와 실제 잔여 budget 재구성 없이는 실행하지 않는다. 알려진 v2 시간190.879초와 v1 마지막 로그45.87초/정확한 전체 시간 미확인을 각각 보고하며 정확하지 않은 누적≤1,200초 보장값을 만들지 않는다. CPU 진단 시간은 별도로 기록한다.

**독립 noise-only 반사실 진단:** 동일 fresh seed17·8TRAIN window·loss/가중치/dt를 유지하고 artifact 안에서만 TCN `Dropout`을 시간공유 `Dropout1d`로, image joint noise/dropout을 window 전체에 공유하도록 각각/함께 바꿨다. weighted velocity/FK-position gradient 비는 old1.898 → Dropout1d만1.243 → joint time-lock만0.714 → 둘 다0.1006(clean0.0959)이었다. velocity-position gradient cosine은−0.0646→+0.0399, FK stochastic speed는0.4499→0.1082m/s(clean0.1025)였다.3.15초 CPU의 gradient 개입은 시간독립 noise가 만든 불필요한 시간차 gradient를 줄이는 근거이며 실제 학습/일반화 개선을 대신하지 않는다. production source/가중치를 바꾸지 않은 기록은 `tracked-collapse-independent-diagnosis-v1/locked-noise-fresh-report.json`이다. TRAIN controlled overfit 결과와 함께 다음 좁은 개입을 검토한다.

## 승인(기술): eng-review CONDITIONAL revision / 2026-11-17

동일 TRAIN window의160step 비교는 old30.68mm/속도.983, time-locked32.90mm/.923였다. 둘 다 실제 동작을 학습했으므로 FK/data 경로 자체가 학습 불가능한 것은 아니다.40step에서는 locked72.3mm/.787 대old129.4mm/.021로 초기 학습이 빨랐지만 최종 우월/유일 원인을 증명하지는 않았다. 이 controlled 근거와 독립 gradient 결과를 바탕으로 다음 좁은 실험을 승인한다.

- TCN dropout 확률.1은 유지하고 `Dropout1d`로 window 시간축에 같은 channel mask를 사용한다. image2D noiseσ.02[-1,1]와 joint dropout.10도 각 window 안에서 같은 noise/mask를 공유한다. photometric/window·loss1/.5/.03·Adam/lr·몸/mean/planar통계·data/split·quality기준은 유지한다.
- fresh seed17로 최대6,000step/600초 한 번 실행하며 자동 연장은 없다. 중단 collapse checkpoint에서 재시작한 연장이라고 부르지 않는다. old source/실패 checkpoint는 보존하고 새 metadata에 noise policy/version과 code snapshot을 기록한다.
- implementation은 temporal mask/noise 공유·관측 mask·target/time 불변을 TDD로 검증한 뒤 source freeze·필수 Python 전체를 새로 통과해야 한다. 영향이 없는 Go source/runner는 이전 실제 Go 통과를 유지한다.
- 학습 전에 같은 수정 code/초기값/균형 TRAIN batch의30~50step CPU 대MPS throughput을 실제 동기화해 비교하고 더 빠른 Mac backend를 고를 수 있다. S5는 쓰지 않으며 이 backend 선택은 품질 모델 선택이 아니다. backend도 바뀌면 이전 run과의 차이를 noise 하나의 고립된 인과 효과라고 하지 않는다. 완료 run의 backend·실제 시간·step을 정확히 기록한다.
- S5는 새 checkpoint·frontend·통계·소스 동결 이후 단 한 번만 평가한다. VAL 실패/잔여 collapse가 있으면 그대로 기록하고 최종 진단용 checkpoint 선택 규칙을 유지한다.

**수정 구현·backend 실제 확인:** temporal mask/noise TDD와 legacy pointwise checkpoint 회귀를 포함한 focused29개, 새 전체 Python280개·6.284초·OK·skip0을 확인했다. 독립 source 검수에서 변경은 계획한 시간공유 noise와 version metadata/legacy load뿐이고 loss/lr/data는 같았다. 전체 검사 전후 source SHA가 일치한다(`tracked-multisubject-verification-v3/report.json`). 같은32개 균형 TRAIN step은 CPU1.738초 대MPS6.399초여서 CPU를 선택했다. 새 run은 Mac CPU에서 fresh seed17·최대6,000step/600초이며 자동 연장이 없다. backend/완료 step도 달라질 수 있어 이전 MPS run 대비 차이를 noise 하나의 효과라고 하지 않는다. S5는 계속 sealed다.
