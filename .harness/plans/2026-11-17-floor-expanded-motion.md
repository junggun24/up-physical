# 바닥 입력 수정·6인 학습·새 S8 검증 — 실행 완료,3D 품질 실패

사용자 요청한 Mac 입력 수정·자료 확대·재학습·미사용 검증을 실행했다. 최종3D 품질은 실패했고 새 모델은 진단용으로만 보존했다. 기존 pipeline/default는 유지했다. [실측·실행법·영상](../wiki/floor-expanded-motion.md).

## 승인·동결 계약

사용자는 Mac 작업과 무료 비상업 연구 자료 사용을 승인했다. 설치·유료GPU/클라우드·커밋·푸시·배포는 실행하지 않았다. 초기 eng-review CONDITIONAL은 작은 source/입력 probe를 허용했고, 실제5case·2D localization·negative·TDD·security 검수 후 **승인(기술): eng-review LOCK 2026-11-17**로 bulk를 허용했다. 원래 계획 경과는 ignored `floor-expanded-protocol-v1/plan-before-final-doc-refresh.md`와 각 probe의 사전 protocol/스냅샷에 보존했다.

- TRAIN S1..S6,48clip×8초=12,800native. 중심{1,2,5,6,9,10,13,14}/16은 기존quarter floor+추가시간대다. 균등8분할/공식 activityclass라고 하지 않았다.
- VAL S7/FINAL S8 각각4quarter×6초=600. 실제 VIDEO N과25/50fps로 원래 ordinals를 고정했고2초RGB-onlypreroll을 분리했다. 이전 S4/S5는 now-seen TRAIN이다.
- source registry SHA`7adf683d4382a8e80df17413296d16e30a33dfea3adad3b6f85d0fa49530e195`. S6/7/8 N6188/6239/6468·25Hz, 선택56clip invalidGT0. closed-container partial metadata는INVALID로 배제했다. camera/time offset/구간 변경/GT frame 삭제는 없었다.
- 최종입력은 globalYOLOX→currentRGBflow→freshMPpose. confidence.5/현재person target/관측joint mask·missingNULL·semanticTTL≤2초·white/gap/lost reset·hardreacquire를 고정했다. GT/z/world3D를 NN입력에 쓰지 않았다.
- supervised join SHA`218608825a9413ead055dc5f5629478ca5c664795d5f8f71ae4fff6e3948eccb`: TRAIN/VAL52realcache+S8 source-only4개. S8 features는 선택bundle 동결 후 실제 old/new cache를 별도 immutable registry로 bind했다. fake/nullSHA·trainedjoin 덮어쓰기는 없었다.
- 추가floor source2010..2159/25Hz·preroll1960..2009는 학습 전에 RAW만 보고 동결했다. 약4.5초 prone를 포함하는6초다. primary600과 겹치지 않고 pooled하지 않았다. 보조SHA`e7f941166c4acab8f0e3c8c09eda6daf6f7cf190d0a915f99d449a4f1439a220`는 top-level provenance만 추가했고 TRAIN/primary rows/통계는 그대로다.
- 자체299,361param·loss1/.5/.03·Adam·시간공유 dropout/noise·person/segment/window 균형 sampling·seed17을 유지했다. freshCPU 최대12,000step/900초, VAL0/1k/end, 자동연장 없음으로 동결했다. body/mean/planar는 TRAIN-only였다.
- 품질 gate는 각clip emit≥.9, TRAINmean/planar보다 낮은MPJPE, depth≤zeroZ.9, RMSspeed≥.5, velocity≤static.9, limb/block·root/bone/null 기준을 유지했다. GT unavailable은PASS로 세지 않고 PA/scale/body/testmean/offset fit을 금지했다. same-run 인접edge만 motion에 사용하고 hardstate2 제외수를 공개했다.
- 이전 entirepipeline bundle51f073…/weights98e95b…를 byte 단위로 보존하고 실제oldS5 1,000frame strictCPU replay 차이0을 먼저 확인했다. S8은 old/new 전체pipeline 비교이지 한요소 인과 ablation이 아니다. allnative PCK150은 missing 실패의 추가진단이며 gate 대체가 아니다.

## 실제 결과

Controlled seen floor S3 53→116/130·S5 10→137/150, source2D 신규점PCK98.01/99.30%, negative74/35/32 false0으로 실용 입력 검수를 통과했다. occluded S3 hip 오차를 숨기지 않았다. 전체8초 TRAIN floor는386/400·399/400이었고 입력 개선이3D 성공을 보장하지 않았다.

실제12,800 TRAIN 중present12,615·emit12,612, VAL600/600. 독립 rawMAT 참조와 mean/body 최대3.99e-8/2.11e-8m 차이, frame-keySHA가 같았다. 실제MacCPU12,000step·663.422초 후S7 best9,000=220.777mm를 선택했으나 모든VAL checkpoint가qualityFAIL이라 diagnostic_only로 동결했다.

Primary S8: old566/new575 반환, 같은566frame point가중오차241.0→276.0mm, allnativePCK15036.83→32.88%,3/4구간 공통point 오차 악화·4/4velocity 실패. 별도floor150: old142/new150 반환, 공통142frame539.7→512.5mm·PCK.76→10.24%이나 실제prone를standing으로 복원해 심각한qualityFAIL이었다. 이후 모델/전처리/기준을 바꾸지 않았다.

## 완료 체크

- [x] 공식 S6/S7/S8 자료·권리·원본SHA·정확56source/split·실제RGB/camera/GT/time 검수.
- [x] floor 후보 TDD·실제RGB/2D localization·negative·오탐 후보 기각·최종practical/security LOCK.
- [x] 52cache/56join·독립TRAIN-only통계/입력경계·S8 feature 봉인 검수.
- [x] 실제MacCPU 학습·S7선택·bundle/19source snapshot·model/asset/hash동결.
- [x] 선택 이후 primary600+별도floor150 단일paired campaign·독립rawGT 재점수·old/new publicCPU replay·영상검수.
- [x] 새해상도 실제publicAPI1024/640/CMU·missing NULL 확인.3D 품질 불량 별도 기록.
- [x] freshPython323/Go gate·136sourceSHA동일성·문서/실행법/solution 환류.
- [ ] 고품질3D 일반화 달성 — **실패, 완료로 표시하지 않음**.

검증은 최초 외부ffprobe SIGABRT1오류를 보존했고 isolated2개·전체323개 재실행이 통과했다. Go build/vet/test/fixture도 통과했다. 독립 old/new CPU재현 차이0,primary/보조 원래600/150axis 보존, source와weights는 그대로였다. 상세정량·리뷰3답변·제한·실행명령은 [최종wiki](../wiki/floor-expanded-motion.md)에 기록했다. 자료/weights는 비상업 연구 전용이고 상용이용할 수 없다.
