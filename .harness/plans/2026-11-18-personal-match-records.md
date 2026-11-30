# 개인 경기기록·게스트 연결·공식 점수 정정

v1 완료 이력이다. 후속 닉네임 요청·recipient 동의·v2 점수 정족수는 [후속 계획](2026-11-18-nickname-record-approval-v2.md)에 기록하며 이 문서의 기존 실행 증거를 덮어쓰지 않는다.

Intent / 사용자 승인2026-11-18. 실제 구현 전 기술 검수 조건을 고정한다.
승인(기술): eng-review CONDITIONAL / QA2026-11-18, 아래 조건 반영 후 구현한다.

What: 모집·상대가입 없이 개인기록을 저장하고, 가입 후 게스트의 과거 참가 기록을 이어받으며 전원 확인된 버전만 랭킹에 반영한다.
Why: 기록 등록을 막지 않으면서 오태그·점수 오입력·사후 정정으로 상대 점수가 일방 변경되는 것을 막는다.
제약: 기존 폰/7계정/device_qa/CA/Kakao 설정 보존. 코드·초대 비밀 로그0. 영상전송/GPU/운영배포/커밋/푸시0. 기기·기존 개발DB 변경은 root 별도 백업 후 담당한다.
완료조건: 오프라인 저장→명시 동기화→guest 초대/본인신청/owner승인→과거 ID/날짜/점수 보존→Kakao 전원 확인→확정후 정정의 실제 API/격리 PG/폰 검증을 구분해 기록한다.

## 고정 계약
[API JSON 계약](../wiki/personal-match-records-contract.md)을 Android와 공유한다. 일반 계정은 개인기록·claim 가능, 공식 랭킹은 설정 앱의 Kakao 계정2/4명 모두 필수다. guest1명이라도 미연결이면 랭킹 불가다.
owner-scoped stable guest UUID와 private alias, linked user nullable을 사용한다. 이름 전역검색/자동매칭/계정병합0. 연결은 과거·미래 해당 guest 참조에 적용되고 owner 메모/별칭은 claimant에게 숨긴다.
초대 코드32 random bytes의 base64url, DB SHA256만 보관,7일 만료·한 번 승인·재발급시 이전 무효다. 자동 consume/GET mutate0. claim 신청 후 owner가 계정과 영향 기록 수를 확인해 승인한다. claim은 점수 동의가 아니다.
조건: guest행잠금 아래 hash/generation/expiry/pendingclaimant·count+참조recordID/revision집합scope digest를 함께 검증한다. linkedguest 재초대/rebind409. claimant 직접선택 표시명40자+서버 Kakao자격을 owner에게 보여주되 실명검증으로 표시하지 않는다. future 참조도 연결된다는 점을 승인 전에 안내하고 자동동의/랭킹0이다.
비owner 개인기록 projection은 메모/별칭/guestUUID/타인userUUID를 제거한다. 공식snapshot에서 명시 공유하는 팀 계정만 예외다. 원장 표시명은 private alias가 아닌 안전한 회원short만 사용한다. lock순서 guest→record와 CAS·unique event로 동시성/교차owner 누출을 방어한다.
개인기록은1~5세트,각 게임0~99의 단순 기록을 허용하되 공식 요청은 기존 완료세트 규칙만 허용한다. 날짜는 RFC3339, region/court/note는 개인기록에서 선택이다. 랭킹은 region 필수다.
revision 기반 optimistic concurrency, proposal은 score/team/roster/region snapshot 고정, 모든 vote는 proposal ID에 귀속된다. owner 수정은 pending proposal을 무효화하고 이전 동의를 재사용하지 않는다.
확정 후에는 참가자 누구나 동일 roster/region의 점수 정정을 제안한다. 확인·반려·취소·미응답 중 원래 랭킹 유지. 전원 승인 한 트랜잭션에서 이전 기여 역event+새 apply event를 exactly-once 적립한다. 표시 숨김/차단/개인 삭제로 확정 원장0변경.
읽기승인된개인기록의점수/메모는 미확정때도 viewer별private overlay로즉시수정하며 공식정정과분리한다. canonical확정점수는freeze, overlay는다른참가자에게반환0. UI개인표시는overlay→현재confirmed→원기록순이다.

## 기존 경기 이행
0009는 새 guest/claim/personal-record/version/confirmation/event 테이블만 추가한다. 기존 play 원장을 덮어쓰지 않는다. legacy confirmed meeting의 실제 팀 참가자만 서버생성 record UUID+unique legacy meeting FK로 한 번 import하여 정정한다. 원래 team/date/score/region 보존, import 자체는 원장 변화0이다. client UUID 충돌로 타인 private 기록을 반환하거나 덮어쓰지 않는다.
새 통합 랭킹은 기존 play 원장+새 score events를 합산한다. 역event의 match_delta=-1,새 apply=+1로 정정시 경기수 유지. 새 legacy 결과도 Kakao 자격을 확인하여 구경로 우회를 막는다. 이미 확정된 과거 점수를 소급 제거하지 않는다.
root 승인: 실제 기존 원장 행이 있는 legacy confirmed snapshot만 원래 참가자 전원의 score-only 정정을 grandfather 허용한다. roster/team/region/mode 변경0, 모든 원본 snapshot과 grandfather 자격은 서버에서 도출하고 client flag/임의 record 생성으로 획득할 수 없다. 최초 랭킹의 Kakao 전원 정책과 별개이며 정정으로 경기 수가 증가하지 않는다.

## TDD / 검증
- [x] domain 입력·revision·완료세트/guest 자격 RED→GREEN.
- [x] strict JSON/인증/IDOR/다른 owner alias·memo 비노출 API.
- [x] 격리 DB에서 초대 재발급/만료/동시claim·승인·가입 후 과거일괄연결.
- [x] stale vote·수정후재확인·동시마지막동의·정정 역/신규 원장 exactly-once·legacy 정정/공통랭킹.
- [x] Android 오프라인·명시동기화·guest UI·root 실기기 A/B 검사. B 합성 신원과 실제 provider 인증을 구분한다.
- [x] 독립 검수/필수 gate/문서 환류. 실제 실행과 미실행 한계를 기록했다.

대안: 게스트 자동가입·이름자동연결·팀대표동의는 기각, QR/웹 deferred link는 복사 가능한 코드 흐름 이후 보류한다. 롤백은 새 UI 진입 비활성화이며 기존 원장/자료 자동 삭제0이다.

추가보존조건: 승인guest를미확정canonical에서제거할때같은Tx에최소공유projection archive를보존한다. 원래ID/date/score유지·다른private정보0·currentproposal/history/vote0,viewer자기overlay/숨김만유지하며currentaccess있으면현재view우선이다. owner roster freeze는오태그수정불편때문에기각했다. owner참조직렬화는FOR NO KEY UPDATE로FK KEY SHARE를막지않는다(실PGtimeout RED→GREEN).

## backend·로컬 적용 증거
owner 집중 `-race`는 domain2/store실PG6/API2=10개 PASS다. 독립 QA7개는 이 명령에서 별도 DSN이 없어 skip했고 QA가 따로 실제 실행해 통과한 결과와 구분한다. 받은105개 과거기록은30개씩4페이지로 전부 조회했다. [owner 증거](../tmp/personal-records-owner-verification/receipt.json), [0009 down/up](../tmp/personal-records-owner-verification/migration-roundtrip.json).

root의 최종검증 입력91개와 같은 소스로 API를 한 번 빌드해 A/B에 동일 binary SHA256 `6fe2620940c37c048755199a5d8c53e695d9486236e832f2e2564845db45cfb7`를 적용했다. root가 위임한 로컬 개발 적용이며 운영 배포가 아니다.

[A/B 적용 증거](../tmp/personal-records-device-v1/local-services-apply-receipt.json): A `device_qa`에0009만 additive 적용, 원21테이블 fingerprint/users7/기존원장6/단식±2·복식±4점수 불변, TLS·PG 유지. [32테이블 새 baseline](../tmp/personal-records-device-v1/baseline-after-migration-db.json)과0600 새 `after-migration.sql`62,216바이트를 보존했다. 기존 CA/key/private 환경·백업은 바꾸지 않았다.

B `records_device_qa`는 빈 DB guard 뒤0001~0008→명시된 합성6계정/legacy경기→0009 순서로 만들었다. [B 기동 증거](../tmp/personal-records-isolated-backend-v1/setup-receipt.json)는 정상 CA·hostname HTTPS와6개 TEST 로그인, 새 records빈목록·no-store·cutover1/원장2를 확인했다. B의4개 Kakao 정책 신원은 직접 SQL 합성 fixture이며 실제4명의 카카오 인증을 뜻하지 않는다. A/B는 localhost 전용으로 유지했고 ADB는 이 역할에서 실행하지 않았다. 실제 폰 기능 검수는 root의 후속 증거를 따른다.

## 실제 폰 A/B v4 결과
root가 실행한 [A personal-email](../tmp/personal-records-device-v1/device-a-v4.log)·[B official-synthetic](../tmp/personal-records-device-v1/device-b-v4.log)는 각각 PASS/instrumentation code−1이다. [Android 실측](../tmp/personal-records-device-v1/android-agent-actual-receipt-v1.json), [독립 보안·기기 검수](../tmp/personal-records-qa/final-security-device-review-v4.json)에서 실행 범위와 원본 로그 SHA를 연결했다.

A는 새 TEST2계정(재사용0), 가입 전 만든2개 기록의 ID/KST날짜/점수 유지·owner 비공개 정보 차단·연결 승인·개인 overlay·유효 입력의 이메일 공식랭킹400을 실제 기기에서 확인했다. [root 최종 SELECT 보존](../tmp/personal-records-device-v1/post-phone-preservation-20261118T065103961517Z.json)은 users9=원7행 불변+신규2, 나머지 원20테이블·CA/private설정/기존백업 불변이다.

B는 격리 합성 신원과 실제 이메일/JWT API로 단식2명·복식4명 확인을 검증했다. 정정 중 원점수 유지→최종 동의 뒤 단식±4→±2·복식각±5→±3, 경기수1·중복동의 무적립·개인 overlay 분리·legacy 실제 import/정정 UI와 현재 공식 metadata HTTP를 확인했다. 실제4명 카카오 provider OAuth를 실행한 것은 아니다. 다른 참가자의 확인은 실제 HTTPS client를 사용했으며 모든 참가자의 키보드 폼을 각각 끝까지 조작한 검사는 아니다. 정정 뒤 기존 Play 화면 재진입 렌더링은 별도 AX assertion 없이 HTTP 현재 metadata까지 검증했다.

최초 [host273](../tmp/personal-records-device-v1/builds/final-v1/receipt.json)(앱192+코어81)·[Go check.sh](../tmp/personal-records-final-verification/go-check-receipt.json)·[독립 실PG16개 race](../tmp/personal-records-qa/independent-verification-v2.json)는 PASS다. 초기 v1~v3 실패 로그를 삭제하지 않았고 [v4](../tmp/personal-records-device-v1/builds/final-v4/receipt.json)는 instrumentation fixture만 수정·새 컴파일했다. main APK·production/JVM 입력은 불변이므로 host 결과를 유지하며 실패 실행을 성공으로 바꾸지 않았다.

[실제 시험 뒤 A/B 새0600 백업](../tmp/personal-records-device-v1/phone-data-backups-receipt.json)도 별도 이름으로 남겼다. 기존 백업·서비스·데이터는 지우지 않았다. [root 최종 실기기 검수](../tmp/personal-records-device-v1/final-phone-verification.json)는 설치된 main/test APK SHA·일회성 입력 삭제·기존 UID/최초설치시각·원본115파일의 경로/크기/mtime 불변·capture폴더13개 유지를 확인했다. 원본 영상 byte는 읽지 않았고 일반 개인기록 화면을 최종 상태로 열어두지는 않았다.
