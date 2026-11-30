# 카카오 서버 인증 경계와 원자적 신원 생성

카카오 로그인에서 클라이언트가 전달한 회원번호를 신뢰하면 다른 신원으로 세션을 만들 수 있다. 기존 `EnsureUser`의 SELECT 뒤 INSERT를 그대로 쓰면 동시 최초 로그인에서도 충돌할 수 있다.

서버가 고정 카카오 HTTPS token-info URL로 access token을 확인하고, 양수 회원번호·유효기간과 설정한 앱 ID의 일치까지 검증한 뒤에만 저장소를 호출한다. 입력과 provider 응답은 크기·정수 타입·중복 JSON·UTF8·redirect·시간을 제한하고 토큰/원문 오류는 로그나 응답에 넣지 않는다. 설정이 없으면503이다.

소셜 신원은 `kakao:<app_id>:<id>` UNIQUE 키에 `INSERT ... ON CONFLICT ... RETURNING`을 사용한다. 이메일 없이 새 계정을 만들고 로컬 계정과 병합하지 않는다. 동시 요청은 같은 UUID를 받는다. 검증 실패는 저장 이전에 멈추지만 유효 신원의 DB 저장 직후 취소는 계정 행을 남길 수 있으므로 모든 HTTP 오류의 DB rollback을 주장하지 않는다.

집중 TDD RED→GREEN, `go test -race`12개와 격리 PostgreSQL24개 동시 요청을 확인했다. 실제 카카오 앱이 없어 SDK→실제 provider 인증은 미실행이다. [검증·SHA](../tmp/kakao-login-review/backend-verification.json), [설정 안내](../wiki/kakao-login-setup.md), [계획](../plans/2026-11-18-kakao-login.md).

재발 방지는 고정 app audience 검증, 기존 로컬 auth 비병합, 원자적 신원 매핑을 유지하는 것이다. SDK 회원번호만 신뢰하는 방식은 기각했고 OIDC nonce는 별도 앱 설정 범위가 필요해 보류했다. 롤백은 설정을 끄되 이미 만든 계정·자료는 자동 삭제하지 않는 방식이다.
