# 업피지컬 — 서버 배치와 파일 저장·처리 도면

작성: 2026-11-18 / 기존 [자체 서버 설계](2026-11-18-low-cost-selfhosted-infrastructure.md)의 시각화.

**Fact:** 휴대폰 파일 경로·관절 JSON 동기화·DB 테이블은 현재 소스에서 확인했다. 이 문서 작업으로 앱을 실행하거나 서버를 구축하지 않았다.
**Intent:** 아래 Cloudflare 연결·A/B 장비·복제·백업·UPS는 권장 배치이며, 실제 배포 상태를 뜻하지 않는다. 기존 $5 상품은 Workers Paid로 가정했고 계정은 확인하지 않았다.

## 1. 한눈에 보는 전체 배치

실선은 정상 서비스 데이터 흐름, 점선은 별도 보호·전원·모델 배포 경로다. 응답은 요청의 역방향이다.

```mermaid
flowchart TB
    subgraph phone["사용자 휴대폰 · 현재 파일 처리 경계"]
        app["원본 영상 → 기기 내 분석 → 3D 재생<br/>SNS MP4 생성·저장·공유"]
        local[("휴대폰 저장소<br/>원본 영상·모션 JSON·편집 영상")]
        app <--> local
    end

    edge["기존 Cloudflare · 권장 연결<br/>Workers → 서비스 인증 → Tunnel"]
    app -->|"HTTPS · 계정 / 관절 JSON / 텍스트 / 경기 기록"| edge

    subgraph site["집·사무실 한 장소 · 유선 LAN · 권장 배치"]
        a["A 운영 서버 · GPU 없이 운영<br/>CPU 6~8코어 / RAM 32GB<br/>Go API + PostgreSQL primary"]
        adisk[("A · NVMe 1TB × 2 미러<br/>DB 실제 파일 / 가용 약 1TB")]
        b["B 백업·복구 서버<br/>CPU 4~6코어 / RAM 16GB<br/>PostgreSQL standby · 예비 API"]
        bdisk[("B · NVMe 1TB + HDD 4TB<br/>복제 DB + pgBackRest 백업 / WAL")]
        ups["UPS · 정격·지속시간 실측 선정<br/>A / B / 공유기 / 모뎀 / 스위치"]
        a --> adisk
        a -->|"LAN · 비동기 DB 복제"| b
        b --> bdisk
        a -.->|"일관된 DB 백업 + WAL"| bdisk
        ups -.-> a
        ups -.-> b
    end

    edge -->|"Tunnel 커넥터 → 내부 API<br/>원점에서 외부로 연결"| a
    bdisk -.->|"암호화한 DB·설정 백업"| offsite[("다른 장소의 백업<br/>소량 R2 또는 외부 보관 디스크")]
    lab["별도 연구용 Mac / GPU PC<br/>허가된 연구 데이터 → 모델 학습·검증"]
    lab -.->|"검증한 모델을 앱 릴리스에 포함"| app
```

- 영상·음성·SNS 편집본은 앱 서버와 서버 백업에 들어가지 않는다. SNS 앱으로의 전송은 사용자가 OS 공유에서 선택한다.
- Cloudflare는 업무 데이터의 영구 저장소로 사용하지 않는 설계다. 개인 응답 캐시·요청 본문 로깅·프록시 디스크 임시 저장을 비활성화하고 실제 동작을 검증해야 한다.
- 학습 장비는 운영 서버와 분리한다. 사용자 영상이 자동으로 연구·학습 장비에 전달되는 경로는 없다.
- 같은 장소의 A/B는 장소 전체 정전·회선 단절을 해결하지 못한다. B는 수동 복구용이며 정상 시 쓰기 서버는 A 하나다.

## 2. 영상 한 건이 처리되고 저장되는 순서

아래는 현재 앱·API 소스에서 확인한 흐름이다. 가운데 통신 경로의 Cloudflare 배치는 권장안이다.

```mermaid
sequenceDiagram
    actor U as 사용자
    participant P as 휴대폰 앱
    participant F as 휴대폰 파일 저장소
    participant E as Cloudflare 입구 · 권장
    participant A as Go API
    participant D as PostgreSQL
    U->>P: 촬영 또는 갤러리 영상 선택
    P->>F: 앱 촬영본 저장 / 갤러리 URI 읽기 권한 유지
    P->>P: 영상 프레임 해독 → 관절 추론
    P->>F: 모션 chunk JSON 저장 → index와 완료 포인터 발행
    P->>P: 로컬 모션으로 3D 아바타 재생
    opt 사용자가 아바타 데이터 동기화
        P->>E: 관절·시간 index JSON / 영상 제외
        E->>A: 인증된 JSON 요청 전달
        A->>D: 사용자 소유권 확인 → index 저장
        loop 각 모션 조각 · 누락 조각 재시도 가능
            P->>E: chunk JSON
            E->>A: 조각 전달
            A->>D: 검증된 관절 JSONB 저장
        end
        P->>E: complete 요청
        E->>A: 완료 검증 요청
        A->>D: 모든 조각 + 유효 관측 확인 → ready=true
        D-->>A: 트랜잭션 완료
        A-->>E: 완료 응답
        E-->>P: 동기화 완료
    end
    opt 사용자가 SNS 클립 생성
        P->>F: cache/share-clips 안에 MP4 생성
        U->>P: MP4 저장 또는 다른 앱으로 공유
        P->>F: 선택한 저장 위치로 복사 / OS 공유 URI 제공
    end
```

**완료의 의미:** 로컬 분석 완료와 서버 동기화 완료는 별개다. index/chunk 저장 성공만으로 전체 동기화가 끝나지 않는다. 서버 `complete` 검증을 통과해야 조회 가능한 모션이 된다. 네트워크 실패 시 완료로 표시하지 않는 재시도 UX는 구축 검증 항목이다.

## 3. 실제로 어디에 저장되는가

`<filesDir>`와 `<cacheDir>`는 Android가 해당 앱에 배정한 전용 경로다. 설치 사용자·패키지에 따라 절대 경로가 달라지므로 고정 `/data/...` 경로를 가정하지 않는다.

```text
사용자 휴대폰
├─ 갤러리 원본
│  └─ content://... URI로 참조 가능 · 조건에 따라 앱 내부 사본 사용
├─ <filesDir>/captures/<capture-id>/
│  ├─ pending.json / source-complete / manifest.json
│  └─ 촬영 영상 또는 필요한 가져오기 사본 · 파일명은 허용 MIME에 따름
├─ <filesDir>/derived-motion/
│  ├─ <capture-id>.motion.json             ← 완료된 세대를 가리키는 포인터
│  ├─ <capture-id>.pending.json            ← 중단 후 재개용 상태, 작업 중 존재
│  └─ runs/<capture-id>-<generation-id>/
│     ├─ index.json                        ← 시간·조각 목록
│     ├─ chunk-00000000.json                ← 프레임별 관절·시간
│     └─ chunk-00000001.json ...
├─ <filesDir>/restored-avatars/             ← 서버에서 복원한 모션 전용
└─ <cacheDir>/share-clips/clip-*.mp4         ← 공유용 임시 편집본
   └─ MP4 저장: 사용자가 선택한 문서 위치로 별도 복사

A 서버 PostgreSQL · 논리적인 저장 구조
├─ avatar_motions.pose_index               ← index JSONB / 소유자 / ready
├─ avatar_motion_chunks.pose_chunk         ← chunk JSONB / 소유자 / 순번
└─ 계정·텍스트 게시글·경기 기록 테이블
```

이 트리는 핵심 파일만 보여준다. 로컬 추적 보조 파일·잠금 파일·임시 파일·이전 형식은 생략했다.
공유 캐시의 24시간 지난 파일 정리는 다음 클립 생성 시 수행하며, OS도 캐시를 지울 수 있다. 장기 보관하려면 사용자가 MP4 저장을 선택해야 한다.
다른 기기에서는 동기화한 아바타 모션을 복원할 수 있지만, 서버에 없는 원본 영상까지 복원되는 것은 아니다.

**서버에는 `영상 업로드 폴더`나 `사용자별 JSON 파일 폴더`가 생기지 않는다.** API가 허용된 JSON을 검증해 PostgreSQL JSONB 행에 저장한다. 물리적으로는 PostgreSQL이 관리하는 데이터 파일과 WAL이 SSD에 기록된다. 이 파일들의 위치·컨테이너 볼륨 마운트명은 아직 정하지 않았다.

## 4. 저장 직후부터 백업·장애 복구까지

| 시점 / 상황 | 처리 | 주의점 |
| --- | --- | --- |
| 정상 쓰기 | A의 DB 트랜잭션 커밋 후 API 성공 응답 | 미러 SSD 두 개는 한 DB의 디스크 고장 대비 |
| 평소 복제 | A의 WAL을 B standby에 비동기 전달·재생 | 응답 시점에 B 반영까지 보장하지 않음 |
| 평소 백업 | pgBackRest로 full/differential + WAL 보관 | 복제본과 독립된 복구 이력을 유지 |
| 장소 외 백업 | DB·필요 설정을 암호화해 다른 장소에 보관 | 영상 제외. 복호화 키도 별도 안전 보관 |
| A 고장 | A 쓰기 차단·격리 → B 승격 → 예비 API·Tunnel 전환 | 운영자 수동 대응. 자동 무중단 구성이 아님 |
| 장소 전체 장애 | 앱 로컬 작업 유지, 서버 동기화 대기 → 회선 복구 또는 외부 사본 복원 | 같은 장소 A/B만으로 온라인 기능 지속 불가 |

복제 지연·실제 백업 나이·복원 시험 결과가 데이터 손실과 복구시간을 결정한다. 이 문서의 도면은 성능·복구시간 시험을 대신하지 않는다.

## 근거 / 환류

**Fact / 2026-11-18:** 코드 확인으로 갤러리 URI 참조와 앱 내부 촬영 파일, 로컬 모션 파일과 서버 JSONB 행, 공유 캐시와 사용자가 저장한 MP4를 구분했다. 이 차이를 도면과 저장 구조로 기록했다. 앱·배포 동작 변경은 없다.

- [촬영·갤러리 저장](../../app/app/src/main/kotlin/com/upphysical/app/capture/CaptureRepository.kt), [촬영 저장소](../../app/core-capture/src/main/kotlin/com/upphysical/capture/CaptureStore.kt)
- [로컬 모션 경로](../../app/app/src/main/kotlin/com/upphysical/app/pose/LocalMotionRepository.kt), [모션 조각·포인터](../../app/app/src/main/kotlin/com/upphysical/app/pose/MotionArtifactStore.kt)
- [SNS 임시 MP4](../../app/app/src/main/kotlin/com/upphysical/app/share/LocalClipExporter.kt), [기기 저장·OS 공유](../../app/app/src/main/kotlin/com/upphysical/app/share/ShareClipDialog.kt)
- [동기화 계약](../../contracts/avatar-sync/README.md), [API](../../cmd/api/motions.go), [DB 저장](../../internal/store/motions.go), [테이블 정의](../../db/migrations/0006_avatar_motions.up.sql)
