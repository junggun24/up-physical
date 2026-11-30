# 닉네임·받은 참가 요청·버전별 점수 확인 Android
승인: 사용자 기능 요청 / 감독 root 범위 승인 2026-11-18. 서버 v2 계약·QA 기술 조건 고정 후 구현.
승인(기술): QA eng-review CONDITIONAL 2026-11-18. opt-in bounded search/고정 target/
request-scoped preview·TTL·revision·차단/identity≠vote/hold와 policy snapshot/계정 전환 clear 조건을 반영한다.

## 목표 / 완료조건

회원이 앱에서 선택 공개 닉네임을 등록하고, 작성자가 회원 검색 결과의 고정 user UUID를
본인 stable guest에 지정해 요청한다. 받은 사람은 실제 날짜·팀·모든 세트를 읽고
신원 연결 수락/거절/점수 수정 요청을 선택한다. 신원 연결은 점수 동의가 아니다.
단식은2명 명시 동의, 새 복식 정책은 작성자 필수 없이4명 중 서로 다른3명 명시 동의다.
작성자 자동 동의0, 기존 pending v1의 전원 기준은 보존하고 서버가 반환한 policy/threshold를 표시한다.
확정 전 수정 요청이 먼저 처리되면 해결까지 랭킹 반영을 보류한다. 이미 확정된 경우에는
새 정정 절차와 기존 점수 유지로 처리한다. 점수 새 버전은 이전 표를 재사용하지 않는다.

## 조사

기존 RecordClient/RecordViewModel/RecordScreen/SharedRecordDetail과 계정 공통 세션을 재사용한다.
private alias·memo의 기기 저장, exact-origin 계정 격리·예약·게스트 lineage와 archive 경계는 유지한다.
기존273 host 검사와 실기기 A/B v4는 `.harness/tmp/personal-records-device-v1/`에 보존돼 있다.
기존 own viewport 기반 touch 탐색기는 새 mode에서도 재사용하며 고정 B 데이터로 재실행하지 않는다.
카카오 SDK·TLS·native key·API pin과 원본 영상·아바타 저장소는 수정하지 않는다.

## 설계 / 대안

- 채택: 별도 선택 공개 profile와 서버 기반 검색, owner guest별 고정 target 요청,
  recipient 전용 inbox/detail, identity 수락과 score vote를 나눈 명시 action.
- 기각: private alias/이메일 또는 검색된 이름으로 자동 신원 연결. 동명이인·공개 범위 문제가 있다.
- 기각: 하나의 '확인'으로 identity와 score를 함께 처리. 사용자가 점수를 보지 않고 동의할 수 있다.
- 기각: client가3/4를 고정 추정. 기존 v1 pending을 새 기준으로 소급하거나 서버 판정과 어긋난다.
- 선택 공개 nickname은 등록 전에도 개인 기록 사용을 막지 않는다. profile/search/request draft는
  origin+account 전환 시 즉시 지우며 이전 callback으로 새 계정 화면을 채우지 않는다.

작성자 화면은 guest card→검색→정확한 회원 선택→관련 경기/공개 범위 확인→보내기다.
수신 화면은 받은 요청→날짜/팀/모든 세트/버전 확인→신원 수락·거절·점수 수정 요청이다.
신원 수락 후 점수 확인을 같은 화면에서 이어갈 수 있지만 자동 표를 만들지 않는다.
수정 요청 중에는 '점수 수정 요청 중 · 랭킹 반영 보류'를 표시하고 명시 새 버전을 요구한다.
linked 수정 요청은 새 버전만으로 해결하지 않는다. 요청자가 최신 수정 버전에 직접 동의하면
자기 hold를 해결하면서 한 표를 보내고, 직접 철회는 표를 만들지 않는다. 제거된 참가자는
보관본의 자기 요청 철회만 가능하며 새 명단/제안은 읽지 않는다.
공식 정정 초기값은 개인 overlay가 아닌 현재 official snapshot이다.

## 단계 / 증거

- [x] v2 endpoint/DTO/권한·닉네임 정규화/검색 상한과 QA 조건을 고정한다.
- [x] 의미 있는 RED: 검색 origin/이메일·private alias 제외, target UUID 고정,
  incoming snapshot과 identity≠vote, v1전원/v2 any3·단2, veto/새버전 표 reset 계약.
- [x] profile/search/request client와 계정 scope VM, writer/recipient 실제 UI를 구현한다.
- [ ] 새 isolated fixture mode로 가입 후 nickname 검색·받은 요청·수정 요청·recipient 수락,
  작성자 미동의 상태의 복식 다른3명 확정, 단식 상대 동의 필수·veto/newversion을 검증한다.
- [x] 최신 app/core full fresh·check-app·configured APK 및 signer/TLS/native 설정을 검증한다.
- [ ] root만 실기기 실행하고 실제 UI/다른 actor HTTP·합성 정책 계정/실 OAuth 범위를 구분한다.

## 리스크 / 초기 불확실성과 해소

1. quorum은 root가 ANY3/4·작성자 필수 아님으로 확정했다. 서버 정책 snapshot을 권위로 쓴다.
2. veto race는 root가 해결 전 hold/이미 확정이면 정정 pending으로 확정했다.
   수락 전 권한은 해당 request preview/수정 요청에만 제한하고 canonical participant 권한을 만들지 않는다.
3. 공개 닉네임 정규화·변경·검색 규칙과 preview의 recipient-safe 자기 팀 정보는 서버 계약을 따른다.
실제 fixture 완료 전 전체 실기기 성공을 보고하지 않는다. 이전 app/Go/기기 데이터는 초기화하지 않는다.


## 실제 진행 증거 (host focused / 기기 아직 미실행)

- RecordApprovalRule 5개: v1 복식4 보존/v2 any3·단2/hold·stale·참가자 경계/자기 최신 hold 해결.
- RecordMemberClientTest 6개: origin mismatch network0, 최소검색길이, targetUUID고정,
  recipient 수락1요청·점수vote0, recipient-safe datedscore, cursor.
- RecordReviewTransportTest 6개: oldplay 서버정책/hold, 빈본문withdraw·자동표0,
  자기최신revision 명시확인/타인·stale·archive network0, oldproposal4명default.
- 위17개 fail/error/skip0 XML 실측. 기존 RecordClient6/PlayClient4 포함 focused26도 GREEN. 추가 종료버전1회귀를 포함한 최신 review6도 GREEN.
- `android-*-red.log`와 GREEN/compile 로그는 `.harness/tmp/nickname-record-approval-v2/`에 보존한다.
- AndroidTest 새 `nicknameRecordsDevice=true` 분기·격리18445 입력 검증·컴파일 GREEN.
  기존 v4 실제ownviewport touch를 internal로 재사용하며 선택자 기준/상한은 바꾸지 않았다.
- 새 fixture는 실제 이메일 두 계정 가입을 과거 guest경기2개 생성 뒤 수행한다.
  profile/search/inbox/score-request UI와 다른 actor 실제HTTP를 구분한다.
  trusted syntheticKakao4는 별도DB의 정책검사 계정이며 실제provider인증 주장이 아니다.
- 최종 full fresh/required checks/configured APK와 폰 결과는 뒤에 별도 기록한다.


### 최종 host gate / artifact (기기 미실행 시점)

- final-v1: app209 + core-stream10/core-capture20/core-motion51 =290개,
  fail/error/skip0. 전체 `--rerun-tasks`52초/87tasks 실행.
- required `check-app.sh` PASS, Kotlin 생성→Go 계약 검증 PASS.
- app/core255입력 전후SHA동일. account/SDK/TLS/build14보호입력 이전버전과동일.
- packaged registered nativekey/callback origin18443/enabled resource=true 확인.
  main/test signer동일, debug network config/CA bytes이전과동일.
- `.harness/tmp/nickname-record-approval-v2/builds/final-v1/receipt.json`에
  XML·main/testAPK hash·설정 증거를 보존했다. root만설치·기기실행한다.


### 제품 목록 캐시 회귀 보완 / fresh v8

실제 v7은 identity 수락과 개인 점수 확인까지 완료했으나, 목록 복귀시 과거 emptycache가
남아 둘째 과거 기록을 못 열었다. 초기open 가설은실제approved 상태로기각했다.
detail/history/reviews/freshfirstpage+cursor 읽기 bundle을사용해cache를같이갱신하고
3개 회귀 RED→GREEN 및 fresh293(212+81)/fail-error-skip0·28초87tasks·requiredcheck-app PASS했다.
source257입력 전후동일/기존key·origin18443·TLS·signer보존. v8 새main/test는root만설치한다.
linked-reviewed explicitstage는기존계정login-only2·signup0이며이전sideeffect재실행없이
acceptedrequest→첫detail→fresh목록→둘째UI를검사후공식3cases로간다. 실제결과는미확정이다.
