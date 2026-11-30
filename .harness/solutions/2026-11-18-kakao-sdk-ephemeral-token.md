# Kakao SDK 2.26.0: 발급 토큰을 디스크에 남기지 않는 공통 로그인

## Intent / 경계

카카오톡 우선 로그인과 카카오계정 브라우저 fallback을 공식 `UserApiClient`로 구현한다.
카카오 토큰은 빌드 시 등록한 HTTPS `KAKAO_API_ORIGIN`과 정확히 같은 origin에만
`POST /v1/auth/kakao {access_token}`로 교환한다. 빈 설정·HTTP·다른 host/port/path는 차단한다.
기존 이메일 사용자와 자동 병합하지 않으며 서버의 기존 `{token,user_id}` 세션을 공통으로 사용한다.

## Fact / SDK 저장소 제약과 실제 보장

공식 저장소의 `v2-auth-2.26.0-sources.jar`에서 `TokenManagerProvider.instance`는
`TokenManager.instance`를 기본 생성한다. 기본 생성자는 SharedPreferences를 읽고 버전 메타데이터를
쓸 수 있다. `UserApiClient.loginWithKakaoTalk/Account`는 내부에서 `AuthApiClient.instance`를 사용한다.
따라서 “기본 prefs 생성·읽기 자체가 0”이라고 보장할 수 없다.

`UpPhysicalApplication.onCreate`에서 첫 Activity/첫 인증 전에 `KakaoSdk.init(loggingEnabled=false)`를
호출하고 기본 manager를 비운 다음 provider의 manager를 `MemoryKakaoTokenManager`로 교체한다.
SDK auth manager는 provider 객체를 공유하고 발급 시점의 `.manager.setToken`을 사용한다.
**이 앱에서 새로 발급한 access/refresh/ID 토큰을 디스크 저장소에 위임하지 않는 것**이 실제 보장이다.
SDK callback은 성공·실패·취소·오래된 요청을 구분하기 전에 메모리를 비운다.
서버 교환 종료·명시 취소·로그아웃·서버 변경에도 정리하며 SDK logging은 끈다.

인증 stage를 직렬화해 카카오톡 실패에서만 브라우저 fallback을 한 번 허용한다.
사용자 취소·정상 오류 없는 빈 응답·중복/늦은 callback은 새 인증을 시작하지 않는다.
코루틴 취소와 token resume가 겹쳐도 교환 전 취소가 적용된다. 공통 VM의 generation guard는
이전 요청이 로그아웃 또는 새 로그인을 덮지 못하게 한다. 브라우저 전환 onPause는 취소 조건이 아니다.

## Fact / 공식 버튼

[공식 디자인 가이드](https://developers.kakao.com/docs/ko/kakaologin/design-guide)의
[리소스 ZIP](https://developers.kakao.com/tool/download/Kakao%20Login.zip)에서
`Kakao Login/PNG @3x/kakao_login_kr_medium.png`를 그대로 사용한다.
심볼·색·문구·비율을 변경하지 않고 224×46dp 이미지와 48dp 클릭 영역을 사용한다.
리소스 SHA256: `127e120dfcece13c45e652d8797b80968f273b3647289871e9008cde7923803e`.

## Fact / 실행 증거와 한계

- 최초 RED: 미구현 policy/flow/transport를 참조하는 8개 테스트의 컴파일 실패.
- 최초 GREEN: 8개와 키 없는 debug APK 빌드 성공. 후속 검수로 fallback/cancel 직렬화,
  production callback의 실제 메모리 삭제 회귀, 공식 버튼, invalid origin 설정 차단을 보강했다.
- 보강 후 `:app:testDebugUnitTest --tests '*KakaoLoginTest*' --tests '*AccountTransportTest*'
  :app:assembleDebug :app:compileDebugAndroidTestKotlin`을 offline 실행, 12초 성공.
  Kakao 11개·기존 transport 4개 모두 실패/오류/skip 0이다.
- generated BuildConfig의 native key와 API origin이 모두 빈 문자열임을 확인했다.
  SDK 미초기화·로그인 버튼 비활성화가 기본이며 가짜 키로 실제 인증을 시도하지 않는다.
- `.harness/tmp/kakao-android-receipt-v1/`에 XML·소스 해시·공식 SDK 소스/버튼 출처를 보존한다.
  전체 앱/코어 게이트와 기기 설치는 supervisor가 별도로 검증한다.
- 최초 구현 검수 시에는 카카오 개발 앱이 없었다. 이후 사용자의 요청으로 supervisor가
  앱1655676에 Android package와 기존 debug 키 해시를 등록하고 로그인 활성화를 확인했다.
  등록된 공개 native key와 localhost HTTPS origin은 ignored0600 환경 파일로만 주입했다.
  설정된 variant에서도 테스트15개와 APK 빌드가 성공했고, 기존 서명·프로덕션 소스·TLS는 불변이다.
- 이후 실제 기기에서 사용자가 직접 카카오 동의를 완료했고, 기존 공통 세션의 origin·UUID와
  인증된 Community GET, SDK 메모리/저장소 토큰 없음까지 계측 PASS/code-1로 확인했다.
  외부 동의 화면의 자동 클릭·입력은 없었다. 등록 절차는 `.harness/wiki/kakao-login-setup.md`를 따른다.

## Fact / 설정된 SDK의 실기기 초기화 검수

초기 계측의 `SDK_BOOTSTRAP IllegalStateException`은 Application 초기화 완료 전에
계측 스레드가 ready를 확인해서 발생했다. SDK36.1의 `ActivityThread`는 Instrumentation.onCreate
뒤 Application.onCreate를 호출하고, Instrumentation.start는 별도 스레드를 시작한다.
실제 기기에서 초기 `app=true config=true ready=false initialized=true`와 Main 스레드 경계를 넘은 뒤
`ready=true initialized=true`를 관측했다. 프로덕션 코드를 변경하지 않고 테스트의 관측 시점을 고쳤다.
그 뒤 등록 키 digest·HTTPS origin·logging off·실제 MemoryKakaoTokenManager·메모리 토큰 없음·
SDK prefs 토큰 키 없음 검사가 모두 통과했다.

이어서 실제 로그인 폼의 서버 입력칸 접근성 선택자가 실패했다. 실제 라벨은 EditText의
직접 자식 노드에 있었고, 그 입력칸에 ACTION_SET_TEXT 후 실제 표시값 변경을 확인했다.
카카오 이미지의 실제 노드는 `android.view.View`, text label 없음·contentDescription label 있음·
직접 clickable=false였다. 노드 class/text 한정 선택자를 독립 text/description과 유일한 실제
clickable ancestor 검사로 고쳤다. 원문 대신 알려진 라벨 관계의 boolean만 출력하고,
자신의 앱에서 라벨에 연결된 유일한 입력칸/버튼을 선택한다. 위치 인덱스로 추측하지 않는다.
`kakaoConfiguredSmoke`는 버튼을 누르지 않는다. `kakaoConfiguredAuthorize`는 supervisor가 명시해
실행할 때만 앱의 카카오 버튼을 한 번 누르고 최대180초 사용자 직접 동의를 기다린다.
외부 카카오 화면의 탐색·클릭·입력·스냅샷은 수행하지 않는다. 승인 뒤 실제 공통 세션과
인증된 Community GET을 확인하고 종료 시 로그아웃한다. 이 양성 인증 검사는 main APK
`7851dcbb…138f`, test APK `5477055a…1817`에서 실제 통과했다.

## Fact / 로그인 서버 초기값 보완

CaptureVM.serverUrl은 앱 시작 시 빈 메모리 값이라 매번 서버 주소를 입력해야 했다.
승인된 최소 보완으로 로그인 폼의 초기값만 `명시 server → 이전 account.lastUrl → 설정된 Kakao
origin → 미설정이면 빈값` 순서로 선택한다. 전역 서버 설정·SDK·인증·HTTP 코드는 변경하지 않는다.
우선순위/미설정/잘못된 설정 회귀3개를 RED→GREEN으로 추가했다.
최종 configured variant는 앱173개·코어81개, 총254개를 `--rerun-tasks`로 새로 실행해 모두 통과했고,
APK 두 개 빌드와 필수 check-app(Kotlin→Go INV)이 통과했다. Go 필수 검사는 입력78개 SHA 불변을
확인한 후 기존 PASS를 재사용했다. `.harness/tmp/kakao-configured-default-url-v1/`에 XML·해시를 보존한다.
이 최종 variant의 `kakaoExpectDefaultOrigin=true` 검사는 서버 필드가 처음부터 origin을 표시하고
버튼이 활성인지 확인하며 ACTION_SET_TEXT·추가 OAuth를 하지 않는다. 최종 기기 검사는 supervisor가 수행한다.

공식 SDK 근거: [Android 시작하기](https://developers.kakao.com/docs/ko/android/getting-started),
[Android 로그인](https://developers.kakao.com/docs/ko/kakaologin/android),
공식 Maven `https://devrepo.kakao.com/nexus/content/groups/public/com/kakao/sdk/`의 2.26.0 소스.
