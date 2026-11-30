# 로컬 SNS 영상과 무료 상의 색상

**Fact / 2026-11-18:** Android에 원본 수동 구간 MP4 생성·완성 파일 미리보기·파일 저장·OS 공유와 운동선수 캐릭터의 무료 상의 색상 3종을 연결했다. 자동 하이라이트·아바타 영상 인코딩·SNS 게시 API·유료 구매를 구현한 것으로 표시하지 않는다. 사용자 최신 결정에 따라 원본과 편집 MP4를 이 기능에서 서버로 전송하지 않는다.

## 사용 흐름

1. **내 영상 → 영상 더보기 → SNS 짧은 영상 만들기**에서 시작·종료 초를 입력한다.
2. 최대 60초, 원본 화면 비율과 최대 높이 720px의 H.264 MP4를 기기에서 만든다. 작은 영상은 기기 인코더의 최소 지원 크기·정렬에 따라 출력 크기가 조정될 수 있다. 소리는 기본 제외이며 원본에 오디오가 있을 때 사용자가 포함할 수 있다.
3. 완성된 MP4의 첫 영상 프레임이 실제 미리보기에 나타난 뒤 **MP4 저장** 또는 **다른 앱으로 공유**를 누른다. 저장은 Android 문서 생성 창에서 사용자가 위치를 정한다. 공유는 OS 선택기를 열며 앱에서 자동 게시하지 않는다.
4. 편집기에서 취소하거나 닫으면 진행 중 인코딩을 취소하고 미완성 파일을 지운다. 공유한 임시 사본은 외부 앱이 읽을 수 있도록 남기며 24시간이 지난 파일을 다음 새 영상 생성 때 정리한다. Android가 캐시를 먼저 지울 수 있으므로 계속 보관하려면 MP4 저장을 사용한다.

구간 입력은 밀리초 단위지만 실제 영상 경계는 코덱·프레임 단위의 영향을 받는다. 인코딩 완료 뒤 실제 MP4의 영상 코덱·길이·오디오 선택을 검사한다. 10분 인코딩 제한, 256MB 출력 한도, 64MB 저장 공간 여유를 적용한다. 이 기술 한도는 무료/유료 정책이 아니다.

앱이 저장한 원본 SHA와 현재 원본이 일치하는지 생성 전후에 확인한다. 원본을 덮어쓰지 않으며 분석 시각·관절 파일을 바꾸지 않는다. FileProvider는 `cache/share-clips/`만 공유할 수 있고 일반 캐시·원본 보관 폴더를 노출하지 않는다.

## 무료 꾸미기

**분석 결과 보기 → 상의 색상 · 무료**에서 기본 민트·네이비·코랄을 고른다. 선택은 로컬 설정에 저장하고 운동선수 GLB를 메모리에 읽을 때 적용한다. 기존 비교용 마네킹은 별도 표시를 유지한다.

현재 athlete GLB의 SHA를 고정하고 GLB JSON/BIN/COLOR_0 경계를 검사한다. 상의의 주색·측면·목단에 해당하는 1,427개 vertex 색상만 바꾼 사본을 Filament에 전달한다. 피부 9,397개를 포함한 나머지 21,913개 색상 vertex, 위치·노멀·관절·weights·morph 및 다른 모든 바이트는 그대로다. 원본 `athlete.glb`는 수정하지 않는다. 알 수 없는 저장 프리셋은 무료 기본값으로 돌아간다.

## 검증과 남은 실사용 확인

- TDD: ClipRange와 AthleteOutfit이 없는 상태의 실패를 각각 확인한 뒤 구현했다. 다른 직무가 작성 중인 테스트나 화면 참조로 막힌 중간 빌드는 별도 작업 간 의존 오류였으며 성공으로 세지 않았다.
- 현재 focused JVM: `ClipRangeTest` 5개, `AthleteOutfitTest` 4개 통과. 원본 GLB SHA `40ff11d5423b33c3e0a1cd1c6f1d2b8dc3f99461221dc0c07c3d7e48684ea6f7` 불변, 대상 아닌 모든 바이트가 같은 것을 검사했다.
- `:app:assembleDebug`와 `:app:assembleDebugAndroidTest`를 오프라인 기존 도구로 빌드했다. 운동선수 native view 교체 수정 후 17초, 별도 SNS player/View 교체 수정 후 focused 시험과 두 APK 빌드는 7초에 통과했다.
- 실제 Android codec 시험은 [계측 가이드](../../app/app/src/androidTest/README.md)의 `shareClip` 경로로 준비했다. 빨강/초록/파랑 3초 H.264와 AAC 합성 자료에서 가운데 초록 1초만 무음/소리 포함 각각 인코딩하고 실제 픽셀·트랙·길이·원본 SHA·취소 파일 삭제·FileProvider 경계를 검사한다.
- 같은 `shareClip` 계측은 실제 production 미리보기의 원본→완성 MP4→다른 원본 구간 전환을 두 번 반복하며 TextureView instance 교체·old child 제거·새 first-frame callback·실제 원본/출력 픽셀을 확인한다. 미리보기 AndroidView는 `key(player)`로 player 수명과 함께 교체한다.
- 기존 `playbackLayout` 계측에는 실제 무료 색상 선택과 native AthleteSurfaceView 교체·old view 제거·새 view 프레임 표시·설정 복구를 추가했다. AndroidView는 instance별 key를 사용하며, 메모리 GLB 변경 검사만으로 UI 표시까지 통과했다고 하지 않는다.
- 초기 Mac 검수 당시에는 연결 기기와 AVD가 없어 실제 인코더·미리보기·문서 저장·OS 공유·Filament 표시·설정 재열기를 실행하지 못했다. 이후 S25 Ultra를 연결해 실제 codec 시험을 실행했으며 아래 실패와 수정 검증을 별도로 기록한다. APK 컴파일을 실기기 성공으로 표시하지 않는다. HDR·다른 제조사·다른 SNS 앱 지원은 별도 검증이 필요하다.

## Fact / 실기기 clipping 실패와 수정 검증 진행

S25 Ultra의 실제 `shareClip` 계측은 처음에 **실패**했다. source 1,000..2,000ms를 요청했지만 출력 MP4는 3,000ms·90frame·PTS0..2,966,666µs로 원본 전체였다. 실제 MediaExtractor 진단이며 단순 shell exit0을 통과로 세지 않았다. 실패 로그는 `.harness/tmp/product-456-device-20261118/share-clip{,-diagnostic}.log`에 보존했다.

Media3 1.8.0 실제 AAR bytecode를 확인하니 raw ProgressiveMediaSource.Factory에는 MediaItem clipping을 적용하는 경로가 없고 DefaultMediaSourceFactory가 ClippingMediaSource로 감싸 start/end를 적용했다. SNS export loader와 원본 구간 미리보기 두 곳을 DefaultMediaSourceFactory로 바꿨다. 선택 URI 외 읽기를 막는 local data source는 그대로다. 길이 허용치를 늘리거나 metadata를 고쳐 성공으로 만들지 않았다.

원래 가운데 초록색 1초 시험에 **정확히30frame/PTS0..966,666µs**와 소리 포함 경로의 오디오 sample 구간 검사를 추가했다. ClipRange5개와 앱·계측 APK 빌드는12초에 통과했다.

**S25 Ultra 수정 후 실제 통과:** 무음/소리 포함 모두1,000ms·30frame, 오디오47sample, videoPTS0..966,666µs였다. 실제 초록 픽셀과 원본 SHA 불변·취소 사본 삭제·FileProvider 폴더 경계가 통과했다. 원본→완성 MP4→다른 원본 구간2cycles에서 native TextureView4회 교체·실제 first frame5회·초록/빨강 픽셀도 확인했다. [실제 계측 로그](../tmp/product-456-device-20261118/share-clip-fixed-v1.log)의 `shareClip=PASS`와 `INSTRUMENTATION_CODE:-1`을 확인했다. 문서 저장·외부 SNS에 게시하기까지 검증한 것으로 확대하지 않는다.

```sh
cd '/Users/changsoft/Documents/ChatGPT/춉/up-physical/app'
JAVA_HOME='/Applications/Android Studio.app/Contents/jbr/Contents/Home' \
ANDROID_HOME='/Users/changsoft/Library/Android/sdk' \
./gradlew --offline --console=plain :app:testDebugUnitTest \
  --tests 'com.upphysical.app.share.ClipRangeTest' \
  --tests 'com.upphysical.app.motionviewer.AthleteOutfitTest' \
  :app:assembleDebug :app:assembleDebugAndroidTest
```

전체 앱·Go gate와 기능 4~6의 나머지 범위는 [개발 계획](../plans/2026-11-18-product-456-development.md)을 따른다. 이 문서는 이번 로컬 영상·의상 slice의 증거만 기록한다.
