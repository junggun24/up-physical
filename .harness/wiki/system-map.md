# system-map — 아키텍처·데이터 흐름·진입점

> 태그: **Fact** (현재 코드 동작). 충돌 시 코드가 진실 → 이 문서를 고친다.

## 앱과 서버

- 휴대폰에서 촬영하거나 영상을 가져온 뒤 MediaPipe로 관절을 추정한다. 원본·촬영 정보·로컬 비교 영상은 기기에 보관한다.
- 서버에 동작을 저장할 때 색인, 골반 기준 좌표·신뢰도·프레임 시각을 전송한다. 인증된 계정별로 PostgreSQL에 저장하고, 검증된 모든 조각이 도착하면 공개한다.
- 다른 기기는 동작 목록·색인·조각으로 아바타를 복원한다. 원본 없는 재생은 자체 재생 시계를 사용한다. 원본이 있으면 영상과 비교할 수 있다.
- 현재 API의 HTTP 경로는 health, auth, motions와 폐지된 captures POST에 대한 410 응답이다. 과거 골격 채점 워커는 별도 개발 도구다.

- **`cmd/worker/main.go`** — 큐 소비 → `internal/analysis` 로 엔진 호출 → 결과 저장. graceful shutdown.
- **`cmd/seed/main.go`** — 레퍼런스 시드 등록 도구.

## 내부 모듈 (경계)

| 패키지 | 책임 | 핵심 |
| --- | --- | --- |
| `internal/contract` | 골격 스트림 계약 타입 + 경계 검증 | `Parse`, `Validate`(INV-1..8) |
| `internal/store` | PostgreSQL 데이터 계층 | pgx, 영상 세션/촬영 원본 메타·골격 세션/잡/레퍼런스/유저 |
| `internal/capture` | 원본 영상 메타데이터 계약 | 원본 ID·시간 의미·SHA-256·크기·형식 경계 |
| `internal/objstore` | S3 호환 오브젝트 스토리지 | minio-go, `PutBytes` |
| `internal/queue` | 잡 큐 | Postgres `FOR UPDATE SKIP LOCKED` (별도 브로커 없음) |
| `internal/analysis` | 엔진 호출 경계 | 상주 Python 엔진과 파이프 통신, ref 캐시 |
| `internal/auth` | 인증 | JWT 발급/검증, 비밀번호 해시 |

## 설계 의도 (Intent)

- **큐를 Postgres로** — 초기 운영 단순화. 별도 브로커(NATS/Redis) 도입 전까지 `SKIP LOCKED`.
- **엔진은 subprocess/상주 프로세스 경계 뒤** — 현재 리포의 Python 엔진은 손목 2D DTW
  기반 개발 스텁이다. 실엔진은 별도 확보·검증이 필요하다.
- **원본 스트림 보존** — 검증된 바이트를 그대로 objstore에 저장(재분석·회귀 대비).
