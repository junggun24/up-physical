# 기기 기능 시험용 보존 자료

## Fact

`deviceFeatureSeed`는 AndroidTest 전용이며 고정한 세 TEST ID만 추가한다.
기존 촬영·계정·서버에 쓰지 않는다. 자동 분석이나 학습을 실행하지 않는다.

| 끝자리 | 라이브러리 제목 | 자료 |
| --- | --- | --- |
| `0101` | `[테스트] 합성 팔 흔들기 - 분석 실측 아님` | 합성 RGB + 선언한 33관절 궤적 |
| `0102` | `[테스트] 합성 코트 단식` | 합성 RGB + 수동 코트/2명/공 기록 |
| `0103` | `[테스트] 합성 코트 복식` | 합성 RGB + 수동 코트/4명/공 기록 |

ID 공통 앞부분은 `8f5e1d30-4618-4d31-9b75-20261118`이다.
각 영상은 640×360, 3초, 30fps, 무음이며 화면에도 합성 표시가 있다.
실제 디코더가 반환한 90개 PTS를 선언값과 대조한다.
관절은 영상 추정/실측 결과가 아니며 모델 ID도 `synthetic-device-feature-v1`이다.
생성자 소스 체크섬을 포함한 선언 파일의 SHA를 모델 provenance로 사용한다.
`MotionPreviewViewer`도 합성/비실측 배너를 표시한다.

## Intent

일반 학습 모델의 검증 조건을 바꾸지 않는다. debug 변형에서만 고정 ID·원본 SHA·
서명된 앱의 선언 SHA·관절 값·실제 PTS·private 경로·sidecar 증거가 모두 일치해야
합성 모션을 읽는다. release adapter는 항상 false다.
`SyntheticFixturePolicyTest`는 다른 ID/원본/모델/sidecar/경로와 비활성 정책을 거부한다.

## Procedure

빌드된 앱과 test APK를 설치한 기기에서 담당자가 다음 계측을 실행한다.
이는 기존 자료를 삭제하는 계측이 아니다. 사용자가 보존을 요청했으므로 자동 정리하지 않는다.

```sh
adb -s 192.168.0.63:40175 shell am instrument -w -e deviceFeatureSeed true com.upphysical.app.test/com.upphysical.app.pose.HdrFixtureInstrumentation
```

성공 출력은 `deviceFeatureSeed=SEEDED TEST_ONLY retained=3 ...`이다.
기존 동일 TEST ID가 있으면 원본/메타데이터/관절/경기 기록/최종 inventory가
정확히 같을 때만 재사용하며, 불일치는 실패하고 덮어쓰지 않는다.
`files/device-feature-seed-v1/inventory.json`에 생성 ID·원본/manifest/모션/경기 SHA와
실제 디코더 PTS가 남는다. 원래 촬영의 보존 검사는 파일 목록·크기·수정 시각 메타데이터
비교다. 원본 영상 바이트를 복사하거나 전체 원본 SHA를 계산한 검사는 아니다.
컴파일 성공은 기기 실행 성공이 아니다.

## 2026-11-18 실제 기기 관측

S25 Ultra에서 root가 실행한 `device-feature-seed-v1.log`는 `retained=3`,
`existing_capture_overwrites=0`, `actualDecodedPTS=true`, 계측 코드 `-1`을 반환했다.
seed 안의 strict guard 양성 검사도 이 성공 경로에 포함된다. inventory SHA는
`51e57c6440fa22c851f5d7354f259a30eed06858d1a51f23a67cc9b181348673`이다.
촬영 manifest 10→13개, 파일 116→135개이며, `profileInstalled`를 제외한 기존 파일
115개의 크기·수정 시각 메타데이터에 변화가 없음을 전후 목록으로 확인했다.
세 TEST 자료는 사용자 요청에 따라 기기에 남겼다.

별도 backendSmoke의 실제 HTTPS API 통신은 합성 4계정·게시글5·모집5·랭킹 ±2/±4·
401/404·origin 거부·원래 합성 baseline 보존을 통과했다. 같은 계측의 실제 UI 단계는
`UI_COMMUNITY_REAL_NAVIGATION` timeout으로 실패했다. 이 첫 실패는 보존했다.
이후 사용자가 잠금을 해제하고 bounded accessibility BFS 선택자를 적용한 test APK로
재실행한 `backend-smoke-v2.log`는 API와 실제 UI 모두 PASS, 계측 코드 `-1`을 반환했다.
실제 MainActivity·공통 AccountViewModel의 HTTPS 로그인·커뮤니티 합성 글 제목·
서울 단식 게임차 +2/-2 및 복식 +4/-4 표시를 확인했다. 일회용 자격 입력 파일 삭제,
기존 합성 게시글5·모집5 보존도 통과했다. UI 검증 후 재대조한 전체 파일은137개이며
seed 직후135개에서 추가된2개는 TEST 팔 흔들기 generation의 viewer 캐시다.
원래 보호파일115개의 경로·크기·수정 시각은 여전히 같고 TEST3/전체 manifest13개가
남아 있다. 이 확인도 원본 바이트/SHA 검사를 뜻하지 않는다. 로그인 키보드 입력·회원가입 폼은 검사하지
않았다. 합성 모션의 실제 앱 화면 재생·코트 UI 전체 확인이나 원본 분석 정확도를
이 결과로 확대하지 않는다.

최신 main/debug 변경 뒤 필터 없는 `:app:testDebugUnitTest`를 offline/fresh로 실행해
159개가 통과했다. 앞선 전체 검증과 Go·마이그레이션·코어·공유 입력 109개의 SHA가
같아 core 81개 결과를 재사용한다(159개 신규 실행 +81개 유효 재사용 =240개).
release 합성 adapter Kotlin 컴파일은 통과했으나 전체 `assembleRelease`는 offline에서
lint-gradle 미캐시로 실패했다. 처리된 release 리소스에 QA CA가 없다는 부분 증거와
release APK 전체 빌드 통과를 구분한다.

최신 실측 영수증은 `.harness/tmp/device-feature-seed-v1/consolidated-device-followup-v3.json`이다.
v1/v2 영수증과 첫 UI 실패 로그도 보존한다.

재생성: `python3 .harness/runners/make-device-feature-fixtures.py`.
생성자를 바꾸면 선언 SHA 및 debug trust pin도 바뀌므로 기존 fixture를 묵시적으로 교체하지 않는다.
정리가 필요하면 사용자의 삭제 지시 후 앱에서 위 세 `[테스트]` 항목만 개별 삭제한다.
일괄 `pm clear`, 앱 삭제, capture 폴더 전체 삭제는 정리 절차에 포함하지 않는다.
