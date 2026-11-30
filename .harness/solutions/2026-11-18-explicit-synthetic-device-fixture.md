# 합성 동작을 실제 모델로 위장하지 않는 기기 fixture

- 문제: 앱의 일반 모션 로더는 허용된 실제 추정 모델 ID/SHA만 읽는다.
  합성 관절에 실제 MediaPipe ID를 붙이면 분석 결과라고 오해하게 된다.
- 해결: 고정 세 TEST ID와 실제 원본/선언/sidecar/경로/관절 증거를 검사하는 debug-only
  adapter를 추가했다. release는 항상 거부하며 일반 모델 allowlist는 그대로 둔다.
- provenance: 생성자 소스 SHA를 포함한 선언 artifact SHA를 synthetic model SHA로 쓴다.
  자기 소스에 자기 SHA를 넣는 순환 구조가 아니다. 입력 시각은 실제 MediaCodec 출력이다.
- 보존: 동일한 기존 fixture만 재사용한다. 다른 데이터나 중단된 generation은 교체하지 않는다.
  신규 inventory는 atomic publish하며 사용자 자료의 전역 recovery/cleanup을 호출하지 않는다.
- 검증: 정책의 처음 미구현 RED 및 GREEN 로그는 `.harness/tmp/device-feature-seed-v1/`에 있다.
  debug AndroidTest와 release Kotlin 컴파일을 수행했다. 실제 기기 실행 결과는 실행 담당자의
  별도 receipt로 판정한다. 전체 release APK/lint 통과나 합성 영상의 실제 추정 정확도를 주장하지 않는다.
- 재현/자료 목록: [기기 기능 시험용 자료](../wiki/device-feature-test-data.md).
