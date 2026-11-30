# 카카오 로그인 독립 검수

**현재 판정: 연결된 로컬 debug 로그인 범위 PASS / 미해결 P1·P2 없음.**
[최신 v2 영수증](../tmp/kakao-login-review/configured-runtime-attempts-v2.json)에 실제 OAuth/
자체 인증 GET와 최종 자동 주소 UI PASS, fresh254개·증거 재사용·자료 보존을 귀속했다.
외부 동의 자동화0, 사용자 완료 보고는 있으나 물리 탭 직접 관측은 아니다. 세션은 검사 후
로그아웃했고 신규 계정은 보존했다. Mac/ADB 연결 밖의 운영 배포·전체 실제 오류 경로는
검증 범위를 벗어난다. 다음 초기 검수/실패 기록은 역사로 유지한다.

## Intent / 기술 잠금

2026-11-18 eng-review **CONDITIONAL**. 공식 Android SDK2.26.0의 토큰을
설정된 HTTPS 서버에서 검증한 뒤 기존 자체 JWT로 교환한다. 이메일 자동 계정 병합,
프로필 수집, 원본/편집 영상 전송은 추가하지 않는다. 계획은
[카카오 로그인](../plans/2026-11-18-kakao-login.md)이다.

조건은 고정 kapi URL·앱 ID 귀속·양의 회원/만료 값·strict 입력·원자적 계정 생성·
origin 고정·리다이렉트 거부·취소/늦은 콜백 방어·발급 토큰 비영속화다.
설정이 없거나 틀리면 비활성/실패로 끝나야 한다. 실제 자격이 없으면 외부 로그인
성공으로 표시하지 않는다.

## Fact / SDK 저장 경계

공식2.26.0 source에서 `TokenManagerProvider.instance`는 기본 저장소를 lazy 생성한다.
기본 `TokenManager`는 SharedPreferences를 읽고 SDK 버전/마이그레이션을 처리한다.
따라서 빈 prefs 객체 생성·초기 읽기까지0이라고 주장하지 않는다.

root 기술 결정은 Application main thread에서 `KakaoSdk.init(loggingEnabled=false)`
직후 기본 manager clear→memory manager 교체를 끝내고 이후 첫 인증을 시작하는 것이다.
이번 앱은 이전에 Kakao SDK가 없었으며, SDK가 새로 발급한 access/refresh 토큰의
디스크 저장을 금지한다. 공식 흐름의 PKCE를 재구현하거나 reflection을 쓰지 않는다.
`AuthApiManager`는 토큰 발급 시 provider의 현재 manager를 조회하므로 lazy client도
교체된 저장소를 사용한다. SDK는 callback 전에 setToken하므로 stale callback도
결과 전달 전에 memory clear를 수행해야 한다.

## 검수 관점

- 계정 탈취: 앱/회원 ID는 클라이언트 값이 아닌 고정 HTTPS token-info 응답에서 가져온다.
  앱 ID를 서버 설정과 비교하고 `kakao:<app_id>:<id>`만 원자적으로 생성/재사용한다.
- 정보 유출: 임의 서버 origin·redirect에 토큰을 보내지 않는다. 토큰/SDK Throwable/
  provider 원문 오류를 로그·사용자 알림·DB에 저장하지 않는다. 응답은 no-store다.
- 변조/서비스 거부: 입력·응답 크기·정수 범위·시간 제한을 적용한다. 입력·provider 인증
  검증 실패는 사용자 저장/JWT0, 저장 실패는 JWT0이다. 유효 신원 저장 커밋 뒤 연결이
  취소되면 사용자 행은 남을 수 있으며 재시도는 같은 UUID를 사용한다.
- 수명 주기: Talk 실패 시 Account fallback1회, 사용자 취소 시0회. 로그아웃/화면 종료/
  서버 변경 뒤 SDK callback이 인증 교환이나 계정 복원을 재시작하지 못해야 한다.
- callback: 정확한 `kakao{nativeKey}://oauth`와 공식 handler만 등록한다. 유효 설정이
  없을 때 SDK/버튼/handler의 활성 조건을 일치시킨다.

## 검증 기록과 한계

최초 설계 검수는 `.harness/tmp/kakao-login-review/eng-review-v1.json`, 구현 동결 후
독립 검수는 `.harness/tmp/kakao-login-review/security-review-v1.json`에 기록했다.
19개 현재 소스/asset SHA와 owner 검증 영수증의 차이는0, 미해결 P1/P2는 없다.
nonempty invalid origin에서 callback manifest만 활성화되던 P2는 Gradle fail-fast로
수정됐다. 공식 PNG의 심볼·국문 label·비율도 실제 이미지로 확인했다.

owner의 Android Kakao11개+기존 transport4개, backend 집중 race12개(실제 PG에서
동시24로그인 단일 UUID/계정 비병합 포함)를 관측했다. root 전체 게이트 로그와 현재
XML도 직접 대조해 앱170개+코어81개=251개 fresh, 실패/오류/skip0을 확인했다.
이 검수자가 해당 명령을 중복 실행한 것은 아니며 실행 주체/증거 SHA를 영수증에 구분한다.

최초 검수에서 사용자는 키 없는 코드·테스트·등록 가이드 구현 범위를 선택했다. 당시 debug
설정의 Native Key/API origin은 비어 있고 SDK·callback·버튼은 비활성이었다. SDK 소스 검수·
합성 provider 시험·실제 Kakao 계정 승인 시험은 서로 다른 증거다. 당시 마지막 시험은
미실행이었으며 아래 후속 실제 설정 phase에서 단일 양성 인증 경로를 확인했다.

## 후속 실제 설정 phase

사용자의 콘솔 연결 요청에 따라 root가 기존 앱1655676의 Native key 레코드6017174를
사용하고 Android 플랫폼/로그인 ON을 확인했다. QA는 원문 키를 영수증에 넣지 않는다.
configured APK/서명/정확한 callback/origin과 신규 설정의11+4 검사는 통과했고 기존
production·단위 입력 SHA는 같다. API만 새 앱 ID로 재시작한 뒤 실제 고정 kapi에 합성
무효 토큰을 보내401/no-store를 확인했다. 이는 유효 사용자 인증 증거가 아니다.
기존 DB11개 테이블/CA/TLS/백업은 보존했다. 독립 사전검수는
`.harness/tmp/kakao-login-review/configured-phase-preflight-v1.json`이다.

첫 기기 계측은 `SDK_BOOTSTRAP`에서 실패했다. 후속 실제 진단에서는 계측 스레드의
초기 ready=false/initialized=true→Main 완료 뒤 ready=true/initialized=true를 관측했고
전체 SDK/bootstrap 검사를 통과했다. 서버 필드와 버튼 선택자 timeout도 각각 보존했다.
최종 smoke는 exact contentDescription label과 가장 가까운 자체 앱의 활성 clickable
조상을 검증해 code-1/PASS를 반환했다. production 수정/검사 완화/카카오 클릭은0이었다.
root의 명시 authorize
옵션 외에는 카카오 버튼을 누르지 않는다. authorize도
자체 앱 버튼1회만 누르고 외부 카카오 동의/입력은 사용자가 직접 처리한다. 실제 성공은
공통 VM의 origin/UUID/JWT 및 인증 GET 증거를 받은 후에만 판정한다.

후속 authorize 실제 로그는 위 공통 세션·커뮤니티 인증 GET·SDK memory/prefs token
부재 검사를 통과하고 code-1을 반환했다(root 명령 exit0). 실제 인증 미검증 항목은 이
단일 양성 경로에서 해소됐다. 외부 동의 UI 자동화는0이며 새 동의 물리 탭은 관측하지
않았다. 증거는 main7851 APK에 귀속하고 이후 초기 URL 보완은 인증 SDK/HTTP 코드
SHA 불변과 별도 새 UI 검증에 근거해 재사용한다. 최종 UI는 주소 자동 초기값을 SET_TEXT
없이 검증했고 code-1/PASS였다. 새254개 검사와 source236/Go78/auth10 SHA 현재 일치,
원본115개 metadata·기존6계정/나머지10테이블 불변과 신규 소셜1개 보존을 확인했다.
원본 바이트/SHA와 계정 식별자 원문은 읽어 출력하지 않았다. 기존 실패 로그는 계속 보존한다.

공식 근거: [Android 로그인](https://developers.kakao.com/docs/en/kakaologin/android),
[토큰 정보](https://developers.kakao.com/docs/en/kakaologin/rest-api#req-access-token-info),
[SDK 버전](https://developers.kakao.com/docs/en/android/download).
