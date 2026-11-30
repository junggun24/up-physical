# 카카오 로그인 등록·설정

## 현재 결과 / 2026-11-18

**실제 카카오 인증 → 자체 JWT 세션 → 커뮤니티 인증 GET가 통과했다.** 사용자는 동의를
완료하고 앱으로 복귀했다고 보고했으며 외부 동의 UI 자동화는0이다. 최종 APK도 주소 입력
없이 등록된 기본 origin과 활성 카카오 버튼을 표시하는 검사를 통과했다. SDK 메모리/prefs
토큰은 남기지 않았고 검증 종료 후 앱 세션은 로그아웃 상태로 정리했다.

최신 [독립 최종 영수증 v2](../tmp/kakao-login-review/configured-runtime-attempts-v2.json)는
실제 인증 APK와 최종 UI APK의 증거 귀속, 앱·코어254개 fresh PASS, 인증 엔진 SHA 불변,
기존 원본115파일 메타데이터·촬영13개/TEST3 보존, 기존6계정/10테이블 불변과 신규 카카오
계정1개 보존을 구분한다. 원본 영상 바이트/SHA 검사는 하지 않았다. 현재는 Mac 로컬 서버와
기기의 ADB reverse가 필요한 개발 연결이며 운영 배포나 full release APK 검증이 아니다.

사용자는 **커뮤니티 → 카카오 로그인**에서 다시 로그인할 수 있다. 기존 서버/이전 계정
주소가 없는 경우 주소를 따로 입력할 필요가 없으며 기존 명시 주소는 덮어쓰지 않는다.

## 설정 이력

2026-11-18 후속 설정에서 root가 사용자의 기존 카카오 앱 **업피지컬(앱 ID1655676)**을 확인하고 Android 플랫폼·로그인 사용 설정을 저장했다. 기존 Native key 레코드 ID6017174를 사용했으며 이 레코드 ID는 서버에 설정할 앱 ID와 다르다. Native key 원문은 이 문서에 기록하지 않는다. 코드/합성 시험·설정된 APK·실제 사용자 승인 로그인은 별도 검증이다. 기존 이메일 계정과 카카오 계정은 자동 병합하지 않는다.

## 카카오 개발자 콘솔

1. [Kakao Developers](https://developers.kakao.com/)에서 기존 앱1655676을 선택한다. 이번 연결을 위해 새 앱/키를 다시 만들 필요는 없다.
2. root가 Android 플랫폼에 패키지 `com.upphysical.app`과 현재 **debug** 키 해시 `E+wpA6pl13uq9G6aQNCZMqSbL9Q=`를 등록·저장했다. 다른 개발자/릴리스 서명은 각각 별도 해시를 확인·등록한다.
3. root가 카카오 로그인 ON을 확인했다. 이메일·프로필 동의 항목은 확장하지 않았다.
4. **앱 ID**(숫자)와 **네이티브 앱 키**를 확인한다. 앱 ID와 네이티브 키는 서로 다른 값이다. Admin 키·REST API 키·클라이언트 시크릿을 앱 설정에 넣지 않는다.

공식 근거: [Android 시작하기](https://developers.kakao.com/docs/latest/ko/android/getting-started), [Android 로그인](https://developers.kakao.com/docs/latest/ko/kakaologin/android), [토큰 정보 확인](https://developers.kakao.com/docs/ko/kakaologin/rest-api#req-access-token-info).

## 서버 / Android 설정

- 서버 환경변수 `KAKAO_APP_ID`: 콘솔의 양수 앱 ID. 공백·앞자리0·부호·잘못된 숫자는 허용하지 않는다. 미설정/잘못된 값이면 카카오 로그인만503으로 닫힌다.
- Android 빌드 설정 `KAKAO_NATIVE_APP_KEY`: 네이티브 앱 키(32자리16진수).
- Android 빌드 설정 `KAKAO_API_ORIGIN`: 서버의 HTTPS origin. 경로·query·fragment·userinfo 없이 지정하고 앱 로그인 화면의 서버 주소와 같은 origin을 사용한다.
- Android 값은 Gradle `-P` 속성 또는 같은 이름의 환경변수로 주입한다. 속성이 환경변수보다 우선한다. 기존 APK의 설정은 바뀌지 않으므로 재빌드가 필요하다. 공개 클라이언트 키지만 사용자 설정을 저장소에 임의 커밋하지 않는다.
- Manifest callback은 `kakao<네이티브 앱 키>://oauth`다. 키/HTTPS origin이 없으면 버튼과 callback activity가 비활성화되고 SDK도 초기화하지 않는다.
- 기존 Mac 합성 서버의 **API 프로세스만** 새 binary와 앱 ID1655676 환경으로 재시작했다. 정상 TLS health200과 실제 고정 kapi로 보낸 합성 무효 토큰의401/no-store를 확인했다(설정 누락503과 구분). `device_qa` DB의11개 테이블 fingerprint/행 수, CA·키·기존 백업, TLS PID가 같고 PG/스키마는 변경하지 않았다. [API 설정 영수증](../tmp/kakao-live-configuration/receipt.json)의 실제 음성 검증이며 유효 사용자 로그인 증거가 아니다.

## 인증 경계

SDK2.26.0 초기화는 main thread·logging=false이며 첫 인증 전에 기본 token manager를 비운 뒤 메모리 manager로 교체한다. 새 인증 토큰은 앱 디스크에 저장하지 않는다. SDK 초기 prefs 읽기·버전 metadata까지 없다고 주장하지 않는다. 카카오톡 미설치/허용 오류에서만 계정 로그인으로 최대1회 전환하며 사용자 취소는 재시도하지 않는다.

앱은 `POST /v1/auth/kakao`에 `{"access_token":"..."}`를 전송한다. 서버는 고정 카카오 HTTPS 토큰 정보 URL에서 앱 ID·회원 ID·남은 유효기간을 검증한 뒤 자신의 `{token,user_id}`를 반환한다. provider 회원번호를 클라이언트에서 받아 신뢰하지 않으며 이메일·프로필·provider 토큰을 저장하지 않는다. 요청/응답 원문을 디버그 로그에 넣지 않는다.

입력·provider 인증 실패는 사용자 저장 이전에 거부한다. 유효 신원 저장 직후 연결이 취소되면 사용자 행은 남고 세션 응답은 전달되지 않을 수 있다. 재로그인은 같은 UUID를 사용한다. 비활성화는 설정 제거·앱 재빌드로 하며 기존 계정/자료를 자동 삭제하지 않는다.

## 검증 범위

서버는 injectable 가짜 provider로 잘못된 앱·만료·형식·redirect·timeout·과대 응답·입력 경계를 검증한다. 별도 `kakao_auth_test` PostgreSQL에서 동시24요청이 단일 UUID와 JWT를 받고 로컬 계정·앱/회원별 신원이 분리되는지 확인했다. 이는 실제 카카오 계정의 인증 증거가 아니다.

이번에 등록된 Native key와 `https://localhost:18443/`를 주입한 APK를 빌드했다. production·기존 단위 검사 소스가 동일하며 configured Kakao11개+기존 transport4개 검사, compiled callback enabled/정확한 scheme, 기존 서명·등록 키 해시 일치를 확인했다. 후속 bootstrap 확인용 AndroidTest 추가는 production 변경과 분리한다. 설정 파일은 gitignored 임시 경로·0600이며 검증 영수증에는 원문 키/서버 비밀/토큰을 넣지 않는다. Native client key는 필수 SDK/manifest 설정으로 APK에 포함되는 공개 식별자다. [configured 빌드 영수증](../tmp/kakao-configured-device-v1/receipt.json)에 연결한다.

폰의 공통 로그인 화면 서버 입력도 위 HTTPS origin과 같아야 한다. localhost 연결은 root의 기기 포트 연결·기존 debug 전용 CA를 쓰는 로컬 개발 환경이며 공개 배포 주소가 아니다. 실제 SDK 초기화·버튼 활성·양성 인증·검증 후 세션 정리는 각각 확인했다. 실제 키가 있는 모든 취소/지연 callback·브라우저/프로세스 재생성 경우까지 검증한 것은 아니다.

이후 실제 authorize 계측은 자체 앱의 카카오 버튼1회 클릭 뒤 공통 VM의 origin/UUID·
자체 JWT와 커뮤니티 인증 GET를 통과했다. SDK 메모리/prefs OAuth 토큰 부재와 기본
서버 설정 불변도 확인했다(`kakao-configured-button-selector-test-v1/authorize-device.log`,
code-1/root 명령 exit0). 외부 카카오 UI는 읽거나 자동 동의/입력하지 않았다. 사용자의
새 동의 버튼 물리 탭을 관찰했다는 뜻은 아니며, 기존 동의 여부와 무관하게 실제 토큰
교환·인증된 자체 세션 성공을 확인한 것이다. 이 양성 증거는 main APK `7851dc…138f`와
당시 test APK에 귀속하며 이후 초기 URL UX 변경의 새 화면 검증과 구분한다.

사용자도 동의 완료 후 앱으로 복귀했다고 회신했다(사용자 보고이며 물리 탭 직접 관측은
아님). 사후 DB 검사는 기존6계정 불변·나머지10테이블 fingerprint 동일·신규 앱1655676
소셜 계정1개(이메일/비밀번호 NULL)를 확인했다. 이 실제 계정은 삭제하지 않았고 별도
0600 백업에 보존했다. [인증 후 보존 영수증](../tmp/kakao-live-configuration/real-auth-backup-receipt.json).

주소가 비어 있으면 매번 직접 입력해야 하던 부분은 `명시 서버 → 이전 계정 origin →
유효한 configured origin` 순으로 **로그인 폼 초기값만** 채우도록 보완했다. 기존 값이나
전역 저장 설정을 덮지 않으며 자동 로그인/외부 UI 조작을 추가하지 않는다. 관련3개
회귀를 포함해 앱173개+코어81개=254개를 새로 실행했고 실패/오류/skip0이었다. Go 입력78개와
SDK/HTTP/VM/manifest/build10개 SHA는 그대로여서 실제 인증 증거는 해당 엔진 범위에서
재사용한다. [최종 기본 주소 빌드](../tmp/kakao-configured-default-url-v1/receipt.json)의
새 APK `57be18…6e44`도 실제 초기 필드·버튼 검사를 통과했다. 이 검사는 SET_TEXT/카카오
클릭0이며 실제 인증을 다시 수행한 것으로 합산하지 않는다. [최종 기기 결과](../tmp/kakao-configured-default-url-v1/device-final-receipt.json).

configured APK 설치·앱 시작은 root 실기기 검사에서 통과했다. 설치 직전/직후137개 파일에서
`profileInstalled` 제외136개의 크기·수정 시각이 같았고 원래 보호파일115개/촬영13개/TEST3도
유지했다. 원본 영상 바이트 복사/SHA 검사는 하지 않았다. 첫 SDK 계측은
`SDK_BOOTSTRAP / IllegalStateException / code0`으로 실패했고 실제 카카오 클릭은0이다.
로그는 보존한다. 후속 실제 진단은 초기 `ready=false/initialized=true`에서 Main 완료 후
`ready=true/initialized=true`로 변하는 경합을 관측했다. SDK 초기화·등록 키 digest·origin·
logging OFF·메모리 manager·메모리/prefs 토큰 부재는 모두 통과했다. 이후 서버 입력과
버튼 선택자 timeout 두 건도 각각 실패 로그로 보존했다. 최종 버튼 선택자 재시험은 실제
서버 필드 입력·동일 필드 갱신·정확한 카카오 label의 활성 clickable 조상·기본 서버 설정
불변·토큰 부재를 모두 통과했다(`kakao-configured-button-selector-test-v1/smoke-device.log`,
계측 code-1). 카카오 label은 실제 `android.view.View`의 contentDescription이었으며
고정 Button class/텍스트 가정을 제거하고 실제 활성 버튼을 검사했다. 이 smoke의 카카오
클릭은0으로, SDK/버튼 성공과 실제 사용자 인증 성공을 구분한다.

이전 [host 검증](../tmp/kakao-final-verification/host-verification.json)은 필수 Go/앱 gate와 fresh 앱·코어251개 PASS, [독립 보안 검수](../tmp/kakao-login-review/security-review-v1.json)는 미해결 P1/P2가0이다. 당시 키 없는 빌드의 기록은 보존하고 이후 configured 실제 인증과 구분한다. 이전 [실기기 업데이트](../tmp/kakao-final-verification/device-update-receipt.json)는 설치·시작과 기존 파일 metadata 보존만 확인했다. full release APK·운영 배포·모든 실제 취소/지연 callback 동선까지 검증한 것은 아니다.
