# 게스트 과거기록 보존과 점수 정정 원장

개인기록 저장과 랭킹 자격을 분리했다. 게스트는 owner별 UUID로 유지하고 이름 대신 초대 제출·작성자 승인으로 연결한다. count만 비교하면 같은 수의 다른 기록이 공유될 수 있어 ID/revision 집합 digest까지 검증한다. 연결 후에도 공식 점수는 명시 동의 전 반영하지 않는다.

오태그 수정 때문에 승인된 guest를 삭제했을 때 받은 기록이404가 되는 실제 PG 실패를 재현했다. roster를 모두 잠그는 대안은 등록 불편 때문에 기각했다. 같은 트랜잭션에서 최소 공유 projection을 보관하고 제거된 사람의 새 명단·history·투표권은 끊었다. 개인 overlay는 본인에게만 유지한다.

owner 수정 직렬화에 `users FOR UPDATE`를 사용하면 다른 사람 초대에 대한 claimant FK KEY SHARE가 불필요하게 막혔다.2초 실제 timeout RED 뒤 `FOR NO KEY UPDATE`로 바꿔 owner 간 직렬화와 FK 호환성을 함께 유지했다.

기존 원장은 직접 고치지 않는다. cutoff 이전 실제 confirmed+원장 snapshot을 migration에 고정하고 서버 import에서만 grandfather 자격을 만든다. 정정 전원 승인 때 reverse/apply event를 원자적으로 적립해 경기 수와 점수를 정확히 한 번 변경한다. 원본 승인 이력도 실제 저장된 행만 복사하며 동의를 임의 생성하지 않는다.

[계획·검증](../plans/2026-11-18-personal-match-records.md), [API 계약](../wiki/personal-match-records-contract.md), [기능·한계](../wiki/personal-match-records.md). 실제4명 Kakao 인증과 합성 신원 통합시험을 구분하고 기존 데이터·백업 보존 SHA를 별도로 남긴다.

실기기 A/B v4가 실제 PASS/code−1을 반환했다. 초기 v1~v3 실패 로그는 보존했고 v4는 viewport/target을 다루는 test-only fixture를 새로 컴파일했다. production APK/JVM 입력이 같다는 SHA 근거로273 host 검사를 유지하며 실패 원본을 덮어쓰지 않았다. legacy 현재 점수의 검증은 실제 import/정정 UI와 HTTP projection까지이며 완료 후 기존 Play 재진입 AX 검사를 했다고 주장하지 않는다. [기기 실행·한계](../tmp/personal-records-device-v1/android-agent-actual-receipt-v1.json), [독립 검수](../tmp/personal-records-qa/final-security-device-review-v4.json).

[root 최종 보존](../tmp/personal-records-device-v1/final-phone-verification.json)에서 기존115개 파일의 경로/크기/mtime·capture13폴더·기존설치정보 유지와 일회성 입력 제거를 확인했다. byte hash를 확인한 것으로 확대하지 않는다. [원7계정+나머지20테이블 보존](../tmp/personal-records-device-v1/post-phone-preservation-20261118T065103961517Z.json)과 [시험 뒤 A/B 별도0600 덤프](../tmp/personal-records-device-v1/phone-data-backups-receipt.json)를 연결했다.
