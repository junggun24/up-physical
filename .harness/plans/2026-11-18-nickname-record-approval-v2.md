# 닉네임 요청·받는 사람 동의·점수 검토 v2

승인: 사용자 실행 요청 / root2026-11-18. 기술: QA eng/security CONDITIONAL, 아래 조건 반영 후 구현.
What: 작성자가 가입한 동반자를 공개 닉네임으로 찾아 연결 요청하고, 받는 사람이 실제 날짜·점수를 검토해 수락/거절/수정요청한다.
Why: 코드 전달 대신 익숙한 찾기·요청을 제공하되 일방 태그·점수 오입력·자동 동의를 방지한다.
제약: 기존 A users9/records2/원장6·카카오/CA/폰 자료 보존. 이번 단계는 별도 격리 PG만. 기존0001~0009 수정0, 서버 재기동/보존DB migration/ADB/commit/push/deploy0.

## 결정
- 공개 닉네임은 선택 설정·검색 동의가 필요하고 private guest alias와 다르다. 작성자도 요청 전 자기 닉네임을 정한다. 가입 직후 또는 나중에 설정하며 기존 익명 개인기록은 막지 않는다.
- 검색은 인증·NFKC/Unicode casefold·2~20자·허용문자·prefix·최대10후보. provider ID/email/profile·private alias를 반환하지 않는다.
- owner guest UUID→target user UUID를 고정한7일 요청이다. nickname 변경으로 재대상0. count+ID/revision digest와 최소 점수 preview snapshot을 고정한다.
- 받는 사람만 수락/거절한다. 작성자 요청이 본인 수락을 대체하지 않는다. 연결 수락과 점수 확인은 별도이고 자동 점수표0이다. 기존 코드 방식도 본인 신청+작성자 승인만 유지한다.
- 단식2/2, 복식은 작성자 포함 전체4명 중 **임의3명** 명시 동의다. 작성자 필수/자동표0. 네 명 모두 신원 연결·기존 Kakao 자격은 필요하며 네 명 모두 팀 점수를 받는다.
- 기존 pending은 v1 전원 기준을 그대로 저장한다.0010 이후 새 proposal만 v2 required_votes2/3을 snapshot에 저장한다. migration만으로 자동 확정0, 기존 confirmed/원장 수정0.
- 확정 전 수정요청이 먼저 record lock을 커밋하면 hold·원장0. 작성자가 답하고 새버전을만들어도hold는남고 requester본인의최신버전확인/명시withdraw만해제한다. hold생성시기존pending종료·이전표재사용0이다. 세 번째 승인 확정이 먼저면 후속 정정 대기 중 기존 점수를 유지한다.
- 받은 요청의 가입 전 preview 수정요청은 link-request 전용 범위이며 canonical 접근/공식표 권한0. 승인된 참가자의 점수 요청과 구분한다.
- author resolve는 record.owner_id만, 기존 참가자/팀/지역/형식 정정 정책과 원자 reverse/apply를 유지한다. 무관한 전역 중복경기 탐지는 추가하지 않는다.

## 작업 / 검증
[v2 JSON 계약](../wiki/nickname-record-approval-v2-contract.md)을 Android와 고정한다. 새0010에 opt-in profile·nickname link request·점수 검토 request·정책 snapshot을 추가한다. old play의 새 결과도 같은2/3정책을 사용하고 기존 반려는 pending 확정을 차단한다.
- [x] 공개 닉네임 정규화/중복/검색·provider/alias 비노출 RED→GREEN.
- [x] 작성자→target요청·recipientonly inbox/preview/수락·닉변경/재요청/범위변경/차단·코드 호환 검증.
- [x] 점수 수정요청→hold→작성자 응답/새버전·stalevote·개인메모/identity 동의 분리.
- [x] 실제 격리 PG에서 복식작성자제외3표/단식2표·v1pending4표보존·거절/최종표 경합·원장 exactly-once·00010 down/up.
- [ ] 독립 검수·필수 host gate, docs 환류. 실제폰/보존서비스 적용은 root의 별도 단계다.

대안: 닉네임 자동매칭/작성자 단독연결/자동점수동의/기존 pending의정책소급변경은 기각한다. 검색등록은 신원·실경기 증명이 아니고 담합·계정 실재성 보장은 이번 범위가 아니다. rollback은 새 진입 비활성화이며 동의/원장을 삭제하지 않는다.

강제hold조건: owner응답/재제출/cancel/roster제거는해제0. removedarchive는ownwithdraw만/미래proposal조회0. 개인reject와oldplay reject모두지속hold를만들며oldplay도최신본인confirm/withdraw만해제한다.

## 관측 결과
[owner검증](../tmp/nickname-record-approval-v2/owner-validation-receipt.json)은root가만든새nickname_owner_validation_test에서actual-race41개/skip0을기록한다. [cutover](../tmp/nickname-record-approval-v2/migration-cutover-receipt.json)는새빈nickname_cutover_20261118_v2fresh의이번합성fixture만0010up/down/up하여원32컬럼불변/38테이블·oldpending3표유지(v1required4)를확인했고 [실제 Store runtime](../tmp/nickname-record-approval-v2/cutover-runtime-receipt.json)은새v2required3/author0/4명원장을확인했다. 기존DBdown/cleanup거부는기록하고미실행,권한이명확한새빈DB로검증했다.

후속 HTTP 검수에서 작성자의 canonical 점수요청 목록이 preidentity link 요청을 빠뜨리는 실제 실패를 발견했다. 원작성자는 해당 기록의 두 scope 전체, 다른 참가자는 본인 record scope만 반환하도록 bounded 수정했다. [새 owner43개 race/skip0](../tmp/nickname-record-approval-v2/owner-validation-receipt-v2.json)·[새97파일 manifest](../tmp/nickname-record-approval-v2/backend-frozen-inputs-v2.json)를 만들었고 이전41개·31e01 manifest·bab binary·실패 로그를 덮지 않았다. 새 Go gate/API build 및 실기기 증거는 이 수정 세대에 맞춰 별도 연결한다.
