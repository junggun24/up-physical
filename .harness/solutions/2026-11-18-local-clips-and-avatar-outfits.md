# 실제 공유 파일과 의상 색상 경계를 검증하기

**Fact:** 기존 앱에는 원본 ZIP 내보내기와 Media3 분석용 변환은 있었지만 짧은 MP4 저장/공유는 없었다. 기존 GLB는 의상과 피부를 하나의 material에서 vertex color로 표현했다.

## 결정

원본 수동 구간 → 기존 Media3 Transformer의 실제 H.264/AAC 인코딩 → 완성 MP4 미리보기 → Android 저장/공유를 연결했다. 원본·편집 영상 서버 저장은 사용자 최신 정책으로 제외했다. 미리보기 프레임이 없으면 공유 완료로 보지 않고 버튼을 활성화하지 않는다. 실제 파일 코덱·길이·오디오를 검사하고 실패/취소 사본을 정리한다. FileProvider는 전용 공유 캐시 경로만 허용한다.

GLB material 전체 tint는 피부까지 바꾸므로 의상 편집으로 채택하지 않았다. 원본 SHA를 고정하고 COLOR_0의 세 상의 팔레트에 해당하는 1,427개 vertex만 메모리 사본에서 변경했다. 원본 파일, 피부와 비대상 vertex, 분석 관절, geometry, weights, morph를 변경하지 않는 것을 전체 바이트 비교로 검증했다. 별도 자산 다운로드·모델 학습·새 의존성은 필요하지 않았다.

리뷰에서 의상 선택으로 새 AthleteSurfaceView를 만들어도 AndroidView가 기존 factory 결과를 유지하는 문제가 확인됐다. AndroidView의 factory는 composition에서 한 번 호출되므로 새 instance를 전달한 것만으로 native child가 바뀌지 않는다([공식 API](https://developer.android.com/reference/kotlin/androidx/compose/ui/viewinterop/AndroidView)). `key(athlete)`/`key(surface)`로 native view의 수명을 instance와 맞췄다. 기존 playback-layout 계측에는 실제 색상 선택→native child identity 교체→닫힌 old view 제거→새 view의 presented frame→설정 복구 검사를 추가했다. 기기 없어 이 계측은 아직 실행하지 않았다.

별도 리뷰에서 SNS 미리보기에도 같은 수명 문제가 확인됐다. URI/선택 범위로 새 ExoPlayer를 만들면서 기존 TextureView factory를 유지하면 새 player가 surface를 받지 못해 완성 미리보기와 저장·공유가 막힐 수 있었다. `key(player)`로 묶고 실제 production ClipVideoPreview를 source→완성 MP4→다른 source 구간으로 두 번 전환하는 기기 계측을 추가했다. native TextureView 교체·old child 제거·새 first-frame callback과 실제 빨강/초록 픽셀을 검사한다. 이 계측도 준비·컴파일과 실제 기기 통과를 구분한다.

## 실기기에서 확인한 clipping 원인

S25 Ultra 실제 시험에서 `requested=1000..2000ms actualTrack=3000ms samples=90 firstPTS=0us lastPTS=2966666us`로 실패했다. 원본 전체3초가 출력된 것이다. Media3 1.8.0 실제 AAR bytecode에서 raw ProgressiveMediaSource.Factory가 MediaItem의 clipping 구성을 읽지 않는 반면 DefaultMediaSourceFactory는 ClippingMediaSource wrapper로 start/end를 적용함을 확인했다. 분석용 무구간 변환에 쓰던 raw progressive factory를 새 구간 export에 재사용한 것이 원인이었다.

SNS export loader와 원본 구간 preview에서만 DefaultMediaSourceFactory로 교체했다. local URI-only data source와 성공 조건은 유지했다. 실제1초/30frame·중간 초록 픽셀·audio sample 구간·native preview 교체를 회귀 oracle로 사용한다. 길이 허용치 확대·metadata 변경·예상 수치 하드코딩으로 실패를 숨기지 않는다. 수정 APK의 실제 기기 재검증 결과는 별도 기록한다.

고정된 `share-clipping-fix-v1` APK로 실제 S25 Ultra 재검증이 통과했다. 무음/소리 포함 모두1,000ms30frame, videoPTS0..966,666µs, 오디오47sample·초록 실제 픽셀이 확인됐고 원본 SHA도 같았다. 같은 production preview의 source→export→source2cycles/native View4회 교체/실제 firstframe5회와 빨강·초록 픽셀을 확인했다. `INSTRUMENTATION_CODE:-1`/명시적 PASS를 모두 확인했으며 shell exit0만 사용하지 않았다. 로그는 `.harness/tmp/product-456-device-20261118/share-clip-fixed-v1.log`다.

## 검증의 한계

ClipRange 5개·의상 4개 JVM 시험과 앱/계측 APK 빌드가 통과했다. 초기 Mac 검수에는 기기가 없었고, 후속 S25 Ultra 시험에서 위 clipping 실패와 수정 후 실제 codec/production preview 통과를 확인했다. 실제 문서 저장·외부 앱 게시와 다른 제조사/HDR 지원까지 성공했다고 하지 않는다. 파일의 이름이나 callback만으로 인코딩 성공을 가정하지 않으며, 출력 프레임·트랙·원본 불변을 실제 기기에서 확인한다.

## 환류

- 기존 material 수와 vertex 색상 표현을 먼저 확인한다. 색상 UI만 만들거나 피부까지 tint한 결과를 의상 변경으로 표시하지 않는다.
- 공유 권한은 전용 파생 출력 폴더로 제한하고 원본 보관 폴더를 FileProvider에 등록하지 않는다.
- 앱/테스트를 여러 직무가 함께 수정할 때 다른 파일의 진행 중 RED를 자기 기능의 RED/GREEN 증거로 세지 않는다. 실제 자기 테스트의 미구현 실패와 최종 통과를 확인한다.
- 기기 없는 Mac에서 할 수 있는 데이터 불변식·컴파일 검증을 마치고, 남은 실제 하드웨어 검증을 문서에 명시한다.

[사용법·제약·실측](../wiki/local-clips-and-avatar-outfits.md).
