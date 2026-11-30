# 카카오톡 소셜 로그인
승인: 사용자 기능 요청 / 2026-11-18. 최초에는 구현·등록 안내부터 진행했고, 후속 요청으로 실제 개발자 콘솔 등록·로컬 연결을 승인했다.
승인(기술): eng-review CONDITIONAL / QA / 2026-11-18. 아래 경계 조건을 반영해 구현한다.

## 목표 / 완료조건
What: Android 카카오 SDK 로그인 → 서버 토큰 검증 → 기존 공통 계정 세션으로 연결한다.
Why: 이메일 비밀번호 외에 카카오톡/카카오계정 로그인 수단을 추가한다.
제약: 기존 로컬 계정과 자동 병합하지 않고 이메일·프로필을 수집하지 않는다.
기존 device_qa 서버·데이터를 정지/변경하지 않고 커밋·푸시·운영 배포를 수행하지 않는다.
완료조건: 입력·provider 인증 검증 실패 시 사용자 생성/JWT0, 동일 카카오 사용자의 동시 최초 로그인은 단일 UUID다. 검증된 계정 저장 직후 요청이 취소되면 계정 행은 유지되고 JWT는 발급하지 않을 수 있다.

## 조사 / 공식 계약
- [카카오 토큰 정보](https://developers.kakao.com/docs/ko/kakaologin/rest-api#req-access-token-info): 고정 GET `https://kapi.kakao.com/v1/user/access_token_info`, Bearer access token.
- 응답 `id` Long, `app_id`·`expires_in` Integer를 양수로 검증하고 설정된 앱 ID와 정확히 비교한다.
- 기존 `users.external_id` UNIQUE, nullable email/password와 JWT `token`/`user_id` 응답을 재사용한다. 마이그레이션은 필요 없다.
- 기존 `EnsureUser`는 SELECT/INSERT여서 재사용하지 않고 원자적 소셜 전용 메서드를 추가한다.

## 설계 / 고정 API
- `POST /v1/auth/kakao`, `application/json`, 정확히 `{"access_token":"..."}`만 허용한다.
- 입력 상한16KiB·token4096바이트, duplicate/unknown/null/잘못된 UTF8/EOF/빈값/공백·CRLF를 거부한다.
- `KAKAO_APP_ID`는 canonical positive int64 문자열이어야 한다. 비어 있거나 잘못됐으면503으로 차단한다.
- upstream은 위 HTTPS URL 하나만 사용한다. redirect0, timeout5초·body16KiB·TLS/hostname 검증 유지.
- raw provider 오류·토큰을 로그/응답/저장에 넣지 않는다. 응답은 `Cache-Control: no-store`다.
- `external_id=kakao:<app_id>:<id>` UPSERT RETURNING으로 생성/재사용하며 이메일은 NULL이다.
- 성공200은 기존 `{token,user_id}`. 입력400/415/413, 잘못된 토큰401, 설정 없음503, provider 장애502, 저장 실패500을 일반화한다.
- Android는 SDK2.26.0과 Native App Key/HTTPS backend origin 설정을 사용하며 기존 공통 계정·취소·메모리 세션을 유지한다.
- SDK 초기화는 main thread·logging=false, 직후 기본 manager.clear→메모리 manager 교체를 첫 인증 전에 마친다. 발급 토큰의 디스크 쓰기는0이며 SDK 초기 prefs 읽기/버전 metadata까지0이라고 주장하지 않는다.
- 빌드에 고정한 HTTPS backend origin과 현재 주소가 정확히 같아야 한다. 키/주소 누락 시 비활성화하고 callback manifest를 정확히 등록한다.
- 카카오톡 미설치/허용된 오류만 계정 로그인으로 최대1회 전환하며 사용자 취소는 fallback0이다. 취소/로그아웃/서버 변경 뒤 stale callback이 세션을 만들지 못하게 검사한다.

## 대안 / 롤백
- 채택: 서버 token_info 검증. 이메일 없이 앱과 회원번호를 확인할 수 있다.
- 기각: SDK가 전달한 회원번호만 신뢰. 서버가 토큰의 유효성/앱 귀속을 확인할 수 없다.
- 보류: 서버 OIDC nonce 검증. 이번 요구보다 추가 설정·교환 경계가 크다.
- 롤백은 설정 OFF/로그인 버튼 비활성화다. 이미 만든 소셜 계정 행·기존 사용자 자료는 자동 삭제하지 않는다.

## 단계 / 검증
- [x] TDD RED→GREEN으로 strict 입력·잘못된 앱/만료/형식/redirect/timeout/과대 응답 및 입력·인증 실패 시0store0JWT 검증.
- [x] verifier·handler·atomic store 구현, Android 고정 계약 전달.
- [x] 별도 `kakao_auth_test` PostgreSQL에서 동시24개 최초 로그인 단일 UUID·앱/사용자 구분·로컬 계정 비병합 검증(0.15초).
- [x] [공식 등록 안내](../wiki/kakao-login-setup.md)·공개 debug key hash·설정 OFF 동작·실제 자격 미검증 한계를 문서화했다.
- [x] root의 필수 Go/앱 검사와 독립 보안 검수를 통과하고 실제 실행/미실행을 구분했다.

## 리스크
최초 키 없는 빌드·실제 설정 연결·후속 실제 인증 결과는 아래 증거를 구분한다. root가 실제 인증·공통 세션·인증 커뮤니티 GET 성공을 확인했다. 새 동의 버튼을 사용자가 직접 눌렀는지는 별도로 관측하지 않았으며 외부 인증 UI를 자동 조작하지 않았다.
기존 로그인·데이터와 소셜 신규 계정은 별개이며 명시적인 계정 연결 기능은 이번 범위가 아니다.

## 관측 증거
집중 `go test -race`는 auth5·store1·API6(실제 PG 포함), 총12개 PASS다. PG 동시24요청 test1.42초. [backend 증거·source SHA](../tmp/kakao-login-review/backend-verification.json)에 실제 실행과 미실행 경계를 기록했다.

[root 최종 host 검증](../tmp/kakao-final-verification/host-verification.json): `check.sh`·`check-app.sh` exit0, fresh 앱170+코어81=251개 실패/오류/skip0, debug/test APK와 release Kotlin 컴파일 성공, 검사 중 source SHA 변경0. full release APK/lint 성공을 의미하지 않는다. [독립 보안 검수](../tmp/kakao-login-review/security-review-v1.json)는 미해결 P1/P2가0이다.

[실기기 업데이트](../tmp/kakao-final-verification/device-update-receipt.json)는 설치 Success·시작 ok다. 업데이트 전후 파일137개, profileInstalled를 제외한136개 및 원본 보호115개 metadata 변경0, capture manifest13개/TEST3개 유지다. 영상 byte hash 검증은 하지 않았다. 실제 UI 로그인 동선·카카오 외부 인증은 키 미등록으로 미실행이며 기존 backend 서비스는 재시작하지 않았다.

## 후속 실제 등록·로컬 연결 / 2026-11-18
사용자의 콘솔 연결 요청으로 root가 앱1655676의 Android 패키지·debug 키 해시 등록과 카카오 로그인 ON을 확인했다. Android의 실제 설정 빌드 검증은 담당자의 별도 증거를 따른다. 위 최초 검증 당시의 키 미등록·서버 미재시작 기록을 소급 변경하지 않는다.

Mac `device_qa`의0600 비공개 제어 설정에 `kakao_app_id=1655676`만 추가하고 `KAKAO_APP_ID` 환경으로 전달했다. 검증된 소스로 새 API 바이너리를 빌드해 **로컬 API만** 재기동했다. 고정 TLS 프록시·PG·스키마는 변경하지 않았다. [실제 설정 연결 증거](../tmp/kakao-live-configuration/receipt.json): 정상 CA/hostname HTTPS health200, 실제 provider 무효 토큰401·no-store, users6/활성 글5/모집5/원장6 및11개 테이블 SELECT fingerprint 전후 동일, CA/key/기존 백업 SHA 동일이다. 이전 API 바이너리도 보존했다. 원문 토큰·비밀값을 출력하지 않았다.

유효 토큰의 계정 생성·실기기 동의/callback 성공은 이번 부정 토큰 검증으로 확인되지 않는다. 기존 이메일·카카오 계정은 계속 자동 병합하지 않는다.

## 실제 카카오 인증·자료 보존
root의 기기 로그 `PASS_REAL_AUTHORIZATION_AND_COMMUNITY_GET` / `kakaoConfiguredAuthorize=PASS`를 확인했다. 실제 OAuth·공통 세션의 origin/UUID·인증 커뮤니티 GET 성공과 `sdkStoredToken=false`, `consentAutomated=false`가 기록됐고 실행 exit0이다. 이는 새 사용자 동의 탭을 직접 관측했다는 뜻은 아니다.

[양성 후 SELECT 검수·백업](../tmp/kakao-live-configuration/real-auth-backup-receipt.json): 기존 합성6계정의 행 hash와 나머지10테이블 fingerprint 불변, 앱1655676 카카오 계정1개 추가·email/password NULL을 확인했다. 총 users7, 활성 글5·모집5·원장6이다. provider 회원번호·토큰은 출력하지 않았다. 새0600 `device_qa-after-kakao-auth-pass.sql`43,549바이트(SHA256 `48bfbe73eae6a0b19239b3c182f0eae408b0715118150980d957455d2d3608c2`)에 현재 상태를 보존했고 기존 baseline/폰 UI 덤프·CA/key는 변경하지 않았다. 이 검수 과정에서 seed·데이터 변경·서비스 재시작·ADB 조작은 하지 않았다.
