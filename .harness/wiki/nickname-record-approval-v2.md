# 닉네임 요청·점수 검토 v2

Fact / 2026-11-18: 선택 공개 닉네임·작성자가 보내는 연결 요청·recipient 점수 검토·지속 hold와 새 정족수의 Go/SQL·Android 구현을 검증 중이다. 실제 보존 서비스 적용·폰 결과는 별도 증거를 따른다.

## 연결과 점수는 별도 동의

작성자는 본인 공개 닉네임을 설정하고 동반자의 검색 동의 닉네임을 찾아 owner별 guest UUID에 연결 요청을 보낸다. nickname은 NFKC/casefold 중복을 막고 prefix2자 이상·최대10후보만 반환한다. provider ID·email·사적 guest 별칭은 검색에 쓰거나 반환하지 않는다. 닉네임은 실명·실경기 증명이 아니다.

요청 대상은 user UUID로 고정한다. 이름을 바꿔도 다른 계정으로 재지정하지 않는다. 받는 사람은 자기 팀 위치·날짜·모든 세트의 최소 snapshot을 보고 직접 수락/거절/수정 요청한다. 작성자가 대신 수락할 수 없다. 연결 수락과 제안 작성은 점수표를 만들지 않는다.

수락 전의 수정 요청은 해당 연결 요청의 preview 범위뿐이다. 같은 guest·같은 계정이 nickname 또는 기존 code 방식으로 연결을 완료하면 현재 참조 기록의 미해결 요청을 본인의 record hold로 이어받는다. 코드 재발급·요청 취소로 우회해 점수 보류를 버리지 않는다.

## 정족수와 지속 보류

새 공식 결과는 신원2/4명 전원이 연결되고 기존 Kakao 자격을 만족해야 한다. 점수표는 단식2명, 복식은 작성자 포함 전체4명 중 임의3명이다. 작성자 필수·자동표는 없고 네 명 모두 팀 점수를 받는다. 0010 이전 pending v1의 복식4표는 유지하며 migration만으로 자동 확정하지 않는다.

확정 전 반려/수정 요청을 먼저 커밋하면 기존 pending의 표는 종료된 버전에 남고 재사용하지 않는다. 작성자가 apply/decline 응답·새 proposal·취소·재제출·명단 제거를 해도 record/meeting+requester hold는 남는다. 요청자 본인의 최신 점수 확인이 자기 hold 해제와 명시1표를 함께 처리한다. 철회는 점수표·자동 확정을 만들지 않는다.

제거돼 보관본만 남은 사람도 자기 hold 철회는 할 수 있지만 새 명단·proposal을 읽거나 투표할 수 없다. 미확정 개인기록만 있는 경우 최신 개인점수 확인은 공식표가 아니다. 이미 최종 승인이 먼저 커밋됐다면 이후 수정 요청은 정정 대기가 되고 원래 랭킹을 유지한다. 동일 immutable proposal의 확정으로만 revision이1 증가한 경우를 실제 canonical 변경과 구분한다.

기존 play 경로의 반려도 meeting hold를 남긴다. 같은 잘못된 점수를 다시 제출하고 다른3명으로 우회 확정할 수 없다. 기존 ledger·확정 이력·점수 역/신규 event의 원자성은 유지한다.

## 검증 근거 / 한계

[계약](nickname-record-approval-v2-contract.md), [계획](../plans/2026-11-18-nickname-record-approval-v2.md), [작성자의 preidentity 요청 발견 경계까지 수정한 실제PG/API race43개](../tmp/nickname-record-approval-v2/owner-validation-receipt-v2.json), [새 빈 DB0010 up/down/up·원32컬럼 보존](../tmp/nickname-record-approval-v2/migration-cutover-receipt.json), [새 v2 실제 Store 경로](../tmp/nickname-record-approval-v2/cutover-runtime-receipt.json).

[Android host290개](../tmp/nickname-record-approval-v2/builds/final-v1/receipt.json)는 앱209+코어81의 fresh PASS다. 원격 카카오 다인 인증·실경기 실재성·담합 방지를 확인한 것은 아니다. 보호된 A/B에는 이 구현 과정에서 migration·재기동·기기 조작을 하지 않았다. 실행 단계가 승인되면 별도 백업·기기 증거와 연결한다.
