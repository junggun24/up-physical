# security — 보안 기준 · 위협 모델 · 결정 로그

> 태그: **Fact/Intent**. up-security 에이전트의 검토 기준. 새 위협·결정은 여기 환류.

## 현재 서비스 경계

- 원본은 휴대폰에서 읽는다. 원본 영상·음성과 SNS 편집본 모두 서버에 저장하지 않는다. 편집본은 사용자가 기기에 저장하거나 OS 공유로 전송한다. 앱은 허용된 관절·시각, 선택한 커뮤니티 텍스트, 모집·참가·확인 경기 JSON만 전송한다. 촬영 영상·음성·썸네일·기기 정보는 동작 저장 대상에서 제외한다.
- 서버는 Bearer JWT로 계정을 확인하고, 허용된 JSON 필드를 검증해 PostgreSQL에 기록한다. 동작 데이터는 모든 조각과 최소 한 개의 관측이 있어야 조회에 공개한다. 커뮤니티/경기는 별도 인증·작성자/참가자·차단·상태 경계를 적용한다.
- 이전 영상 수집 POST는 본문을 파싱하지 않고 410을 반환한다. 서버에는 원본용 임시 파일이나 버킷을 만드는 경로가 없다.
- 실제 운영 환경에서 요청 본문 로그와 프록시 임시 버퍼 설정을 따로 검증한다. 이 저장소의 로컬 검증이 운영 인프라 설정까지 보장하지는 않는다.

## 규칙

1. **fail-closed** — 테스트 모드/환경이 불확실하면 write 거부. 부작용 egress(메일·결제·webhook)는
   stage에서 전부 인터셉트.
2. **prod 검증은 read-only** — smoke는 GET/로그인만, write 금지.
3. **사용자 격리** — 모든 조회는 인증 주체의 리소스로 스코프. 교차 접근은 차단급 버그.
4. **비밀은 코드·로그·커밋에 절대 없다.** 유출 시 즉시 로테이션.
5. 보안 영향 변경(auth·경계·egress·비밀)은 up-security 리뷰를 머지 게이트로.

## 알려진 백로그 (우선순위순)

1. 에러 응답에서 내부 오류 문자열 제거(로그에만 남기고 응답은 일반화).
2. JWT 검증의 게이트웨이/관리형 IdP 이관(UP-12) 및 토큰 TTL 재검토(30일은 길다).
3. 골격 데이터 보존 기한·사용자 삭제 요청 경로 설계.
4. 잡/세션 조회 엔드포인트의 소유자 검증 전수 확인.

## 레퍼런스 데이터의 권리 (2026-07-30 추가)

레퍼런스는 **타인의 자세를 제품의 기준으로 쓰는 자산**이다. 저작권·초상·약관이 동시에 걸린다.

- `reference_streams.rights_basis` 는 **NOT NULL** — 근거 없는 레퍼런스는 구조적으로 등록 불가
  (`ReferenceMeta.Validate` 가 DB 이전에 거부하고, DB CHECK 가 2차 방어).
- 허용 취득 경로(`source_kind`): `self_recorded` · `permission` · `cc_licensed` · `synthetic`.
  플랫폼 약관을 우회한 무단 수집은 이 목록에 없다.
- 허락을 받았다면 **원본 파일을 받는다**. 플랫폼에서 내려받는 행위 자체가 약관 문제이고,
  재인코딩·편집 컷 때문에 품질도 나쁘다.
- 표기 의무가 있으면(`attribution`) 앱 화면에 노출해야 한다 — 지키지 않으면 허락이 무효가 된다.

## 결정 로그

2026-11-05. 영상 수집과 관절 데이터 동기화를 분리하고 기존 원본 전송 경로를 폐지했다.
기존 서버나 백업에 이미 있는 원본의 보유 여부는 별도 운영 점검 대상이다.

2026-11-17 / Fact — floor 연구 입력 경계를 별도 검수했다. 새 helper의 unsigned frame-ID wrap과 NPZ 후행 count 검증을 수정했고, safe loaders·native/time/retry 상한·공식2D 자산/소스 hash·GT/S8 경계를 확인했다. [실험 계획](../plans/2026-11-17-floor-expanded-motion.md)과 `research/runs/floor-expanded-protocol-v1/input-boundary-security-review.json`에 범위/증거를 남겼다. 로컬 연구 API 검수이며 Go/auth/운영 보안 변경이나3D 품질 인증은 아니다. 기능 후보·최종 전체 게이트는 별도 판정한다.

2026-11-18. 공통 계정은 origin-bound 메모리 세션과 HTTPS 요청·취소·응답 한도를 사용하고 토큰을 영속화하지 않는다. 커뮤니티는 텍스트 JSON과 양방향 차단을 적용한다. 경기는 공개 모집의 가시성, 본인 수락 이력, 특정 점수 TeamA/B 권한을 분리한다. 이전 참가자가 이후 다른 선수의 비공개 결과를 보지 못하며, 차단 때문에 본인 대기 결과를 반려하지 못하는 상태도 막았다. 수락/탈퇴/전원 확인은 같은 모임 잠금과 원장 유니크 제약으로 보호한다. 서버/실제 격리 DB 검수와 Android 실기기 검수는 구분한다. 상세: [지역 경기](regional-matchplay.md), [텍스트 커뮤니티·계정](text-community-and-accounts.md), [수동 경기 관측](manual-match-review.md).

2026-11-18. 카카오 로그인은 고정 HTTPS token-info 응답의 앱 ID·회원 ID·만료를 확인한 뒤 앱/회원 복합 external_id로 자체 JWT를 발급한다. 이메일 자동 병합과 프로필 수집은 하지 않는다. Android는 고정 HTTPS backend origin에만 SDK 토큰을 보내며 취소·stale callback을 거부한다. SDK 초기 기본 prefs 읽기/버전 metadata까지0이라고 주장하지 않으며, 첫 인증 전에 메모리 manager로 교체해 새 access/refresh 토큰의 디스크 저장을 막는다. 초기 키 없는 빌드는 비활성으로 검수했고 이후 실제 등록·configured APK·SDK bootstrap 검증을 별도 phase로 기록한다. 사용자 동의/실제 인증과 설정 성공을 구분한다. 상세 조건·독립 검수: [카카오 로그인](kakao-login-security-review.md), [등록·설정 실측](kakao-login-setup.md).
