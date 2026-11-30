# 개인 경기기록·동반자 연결·점수 정정

현재 v2 코드·계약은 [닉네임 요청·받는 사람 동의·지속 점수 보류](nickname-record-approval-v2.md)를 따른다. 단식2명, 새 복식은 전체4명 중 임의3명의 명시 점수표가 필요하다. 네 명의 신원 연결은 여전히 필수이며 작성자 자동표는 없다. 기존 pending v1은4표를 유지한다. 아래 A/B v4 실측은 v1 구현 당시의 역사이며 v2 실측과 섞지 않는다.

Fact / 2026-11-18: 개인기록·게스트 연결·개인 수정본·전원 확인 정정의 Go API/0009 저장소·Android 화면을 구현하고 실제 폰 A/B v4 실행 PASS를 확인했다. 실제 다인 카카오 인증과 합성 정책 신원 검사는 구분한다.

## 사용 흐름과 정책

모집·상대 가입 없이 기기에 개인기록을 저장하고, 로그인 뒤 사용자가 선택한 기록만 서버에 동기화한다. owner별 stable guest UUID를 여러 기록에서 재사용한다. 전역 이름검색·동명이인 자동연결·계정 자동생성/병합은 하지 않는다.

동반자는7일 유효 연결코드를 가입/로그인 후 직접 제출한다. 기록 작성자는 본인이 선택한 표시명(실명검증 아님)·계정·연결될 기록 수를 보고 승인한다. 참조 ID/revision 집합 digest도 고정하므로 같은 개수의 다른 기록으로 바뀌면 다시 확인해야 한다. 코드는32 random bytes이며 DB에는 hash만 보관한다. 재발급/만료는 연결 요청만 무효화하고 guest·과거기록을 삭제하지 않는다.

승인하면 해당 guest의 과거·미래 참조 기록을 참가자의 목록에서도 읽는다. owner 메모·사적 별칭·다른 guest UUID는 공유하지 않는다. 개인기록의 연결 자체는 점수 동의나 랭킹 반영이 아니다. 이메일 계정도 연결할 수 있다.

개인점수는1~5세트/각 게임0~99를 기록할 수 있다. 공식 신원은 완료 세트·시도·연결된 Kakao 참가자 전원(단식2/복식4)이 필요하다. 점수 정족수는 저장된 policy snapshot에 따라 v1 전원/v2 단식2·복식3이다. 열린 수정 요청이나 반려 hold가 있으면 정족수를 채워도 반영하지 않는다. 게스트가 남으면 경기 전체를 랭킹에서 제외한다.

확정 전 canonical 수정은 이전 제안과 동의를 무효화한다. 확정 후 개인점수·메모는 자기 overlay로 즉시 수정하며 타인의 보기·공식 원장에는 영향을 주지 않는다. 표시 우선순위는 개인 수정본→현재 공식 확정→원기록이다. 공식 정정 입력은 개인 수정본이 아닌 현재 공식 점수에서 시작한다.

공식 정정은 원 참가자·팀·시도·형식을 유지한다. 기존 점수를 유지하다 해당 버전의 정족수와 열린 hold 없음이 충족되면 기존 기여 역event+새 기여를 한 번에 커밋한다. v2에서는 작성자의 응답·새버전·참가자 제거만으로 상대의 수정 요청을 해제하지 못한다. 요청자 본인의 최신 점수 확인 또는 명시 철회가 필요하다. 전세트 게임차·복식 팀원별 동일±·경기수 보존 정책은 같다.

## 받은 기록의 보존

작성자가 미확정 기록의 동반자를 잘못 골랐다면 수정할 수 있다. 이미 승인된 참가자가 빠질 때는 그 사람이 보던 ID·날짜·점수 등 최소 공유 필드만 같은 트랜잭션에서 보관한다. 보관본에는 이후 명단·제안·이력·공식 투표권을 주지 않으며 자기 개인점수·메모와 숨김만 유지한다. 다시 현재 참가자가 되면 현재 보기가 우선한다. 목록은 동일 ID를 중복 표시하지 않고 cursor로 과거기록 전체를 읽는다.

## 기존 경기와의 정합

기존 confirmed 경기의 실제 참가자만 서버 원본에서 개인기록으로 import한다. 서버 생성 record UUID와 unique legacy meeting FK를 사용해 공개 meeting UUID 선점으로 다른 기록을 훔치지 못한다. 기존 결과·원장·실제로 저장된 승인은 그대로 보존한다.

0009 적용 당시 이미 확정되고 정확한 원장이 있던 legacy snapshot만 score-only 정정에 예전 로컬 계정도 참여할 수 있다. 이후 기록은 날짜를 과거로 입력해도 이 자격을 만들 수 없다. 원장 변경은 append event이며 기존 랭킹 조회에서 합산한다. 기존 상세에는 원래 결과와 현재 공식 정정 결과를 구분해 반환한다.

## 검증과 개발 서버

[계약](personal-match-records-contract.md), [계획·실측](../plans/2026-11-18-personal-match-records.md). owner 실제 `-race`10개와0009 down/up, 받은105기록4페이지·동시claim/정정·비공개 projection을 검증했다. [독립 실PG race16개](../tmp/personal-records-qa/independent-verification-v2.json), [host273개](../tmp/personal-records-device-v1/builds/final-v1/receipt.json), [Go 필수 검사](../tmp/personal-records-final-verification/go-check-receipt.json)도 통과했다.

[실기기 A/B 증거](../tmp/personal-records-device-v1/android-agent-actual-receipt-v1.json)·[독립 검수](../tmp/personal-records-qa/final-security-device-review-v4.json): A는 새2계정의 가입 전2기록 보존·승인·비공개 정보 차단·개인수정·이메일 공식랭킹400, B는 단식2/복식4 확인·정정 전원동의·중복 무적립·legacy 실제 import/정정 UI와 현재 공식 점수 HTTP를 확인했다. 각 PASS/code−1이며 초기 v1~v3 실패 로그도 그대로 보존한다. v4 수정은 test-only fixture이며 production APK·JVM 입력은 같아273 host 결과를 유지한다.

기기 검사에는 한 명의 실제 화면 조작과 다른 참가자의 실제 HTTPS 호출이 함께 포함된다. 모든 참가자의 키보드 가입/로그인 폼·정정 후 기존 Play 화면 재진입 렌더링 AX assertion은 별도 미검증이다. 최신 공식 점수·원본 이력 보존은 HTTP로 확인했다. disk-full 장애도 기기에 주입하지 않았다.

[root 최종 DB 보존](../tmp/personal-records-device-v1/post-phone-preservation-20261118T065103961517Z.json)은 기존7계정 행과 나머지20원본테이블 불변·신규2계정 유지·CA/설정/백업 보존을 확인했다. [A/B 새0600 SQL 백업](../tmp/personal-records-device-v1/phone-data-backups-receipt.json)에 시험 뒤 상태를 남겼다. [최종 실기기 검수](../tmp/personal-records-device-v1/final-phone-verification.json)는 설치 APK SHA와 일회성 입력 삭제, 원본115파일 경로/크기/mtime·capture폴더13개 보존을 확인했다. 원본 영상 byte/hash는 읽지 않았고 일반 개인기록 화면을 마지막 상태로 열어두지는 않았다.

로컬 A `https://localhost:18443/`는 기존 데이터와 실제 카카오 계정을 보존한다. B `https://localhost:18444/`는 새 공식 랭킹·legacy 정정 통합시험용 별도 합성 DB다. B의 Kakao 신원4개는 정책 검사 fixture이며 실제 provider 인증이 아니다. 두 주소 모두 Mac 서버·기기 reverse 연결이 필요한 개발 경로다. 원본/편집 영상 업로드·유료 서비스·운영 배포는 포함하지 않았다.
