# 개인 경기 기록 독립 검수

Fact / 2026-11-18. 제품 Go/Kotlin/SQL을 수정하지 않는 독립 검수이며, 검증용 테스트와 격리 자료만 작성했다.
초기 CONDITIONAL의 검수 조건을 확인했고, 현재 독립 보안 검수와 실제 폰 A/B는 PASS다. 전체 필수 게이트·원본 보존 최종 증거는 root 기록과 함께 판단한다.

## 경계와 실제 결과

- `cmd/api/personal_records_independent_integration_test.go`: 실제 signup·Bearer·HTTP 라우터·PostgreSQL을 경유하는 7개 회귀가 `-race` 통과했다.
- `cmd/api/matchplay_kakao_policy_integration_test.go`: 기존 경로의 신규 공식 결과도 설정 앱 Kakao 전원 정책을 적용한다. 로컬·다른 앱·잘못된 provider ID·미설정·마지막 동의 직전 자격 변경을 거부한다.
- 기존 경기 통합 회귀와 합쳐 최상위 16개 PASS, exit0, 실행 전후 추적 소스 SHA 변경0. 영수증은 `.harness/tmp/personal-records-qa/independent-verification-v2.json`, 로그는 같은 폴더 `final-independent.log`다.
- 최초 정책 회귀의 RED는 같은 폴더 `ranking-policy-TDD-first.log`에 보존했다. 정책 구현 후 GREEN은 `ranking-policy-green.log`에 별도로 보존했다.
- 모든 DB fixture는 명시된 `matchplay_test`에만 생성했다. 보존 `device_qa`나 사용자 원본·폰·운영 데이터에 접근하지 않았다.

## 확인한 공격·오입력 경로

1. 초대 전 존재한 2개 기록을 신규 이메일 가입 후 연결해도 ID·날짜·점수는 유지한다. 승인 전 읽기와 타 owner/다른 guest 승인 요청은 거부하고, 동명이인 프로필은 자동 연결하지 않는다.
2. 코드 32바이트/7일·DB hash-only, 재발급·만료·기록 수가 같은 내용 변경에도 승인 범위 digest를 재검증한다. claim/가입 자체는 원장에 점수를 만들지 않는다.
3. owner 수정은 이전 proposal 동의를 무효화한다. 동시·중복 마지막 동의에도 확정과 정정 원장이 한 번만 반영되며, 반려·취소 중 기존 점수는 유지한다.
4. 읽기 승인된 이메일 참가자는 공식 확정 전에도 자기 점수·메모 overlay를 저장한다. 다른 viewer와 공식 점수는 바뀌지 않는다.
5. 제거된 승인 참가자는 같은 ID의 제거 직전 보관본과 자기 overlay·숨김만 사용한다. 이후 canonical 점수·타인 신원·proposal/history/vote는 받지 않는다. 재참가하면 현재 보기가 우선하고 페이지에 ID가 중복되지 않는다.
6. 기존 확정 기록의 서버 cutoff provenance와 실제 원장을 확인한 뒤 원래 UUID 참가자의 점수 정정만 허용한다. 참가자 재포장·신규 경기 적립은 하지 않는다. public meeting UUID를 공격자의 private record ID로 선점해도 import는 별도 서버 UUID를 생성하며 타인의 내용을 읽거나 덮어쓰지 않는다.
7. 새 차단 관계의 linked guest 재사용으로 새 공유·랭킹을 우회하지 못한다. 기존 확정 결과의 읽기·정정권과 원장은 유지한다.

## Android와 기기 fixture 독립 검수

기기 저장은 로그인 화면을 거치지 않는다. 계정 전송은 먼저 소유 계정을 원자적으로 예약하고, 익명 guest ID는 origin/회원별 namespace로 분리한다. 개인 별칭·기기 메모는 wire에서 제외하고 서버 overlay 메모만 UI에 서버 저장이라고 명시한다.
기본 Back/닫기는 미저장 편집을 막는다. 추가 소스 검수에서 composition dispose 시 retained editor가 사라지는 경계를 확인했고, owner가 명시 navigation close 때만 detach하도록 수정했다. 계정 변경 때 초기화와 렌더 session 일치 가드는 유지한다. 실제 폰에서 pending autosave 중 Activity 재생성 후 같은 ID·메모·점수 보존을 확인했다. 저장 공간 부족 주입 검사는 아니다.
기기 fixture의 가입 순서를 초대 수신 후로 고쳤고, 로컬 계정 공식 거부는 지역·완료 세트·연결된 서로 다른 2명을 먼저 검증한 뒤 HTTP400만 허용한다. 최초 400 검사는 빈 지역에서도 통과할 수 있어 보완했다.
`android-source-review-v2.json`에 최신 소스 SHA·검수 경계를 기록했다. 기존 Kakao SDK/auth/config 10개 SHA와 TLS/CA 리소스는 불변이며, capture 영역 변경은 개인 기록 진입 연결이다. 소스 검수를 실제 기기 PASS로 표시하지 않는다.

## 기기 자료 분리

A는 보존 서버의 명시 TEST 신규 이메일 2명으로 개인 기록·가입 연결·공식 자격 거부를 검사한다.
B는 별도 `records_device_qa`에 synthetic Kakao 주체 4명과 정책 전 확정 로컬 참가자 2명을 넣어 공식 2/4인·정정 정책을 검사한다.
이 주체는 테스트 DB의 신뢰된 SQL fixture이며 실제 카카오 4인 인증의 증거가 아니다. 생산 인증 우회 경로는 추가하지 않는다.
B bootstrap은 빈 DB명/스키마 guard → 0001~0008 → hash-only fixture → 0009 cutoff 순서이며, clear password는 ignored 0600 입력에만 둔다.

## 실제 폰 검증과 한계

root가 동일 main APK로 A/B를 각각 실행해 `device-a-v4.log`와 `device-b-v4.log` 모두 `INSTRUMENTATION_CODE: -1`을 확인했다. 독립 검수는 로그·컴파일된 fixture 소스 SHA·APK 영수증을 대조했으며, 증거는 `.harness/tmp/personal-records-qa/final-security-device-review-v4.json`이다.
A는 실제 신규 이메일 2명/reuse0, 초대 수신 후 가입·claim·owner 승인, 과거 2개 기록의 ID/KST 날짜/점수 보존, 별칭·메모 비노출, 개인 overlay와 공식 자격400을 통과했다.
B는 격리 DB의 합성 자격 4명과 기존 정책 로컬 참가자 2명으로 실제 JWT/HTTPS를 사용했다. 단식 ±4→±2, 복식 ±5→±3·전원 동의 전 기존 점수 유지·중복 투표 후 경기 수1 유지, 개인 overlay 비반영, legacy 실제 진입·import·정정 및 원래 결과 보존을 통과했다. 카카오 실제 provider 4인 인증은 실행하지 않았다.
최초 A v1~v3 실패는 별도 로그로 남겼다. AX 스크롤 수락만으로 진행을 판단하던 fixture를 자기 앱 viewport의 제한된 touch와 실제 보이는 고유 control 재검증으로 고쳤다. 실패를 무시하거나 제품 점수를 직접 주입하지 않았다.
보존된 host XML은 app192+core81=273개/실패·오류·skip0이며, 이후 변경은 AndroidTest fixture 1개뿐이다. Go 독립 16개 `-race` PASS 소스도 불변이다. 전체 실행자는 root/Android owner이고 독립 검수자는 증거를 읽었으며 재실행했다고 주장하지 않는다.
남은 한계: 로그인·가입 키보드 폼 사용성, 실제 Kakao 4인 인증, 저장 공간 부족 주입은 이 기기 시험 범위 밖이다. 다른 참가자는 실 HTTPS 클라이언트로 동의하므로 모든 actor의 키보드/UI E2E를 주장하지 않는다. 최종 보존 영수증도 독립 대조했다. 기존 115개 파일의 path/size/mtime·13개 capture·UID가 유지되고 일회 입력은 삭제됐다. 기존 7계정·나머지 20테이블·CA/설정/백업·4개 loopback은 불변이며 A에 TEST 계정2/개인기록2만 추가되고 새 점수 event는 0이다. 원본 영상 bytes/SHA는 검사하지 않았다. 시험 뒤 사용자가 다른 앱을 사용하는 상태여서 기록 화면을 열어두었다고 주장하지 않는다.

최종 근거: [독립 검수](../tmp/personal-records-qa/final-security-device-review-v4.json), [폰 보존](../tmp/personal-records-device-v1/final-phone-verification.json), [DB 보존](../tmp/personal-records-device-v1/post-phone-preservation-20261118T065103961517Z.json). 이전 실패·영수증은 덮어쓰지 않았다.
