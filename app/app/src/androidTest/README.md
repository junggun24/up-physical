# 갤럭시 HDR 디코딩 시험

## SNS 원본 구간 MP4 시험

`share-clip-rgb-audio.mp4`는 FFmpeg로 만든 3초짜리 H.264/AAC 픽스처다. 0–1초는 빨강, 1–2초는 초록, 2–3초는 파랑이며 440Hz 소리가 있다. 아래 계측은 실제 Android 인코더로 1–2초를 무음/소리 포함 각각 내보낸 뒤 실제 MP4 트랙·길이·초록 프레임·원본 SHA 불변·취소 파일 삭제·FileProvider의 공유 폴더 제한을 확인한다. 실기기에서 실행해야 하며 빌드 성공은 이 검사의 성공이 아니다.

```sh
adb shell am instrument -w -e shareClip true com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

성공 기준은 `shareClip=PASS`다. 별도로 앱의 **내 영상 → 더보기 → SNS 짧은 영상 만들기**에서 구간 입력·완성 미리보기·저장·OS 공유·취소를 확인한다. 실제 SNS에 게시하거나 서버에 원본을 전송하지 않는다.

## 합성 계정의 실제 HTTPS 통신·화면 시험

`backendSmoke`는 실제 폰의 AccountClient·CommunityClient·PlayClient로 로컬 QA HTTPS 서버에 연결한다. 배포 API나 기존 사용자 계정 대신 별도로 생성한 합성 A/B/C/D 계정과 고정된 합성 게시글5개·모집 글5개만 사용한다. 릴리즈 TLS 검증을 완화하지 않으며 debug의 localhost 전용 공개 QA CA만 사용한다.

관리자가 별도 ignored `device-backend-qa-input.json`(0600)을 앱 전용 `cache/device-backend-qa-input.json`에 일회성으로 전달한다. 앱은 32KB 상한과 schema·localhost:18443 origin·합성 이메일/UUID를 검증한 뒤에만 네트워크를 사용하고, 입력 파일은 읽은 즉시 삭제한다. JWT 서버 비밀·토큰·개인 키를 이 파일에 포함하지 않으며 값과 예외 메시지를 로그로 출력하지 않는다. 공유 저장소에 자격 파일을 두지 않는다.

```sh
adb reverse tcp:18443 tcp:18443
adb shell am instrument -w -e backendSmoke true com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

성공은 `backendSmoke=PASS`와 `INSTRUMENTATION_CODE: -1`을 모두 확인한다. 명령 exit0만으로 통과로 세지 않는다. 결과의 `apiWire`는 실제 HTTPS 로그인4개, 글·모집·±2/±4 랭킹 읽기,401·404·origin 거부, 임시 자기 게시글의 권한·삭제를 검사한다. 원래 합성 글5개·모집5개는 수정하지 않고 전후 DTO가 같은지도 확인한다.

화면 시험은 사용자가 직접 잠금을 해제한 상태에서만 실행한다. 잠금 상태는 실패로 기록하며 테스트가 잠금을 해제하거나 인증을 우회하지 않는다. 실제 Activity의 화면 유지 플래그는 시험 중에만 켜고 종료 시 해제한다.

`actualUI`는 원래 MainActivity의 공통 AccountViewModel로 실제 로그인한 뒤 자신의 앱 패키지의 접근성 노드만 클릭한다. Compose의 가상 노드는 SDK 자식 노드 탐색으로 읽으며 최대 512노드·깊이40·노드별 자식128의 한도, 자신의 앱 패키지·표시 여부·유일한 클릭 대상 검사를 유지한다. 커뮤니티의 실제 합성 글 제목, 지역 경기의 서울 단식·복식 랭킹 수치를 확인한다. 기존 서버 설정은 읽기만 하며 토큰 주입·별도 가짜 Compose 화면을 사용하지 않는다. **로그인 폼의 키보드 입력이나 모든 게시/모집 작성 화면을 E2E 검증한 것은 아니다.** 기존 촬영 자료를 선택·분석하지 않으며 테스트가 추가한 임시 글만 정리한다. 무선 ADB 주소와 포트는 연결 때마다 달라질 수 있다.

`assets/hevc-main10-pq.mp4`는 FFmpeg/libx265로 만든 1초짜리 합성 영상이다. 위쪽 막대의 밝기와 색은 고정되어 있고 아래쪽 막대는 프레임마다 이동한다. 픽셀에는 ST 2084 PQ 함수를 적용했다. HEVC Main10, BT.2020/PQ, HDR10 정적 메타데이터를 포함한다. 픽스처 재생성 명령은 저장소 루트의 `python3 .harness/runners/make-hdr-fixture.py`다.

갤럭시 S25 Ultra를 USB 디버깅으로 연결하고 `app` 디렉터리에서 실행한다.

```sh
./gradlew :app:installDebug :app:installDebugAndroidTest
adb shell am instrument -w com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

성공 기준은 계측 출력의 `hdrFixture=PASS`다. 검사는 기기 안에서 무손실 MP4 재포장과 HDR→SDR AVC 변환을 각각 실행한다. 각 파일의 코덱을 읽고 구간 분석을 체크포인트에서 재개해 다섯 프레임의 시각을 확인한다. 완료 및 취소 후 임시 영상 삭제도 확인한다. 원래 분석 경로에서는 실제 MediaCodec과 MediaPipe를 통과하는 12개 프레임의 시각·원본 해시를 확인한다. 색상 막대에 사람이 없어 마지막에 ‘자세를 확인하지 못했습니다’로 끝나야 한다. 이 결과는 사용자의 스윙 자세 정확도나 모든 제조사의 HDR 프로파일을 검증하지 않는다.

실사용 확인은 별도다. 기존 오류가 났던 영상을 업데이트한 앱의 **내 영상 → 3D 만들기**로 다시 분석한다. 전신이 보이는 구간이 아바타로 재생되는지, 원본 재생과 시간 위치가 맞는지 확인한다.

## 완료 알림의 결과 열기

아래 두 명령을 순서대로 실행한다. 첫 계측 프로세스에서 테스트 전용 촬영 ID에 대한
완료 알림의 인텐트와 일회용 권한을 저장한다. 두 번째 프로세스에서는 실제 앱의 인텐트
처리기로 읽어 같은 촬영을 한 번만 여는지, 변조·교체·무효화한 요청을 거부하는지 확인한다.
각 명령의 성공 기준은 `analysisReceipt=PASS`이다. 이 검사는 실제 알림 표시나 영상 추정을 검증하지 않는다.

```sh
adb shell am instrument -w -e receipt issue com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
adb shell am instrument -w -e receipt verify com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

## 선택한 장면 전후의 추적

기기에 저장한 촬영 ID와 인물이 보이는 재생 위치(밀리초)를 지정한다.
계측은 원본에서 미리보기를 두 번 읽고 선택 장면의 첫 후보를 기준으로 전후 5초의
자세를 추출한다. 저장된 아바타는 교체하지 않는다.
양쪽에 검출된 프레임이 있고 출력 시각이 증가하면 `sceneSelection=PASS`와 프레임 수를 출력한다.

```sh
adb shell am instrument -w -e sceneCapture CAPTURE_UUID -e scenePositionMs 30000 com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

## 로컬 영상 진단 입력

라켓 검출 진단은 앱의 캐시에서 `racket-diagnosis-input.zip`과
`racket-diagnosis-input.json`을 읽는다. JSON은 ZIP 내부의 분류
`practice`, `serve`, `masked`, `squat` 중 필요한 항목을 로컬 촬영 ID로 연결한다.
양손 교차 누락을 재현할 때는 `wristPair`의 해당 촬영 ID와 함께
`-e wristCrossingProbeUs <source-pts-us>`로 원본 시각을 넘긴다.
이 입력 파일과 기기별 식별자는 로컬에서 관리한다.
