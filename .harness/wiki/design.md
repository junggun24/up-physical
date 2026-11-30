# design — 디자인 원칙 · 핵심 화면 · 핸드오프 규칙

> 태그: **Intent**. 디자인 결정과 이유를 여기 축적한다 (환류 대상).

## 원칙

1. **하나만 고친다** — 결과 화면은 교정 포인트를 우선순위 1개로 압축. 목록 나열 금지.
2. **비동기가 기본** — 업로드→202→폴링 구조. 대기/분석중/실패/빈 상태를 모든 화면에 정의.
3. **야외 사용** — 코트(밝은 햇빛, 한 손, 땀) 환경. 대비·터치 타깃 크게.
4. **계약 정합** — 화면이 표시하는 데이터는 분석 결과 계약(점수·구간·타점·교정)에 존재해야
   한다. 디자인이 계약에 없는 데이터를 요구하면 기획·개발과 계약 변경을 먼저 합의.

## 핵심 화면 (MVP)

| 화면 | 핵심 | 백로그 연결 |
| --- | --- | --- |
| 실시간 촬영 가이드 | 좋은 클립 확보 (프레이밍·거리 안내) | 온디바이스 BlazePose 통합 |
| 분석 대기/진행 | 폴링 상태 UX, 실패 재시도 | — |
| 결과: 고칠 단 하나 | 우선순위 1개 + 근거(구간·타점) | 피드백 우선순위화 |
| 코치 오버레이 비교 | 히어로. 내 스윙 vs 코치 겹쳐보기, 구간 동기화(DTW 정렬 활용) | 코치 나란히 비교 화면 |
| 성장 추적 그래프 | 스트로크별 추세, 재방문 동기 | 성장 추적 그래프 |

## 핸드오프 규칙 (디자인 → 개발)

- 산출물: 화면 플로우 + 상태별 정의(성공/실패/대기/빈) + 컴포넌트 명세 + 카피.
- 완료조건: 개발이 **추가 질문 없이** 구현 가능한가.
- Figma 작업은 Figma MCP로. 파일/프레임 링크를 티켓에 첨부.

## 결정 로그 (Intent — 최신이 위)

- (여기에 "왜 이렇게 디자인했나"를 날짜와 함께 축적한다)

- **Intent · 2026-11-19**: 앱 화면은 화이트 모드가 기본이다. 계정 및 설정의 화면 테마에서
  화이트 모드와 다크 모드를 선택한다. 선택은 기기에 저장하며 두 모드에서 테니스공 라임을 쓴다.

- **Intent · 2026-11-18**: 첫 화면에서 영상으로 3D 만들기와 직접 촬영을 제공한다. 하단 탐색은
  홈·내 영상·경기·커뮤니티로 구성하며 지역 경기와 개인 경기 기록은 경기 탭에 둔다.
  테니스공 라임은 주요 액션과 선택 배경에 쓰고, 그 위에 어두운 글자를 표시한다.
  원본과 아바타를 나란히 배치하고 재생 조작을 가까이 둔다. 대상이 명확하면 기존 자동 분석을 사용한다.

- **Intent · 2026-11-05**: Capture UI separates `영상 추가 / 내 영상 / 설정`. Library starts the
  workflow; video cards prioritize3D then source playback. Session IDs, file/FPS metadata and
  manual export/upload remain available but do not dominate the screen. Required metadata stays
  vertically readable, including imports; no automatic exercise labels are invented. Import is
  default and does not open the camera. Native offwhite/teal light and matched dark themes keep
  touch targets at least48dp; technical server setup is optional and isolated in settings.
