# 백엔드 실행 가이드 (Go)

## 영상으로 아바타 만들기

1. **영상 추가**에서 **영상 선택 후 3D 만들기**로 분석할 사람의 전신이 보이는 영상을 선택한다. 갤러리 목록에 없는 파일은 **파일에서 3D 만들기**로 연다.
2. **3D 만들기**는 휴대폰에서 프레임을 읽어 골반 기준 관절 위치와 관측 신뢰도를 구한다. 원본은 폰에 남는다. 갤러리는 지속 읽기 권한으로 원본을 직접 읽고, 파일 제공자가 이를 지원하지 않으면 여유 공간을 확인해 기기 안에 복사한다.
3. 원본이 있는 기기에서는 영상과 아바타를 함께 확인할 수 있다. 개인적으로 원본을 백업하려면 원본 ZIP 내보내기를 사용한다.
4. **설정**에서 HTTPS 서버 주소와 본인 계정의 Bearer 토큰을 입력한다. 생성된 동작을 서버에 저장하면 관절 데이터만 전송한다. 다른 기기에서는 같은 계정으로 동작 목록을 불러온 뒤 선택해 아바타를 재생한다.

## 동작 서버 실행

PostgreSQL에 이 저장소의 `db/migrations/*.up.sql`을 번호순으로 적용한다(최신 0006).
처음 사용하는 DB에서는 `DATABASE_URL`과 `JWT_SECRET`을 설정하고 `go run ./cmd/api`를 실행한다.
서버는 기본 루프백에서 대기한다. 휴대폰에서 동기화하려면 신뢰 가능한 인증서를 쓰는 HTTPS 주소로 API를 제공한다.
`POST /v1/auth/signup` 또는 `POST /v1/auth/login`에 email·password를 보내면 응답의 token으로 로그인할 수 있다.
동작 서버는 PostgreSQL에 색인과 관절 좌표 조각을 기록한다. 클라이언트·프록시의 요청 본문 로깅을 끄고
폐지된 원본 업로드 경로는 프록시에서도 본문 버퍼링 전에 차단한다. 실제 서비스에 적용할 때 구버전 앱과 API도 함께 교체한다.

[동작 저장 API](contracts/avatar-sync/README.md) · [로컬 영상 계약](contracts/capture-session/README.md)

Android 빌드/검증(JDK 21, Android SDK API 36):

```bash
# Android Studio JBR 예시. 고정 로컬 경로를 프로젝트 설정에 저장하지 않는다.
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export GOCACHE="${TMPDIR:-/tmp}/up-physical-go-cache"
.harness/runners/check.sh
.harness/runners/check-app.sh
cd app
./gradlew :app:assembleDebug
```

APK: `app/app/build/outputs/apk/debug/app-debug.apk`.
컴파일·유닛테스트는 실기기 촬영 품질·생명주기·기기 간 동기화 검증을 대체하지 않는다.
상세 계약: `contracts/capture-session/README.md`, 촬영 절차: `.harness/wiki/video-collection.md`.

## 갤럭시에서 기본 3D 아바타 시험하기

1. **내 영상 → 샘플로 3D 만들기**에서 10초짜리 사이드 스쿼트를 바로 시험할 수 있다.
   첫 분석은 사람을 선택해 시작하고, 완료하면 **샘플 아바타 보기**로 다시 연다.
   본인 영상을 쓰려면 **영상 추가**를 연다. 갤러리 영상의 운동·동작·촬영 방향은 선택 사항이다.
   **대상자의 전신이 보이는 10–20초 영상**을 가져오거나, **직접 촬영**에서 카메라 권한을
   허용한 뒤 기기를 고정하고 촬영한다. 기존 영상 가져오기에는 카메라 권한이 필요 없다.
2. **내 영상 → 3D 만들기**에서 사람을 고르면 전체 영상을 분석한다. 사람을 고르기 위해
   미리보기 위치를 옮겨도 분석 범위는 고정된다. 일부만 처리하려면 원본을 재생하거나
   원하는 장면으로 이동한 뒤 **이 장면 분석**을 누른다. 재생 위치 전후 5초를 포함하고
   영상의 처음과 끝을 넘는 부분은 자른다.
   분석을 시작한 뒤 홈 화면으로 이동하거나 화면을 잠가도 기기에서 처리가 이어진다.
   알림을 허용하면 진행 상황을 확인하고 완료 알림을 눌러 해당 아바타를 열 수 있다.
   중단한 분석은 **내 영상 → 3D 만들기 이어서**로 다시 시작한다.
3. **내 영상 → 3D 보기 → 재생**을 누른다. 이전에 만든 결과도 재분석 없이 보정된 아바타로 열린다.
   **원본 비교**를 누르면 같은 시점의 기기 영상과 함께 확인할 수 있다. 시간 막대로 원하는 자세에서 멈출 수 있다.
   **관측한 관절만 보기**로 보조 표시를 끌 수 있다. 황토색은 추정한 팔다리 구간,
   회색 줄무늬는 관측이 어려운 부분의 기본 자세다. 관측 공백에서 멈췄다면
   **다음 관측 장면으로**를 눌러 가까운 실제 자세로 이동한다.
   아바타 화면 드래그는 시점 회전, 두 손가락은 확대/축소다.
4. 완료된 결과는 기기에 별도로 보관한다. 다시 열 때 원본·모델·전처리 식별자를 검사한다.
   취소·실패 시 원본 영상과 이전 완료 결과는 보존한다.

분석은 **1인·최대 60샘플/초**로 진행한다. 영상 길이에 고정 상한은 없으며 긴 영상에는
더 많은 처리 시간과 저장 공간이 필요하다. 0.3.0은 우선 원본을 직접 디코딩한다. 기기에서
직접 읽기 어려운 영상은 영상 트랙을 MP4로 옮기거나 SDR/H.264 분석용 사본으로 변환해 재시도한다.
미리보기에서 시점을 옮기거나 원본 재생과 사람 선택 화면을 오갈 때는 같은 작업의 변환 사본을
재사용한다. 선택을 마치거나 취소하면 앱 전용 캐시의 사본을 정리한다. 백그라운드 분석에서
원본을 직접 읽을 수 없는 경우에는 분석용 변환을 별도로 수행한다.

자동 변환까지 실패한 HDR10+ 영상은 삼성 갤러리에서 **편집 → ⋮ → 크기 및 형식 → HDR10+ → SDR → 완료**로
복사본을 만들고 앱에서 그 파일을 선택한다. 메뉴는 One UI 버전에 따라 다를 수 있다.
[삼성 갤럭시 HDR10+ 변환 안내](https://www.samsung.com/us/support/answer/ANS10003388/)

선택한 사람의 위치와 외형 단서로 프레임을 연결한다. 대상자가 가려지거나 후보를 구분하기 어려운 구간은 자세 결측으로 기록할 수 있다.
파생 결과는 `files/derived-motion/runs/<generation>/`에 최대600프레임씩 나눠 저장하고,
`<capture_id>.motion.json` 포인터를 완료 후 원자적으로 바꾼다. 재생은 필요한 조각만 읽으며
기존 `<capture_id>.json` 결과도 읽는다. 완료 결과는 현재·직전 세대를 보관한다.
취소한 작업은 새 임시 세대만 정리한다. 원본 ZIP 내보내기와 관절 데이터의 서버 저장은 각각 별도 동작이다.

좌표는 MediaPipe 월드 관절의 **골반 기준 추정값**이다. 코트 이동, 장비 궤적, 팔뚝 비틀림,
얼굴/외형 복제, 정확한 신체 치수와 자세 교정 점수를 제공하지 않는다. 원본 재생 위치와의
비교는 근사이며 프레임 정밀도는 미검증이다. 정밀3D/복식4명에는 후속 다인 추적·보정·동기화가 필요하다.

추정 모델은 APK에 포함되고 앱이 추정을 위해 원본 영상을 서버로 업로드하지 않는다.
모델·라이브러리 출처/라이선스는 `app/app/src/main/assets/models/NOTICE.md`를 참고한다.

```bash
# 위 JDK/SDK 환경 설정 후 리포 루트에서
.harness/runners/check-app.sh
cd app
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

코어/영상 변환 수학 테스트·APK 빌드는 실기기 MediaCodec·MediaPipe·OpenGL 동작과
실제 사람의 3D 재현 정확도를 입증하지 않는다. 실행 기록은
`.harness/plans/2026-11-05-motion-preview.md`에 남긴다.

## 기존 분석 도구

`cmd/worker`, `cmd/seed`, `engine/`은 기존 골격 비교 실험용 도구다. 아바타 서비스 실행에는 PostgreSQL과 `cmd/api`만 필요하다.

## APK 요청 시 R2 배포

[최신 APK 다운로드](https://pub-7427f8b8a92c4472b8268d44eae7fbe9.r2.dev/latest.apk)는 매 버전 같은 주소를 사용한다.
사용자가 APK를 요청하면 다음 순서로 한 번에 한 버전만 배포한다.

1. `app/app/build.gradle.kts`의 `versionCode`를 올리고 `versionName`을 지정한다. 앱 테스트와 빌드 후
   `aapt dump badging`으로 `com.upphysical.app`과 두 버전 값을 확인한다. `apksigner verify --print-certs`로
   서명 인증서 SHA-256이 이전 배포본과 같은지 확인한다. 0.2.0의 인증서 SHA-256은
   `ef28017d0700f723810918de522d9e9c7b1b9a331045547aa5ef71a00f309337`이다.
2. 버전이 적힌 로컬 APK의 SHA-256을 기록한다. 버킷 `up-physical-apk-releases`의
   `releases/up-physical-<version>.apk`가 이미 있으면 내려받아 해시를 확인한다. 같으면 재사용하고,
   다르면 배포를 중지하고 새 버전을 부여한다. 버전 경로가 비어 있음을 확인한 경우에만 업로드한다.
3. Wrangler의 `r2 object put --remote --file`로 APK를 올린다. MIME은 `application/vnd.android.package-archive`,
   `Content-Disposition`은 버전이 적힌 파일명의 `attachment`로 지정한다. 버전 경로에는
   `--cache-control 'public, max-age=31536000, immutable'`을 사용한다.
4. 공개 버전 URL에서 파일 **전체를 GET**해 로컬 SHA-256과 일치하면 같은 파일을
   `latest.apk`에 `--cache-control 'no-store'`로 올린다. 최신 URL에서도 전체 파일의 해시를
   검증한 후 최신 링크와 버전 고정 링크를 함께 전달한다.

이 버킷의 게시 대상은 배포용 APK다. 영상과 사용자별 아바타 데이터는 앱의 별도 저장 정책을 따른다.
