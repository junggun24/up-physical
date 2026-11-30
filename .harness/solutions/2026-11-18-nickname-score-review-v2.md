# 연결 요청·점수 hold의 경로별 우회 방지

작성자가 요청을 보내는 기능에서도 recipient UUID와 명시 수락을 유지했다. 공개 닉네임을 사적 guest 별칭과 분리하고 최소 점수 preview를 별도 권한으로 제공한다. identity 수락은 공식 점수표가 아니다.

독립 실제 HTTP/PG 검사에서 nickname 경로의 미해결 preview 수정 요청이 기존 codeclaim 경로로 연결하면 record hold로 이어지지 않는 실패를 재현했다. 같은 guest/claimant의 요청을 이어주는 공유 함수를 두 연결 완료 트랜잭션에서 모두 호출해 수정했다. cancel/reissue만으로 요청을 지우지 않는다.

또한 owner/guest lock 대기 전에는 pending이었던 연결 요청이 실제 accept 뒤에도 late link-only score request를 만드는 경합을 재현했다. lock 이후 다시 읽은 target/status/expiry를 재검증해 orphan hold를 막았다. 세 번째 승인과 점수 요청의 양방향 경합도 같은 record lock으로 검증했다.

실제 화면의 작성자 응답 경로를 검토하던 중 canonical 점수요청 목록이 link scope를 필터해 owner가 요청 ID/내용을 발견하지 못하는 실패도 HTTP로 재현했다. owner의 해당 기록 전체 조회만 link+record를 허용하고 다른 참가자는 자기 record 요청만 읽도록 고쳤다. requester 응답에서 ID를 fixture로 전달하는 검사만으로는 작성자의 실제 목록 소비 경계를 검증하지 못했다. [수정 후43개 actual race](../tmp/nickname-record-approval-v2/owner-validation-receipt-v2.json)와 새 manifest를 만들고 이전41개 결과·bab 바이너리·실패 로그는 그대로 보존했다.

복식 ANY3는 이전 반려자를 제외해 재제출할 위험이 있다. 개인/oldplay 모두 requester hold를 버전 밖에서 유지하고 본인의 최신 확인 또는 철회만 해제한다. owner apply/decline은 응답과 새버전만 만들며 hold 해제 권한이 없다. 기존 pending은 v1/4표, 새 proposal은 v2/3표로 저장해 migration만으로 표를 재해석하지 않는다.

기존 테스트 DB를 down하거나 fixture cleanup을 실행하려던 두 요청은 자동 승인 검토가 기존 데이터 삭제 위험으로 거부했다. 같은 작업을 우회 실행하지 않았다. root가 만든 새 빈 검증 DB와 이번에만 생성한 합성 fixture로 안전한 검증을 수행하고 초기 empty proof·원32컬럼 투영 불변·38테이블·v1pending 보존을 기록했다.

[v2 계획·증거](../plans/2026-11-18-nickname-record-approval-v2.md), [API 계약](../wiki/nickname-record-approval-v2-contract.md). 실제 다인 provider 인증과 합성 정책 신원 테스트는 구분한다.
