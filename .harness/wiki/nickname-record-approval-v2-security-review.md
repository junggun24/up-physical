# 닉네임·수신 동의·정족수 v2 독립 검수

Fact / 2026-11-18. 현재 Go host·격리 PostgreSQL 집중 검수는 PASS다. 폰 v7에서 신원 수락·보류 해결 뒤 받은 기록 목록이 갱신되지 않는 제품 오류를 확인했고, 최소 수정 뒤 fresh host293개가 통과했다. 실제 폰 재검증은 진행 중이다. 전체 폰 기능은 아직 PASS가 아니다. 이전 개인 기록 A/B v4 증거를 새 기능의 PASS로 바꾸지 않는다.

## 고정한 권한과 정책

- 공개 닉네임은 선택·검색 동의가 있는 후보만 찾는다. NFKC/casefold·2~20자·prefix·최대10명이며 이메일/provider ID/private alias를 반환하지 않는다. 이름은 인증·자동 계정 병합 근거가 아니다.
- 작성자는 자기 stable guest에 고정 target UUID로 요청한다. 수신자만 최소 날짜·자기 팀·전체 점수를 본 뒤 수락/거절한다. 닉네임 변경·이름 재사용으로 target이 바뀌지 않는다. 신원 수락은 공식 점수표가 아니다.
- 단식은2명, 새 복식은 작성자 필수 없이 서로 다른3/4명 명시 동의다. 네 명 모두 실제 계정 연결/Kakao 자격은 필요하고 네 명 모두 팀 점수를 받는다. 제안 생성·신원 수락 자동표는0이다.
- 기존 pending v1은4명 정책을 보존하고 새 v2만3명이다. policy/required votes는 서버 snapshot이다. 기존 확정 원장은 소급 변경하지 않는다.
- 수정 요청/반려의 자기 hold는 record·회원에 귀속한다. 작성자 apply/decline·취소·동일 점수 새 버전·초대 재발급은 해제 근거가 아니다. 요청자 최신 점수 명시 확인 또는 자기 철회만 해제한다.
- preidentity 검토는 해당 request의 snapshot 권한뿐이다. 같은 guest/target을 나중에 연결하면 미해결 검토를 participant hold로 승계하며 코드 승인 경로도 동일하다. archive는 자기 hold 철회만 추가 허용하고 현재 명단/제안/표 권한은 얻지 않는다.

## 실제 회귀 증거

[최종 독립 영수증](../tmp/nickname-record-approval-v2/independent-final-v3.json): `go test -race ./cmd/api -run '^TestPersonalV2' -count=1 -v`, 최상위15개 PASS·exit0·skip0. 실행 전후 추적 소스와 동결 backend97개 SHA 변경0이다.
검색 cap/optout·정규화 중복, recipient-only 권한·미리보기 최소화, TTL·같은 수의 점수 변경·거절, old/new 정책과 legacy import, 개인/oldplay 지속 반려, owner 응답·재제출 우회, 양방향 최종표/수정 요청 경합을 검증했다. 경합은 실제 PG 잠금 대기2명을 관측한 뒤 barrier를 해제한다.

실제 P1 세 건을 재현하고 owner 수정 후 같은 HTTP/PG 회귀를 통과시켰다. 최신 backend 세대는 `backend-frozen-inputs-v2.json`의97개 파일과 일치하며 이전 세대 증거는 보존했다.

1. preidentity 검토 후 기존 코드 신청·owner 승인으로 연결하면 미해결 검토가 승계되지 않아 다른3명으로 실제 점수가 반영됐다. nickname 수락과 코드 승인에 같은 Tx carry를 적용한 뒤 두 경로 모두 hold가 유지된다.
2. 실제 수락이 owner lock을 먼저 잡고, 이전 pending을 읽은 검토가 대기하면 잠금 획득 후 accepted 상태에도 link-only hold를 생성했다(HTTP200/orphan1). 잠금 뒤 target/status/TTL을 재검증한 뒤409·생성0으로 고쳤다.

3. preidentity 검토가 link scope에만 있어 작성자의 canonical 목록에 나타나지 않았다. 이전 회귀가 수신 응답의 ID를 작성자 fixture에 직접 전달해 실제 발견 경계를 놓쳤다. 작성자만 link+record 검토를 조회하게 고친 뒤 실제 owner GET 발견과 다른 참가자 비노출을 검증했다.

증거 로그는 새 `.harness/tmp/nickname-record-approval-v2/` 아래 RED/GREEN을 각각 보존했다. 최초 시험의 play 빈본문 실수와 soft-block 직접 PID 관측 오류도 fixture 실패로 명시하고 제품 결함으로 분류하지 않았다.

## 독립 대조한 host·이행·Android 경계

Android owner가 fresh 실행한 보존 XML을 직접 합산했다: app209+core81=290, 실패/오류/skip0. account/origin 전환 시 member VM의 검색·inbox·preview/선택·초안을 지우며 generation·취소·ensureActive로 늦은 응답을 막는다. UI는 서버의 v1/v2 정족수, 자기 hold·최신 버전, private overlay와 확정 점수를 구분한다. SDK·native key·TLS 변경을 요구하지 않았다.
backend owner의 별도 빈 DB cutover 증거에서0010 up/down/up exit0·이전32테이블 기존 컬럼/행 불변, 기존 개인/oldplay pending의 v1/4 보존, 새 runtime의 v2/3·작성자표0·각4명 원장을 확인했다. 독립 검수자가 이 migration을 재실행했다고 주장하지 않는다.

## 실제 폰과 남은 한계

새 fixture는 별도 `https://localhost:18445/`와 새 DB/입력만 사용한다. 작성자·수신자는 실제 신규 이메일 가입, a~d는 SQL로 만든 명시적 synthetic Kakao 정책 주체다. 실제 provider4인 인증은 아니다. 일회 private cache 입력은 decode/auth 전에 삭제하고 계정·토큰·코드는 로그로 출력하지 않는다. root만 ADB를 실행한다.
새 폰 v1은 과거2개 기록·가입 뒤 공개 profile checkbox의 `IllegalStateException`/code0에서 실패했다. checkbox 후보의 범위를 잘못 잡은 fixture 오류로 확인했으며 진단-only 성공을 전체 기능 성공으로 바꾸지 않는다. 기존 C 자료를 보존하며 재사용 시 신규 가입과 reused login을 구분한다. 새 폰 PASS와 기존 원본/DB 보존은 root의 후속 실제 영수증에 연결해야 한다. 가입·로그인 키보드 폼 사용성, 전역 중복 경기/담합 탐지는 범위 밖이다. 기존 A/B·원본·카카오·CA 자료는 독립 검수자가 수정하지 않았다.

폰 후속: checkbox 실패는 멀리 있는 tab을 후보로 모은 fixture 오류로 분리했다. Radio 선택은 실제 성공했지만 재배치 후 label geometry 및 선택 완료 시 nonclickable이 되는 Compose 특성을 잘못 사후 조건으로 사용했다. 같은 clicked node의 cache-bypass checked 검증으로 바로잡았고 radio 단독 양성은 확인했다. 전체 flow가 아직 PASS하지 않았으므로 A 적용과 전체 기능 완료를 보류한다.

## v7 실측과 목록 갱신 수정

[폰 v7 보존 상태](../tmp/nickname-record-approval-v2/phone-v7-retained-state-proof.json)에서 동일 과거2개 ID, 첫 점수6:3/둘째6:4, accepted 연결, record-scope 수정 요청 approved, hold0·공식 제안0·점수 event0을 확인했다. 가입·preidentity 검토·작성자 응답·신원 수락·개인 보류 해결은 이전 실행에서 수행됐다. 이후 둘째 받은 기록을 여는 UI가 timeout했다. 단순 selector 오류와 달리 신원 권한 변경 후 recipient의 캐시 목록이 비어 있는 제품 오류이며, detail 읽기에 최신 목록을 함께 반영하는 최소 수정·실패 회귀·새 앱 빌드를 진행 중이다.

후속 linked-reviewed 실행은 기존 상태를 먼저 대조하고 accepted 요청→첫 detail→목록→둘째 detail을 재검증한다. 과거 가입·검토를 새 실행에서 다시 했다고 표시하지 않으며, 공식 정책3개 fixture는 아직 실행하지 않았다. 원본 A 적용은 전체 C 폰 PASS 뒤 별도 root 승인까지 보류한다.

목록 수정의 `RecordDetailStateTest`는 새 detailState가 없는 RED를 먼저 보존한 뒤3개 GREEN을 기록했다. 이전 빈 목록→권한 추가→detail/history/reviews/새 목록2개·cursor, archive history 생략, 목록503의 실패 전파를 interceptor로 검증했다. VM은 전체 읽기 묶음 성공 뒤에만 detail과 목록·cursor를 함께 반영한다. [v8 host 영수증](../tmp/nickname-record-approval-v2/builds/final-v8-list-fix/receipt.json)의 XML70개를 독립 합산해 app212+core81=293·fail/error/skip0을 확인했다. 이는 앞290에 수정 회귀3개가 추가된 fresh 실행이며, 새 main77a15315…e5bf/test338c3a26…eed41의 실제 폰 결과는 별도로 기록한다. linked-reviewed는 기존 계정 password login2회·signup0으로 과거 완료 행위를 재실행하지 않는다.

## 최신 폰 진척과 연결 대기

[현재 독립 상태 v4](../tmp/nickname-record-approval-v2/independent-current-status-v4.json): v8 실제 잠금 해제 실행에서 받은 목록 자동 갱신·둘째 기록 열기, 단식2명 및 작성자 없이 복식3명 동의와4명 점수 반영까지 통과했다. 전체 실행은 마지막 정정 화면의 label 대기 timeout/code0으로 실패했다. [서버 보존 상태](../tmp/nickname-record-approval-v2/phone-v8-official-state-proof.json)는 기존 확정v1/6:1을 유지하고 새v3/6:4·승인0·onHold·요청자 canApprove를 보존한다. 아직 마지막 UI 명시 확인을 통과하지 않았다.

v9 진단은 기존 b 로그인·고정 record 읽기·VM 안전 상태와 provider-refresh 전후의 공개 문구/viewport만 대조하며 쓰기는 없다. main77a15315…e5bf와 test651e6ff0…da77 사이 앱 production DEX 중복 정의0 및 참조 ABI 호환을 확인했다. 동시에 바뀐 다른 채팅의 UI 소스는 보존하고 현재 workspace 전체가293 통과했다고 주장하지 않는다. root의 ADB가 테스트 설치 전 offline이 되어 v9 진단은 실행되지 않았다. 연결 복구 전 추가 코드·시험 확장을 멈추며, 마지막 정정 UI와 전체 C 기능 PASS 전에는 A 적용을 허용하지 않는다.

최신 인계: [상태 v5](../tmp/nickname-record-approval-v2/independent-current-status-v5.json)에 [대기 중 보존 영수증](../tmp/nickname-record-approval-v2/pending-phone-preservation-receipt.json)을 연결했다. root 실측에서 A 기존32테이블 fingerprint 불변·새 migration/API 적용0, C의 마지막 hold 전 상태는79,687바이트·0600 별도 백업으로 보존했다. QA가 백업이나 DB 조회를 직접 실행한 것은 아니다. 현재는 물리 기기 연결 대기인 부분 완료이며 기능 완료가 아니다.
