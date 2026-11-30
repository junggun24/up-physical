# 개인 경기 기록: 오프라인 소유권·게스트 연결·공식 점수 경계

## Intent / 저장과 공개 범위

`matchrecords/`는 원본 영상/아바타 저장소와 분리된 개인 기록 기능이다.
기기 저장은 가입·네트워크 없이 가능하며 미완료 점수도 허용한다. 서버 전송은 명시 동작이다.
기기 개인 별칭·메모는 canonical 전송에서 제외한다(alias는 generic 게스트, note는 빈값).
참가자가 별도로 수정한 개인 점수·메모 overlay는 해당 계정만 읽는 서버 저장임을 표시한다.
공식 점수와 랭킹은 overlay와 별개이며 단식2명/복식4명 최신 버전 전원 확인으로만 반영한다.

## Fact / 로컬 원자 저장과 계정 경계

- `files/personal-match-records-v1/records-v1.json`만 사용한다. bounded UTF-8/JSON 검증,
  fsync 후 같은 디렉터리 atomic move로 교체한다. 실패/손상 파일을 빈 상태로 덮지 않는다.
  중단된 `.part`는 committed record로 읽지 않는다. 기존 촬영 폴더는 접근하지 않는다.
- owner는 익명 기기 또는 canonical HTTPS origin+user UUID다. 계정 변경 시 목록/별칭/draft를
  즉시 비우고, UI도 VM과 현재 세션이 일치할 때만 렌더한다. 자동 업로드는 없다.
- 익명 기록의 명시 전송은 먼저 target owner를 durable 예약한다. 서버 응답이 유실되거나
  로그아웃해도 익명/B 계정으로 되돌리지 않는다. 동기화 성공은 서버 응답 뒤에만 표시한다.
- 익명 guest UUID를 A/B로 그대로 복사하면 서버 global guest PK가 충돌한다는 반례를 확인했다.
  이관 시 `(target origin,user UUID,source guest UUID)`의 결정적 UUID로 변환한다.
  같은 A로 따로 이관한 경기들은 같은 guest를 공유하고 B는 다른 UUID를 사용한다.
  익명 원본과 기록 ID/날짜/점수는 유지하고, 이미 계정 소유인 기록은 다시 key를 바꾸지 않는다.
- per-record revision CAS는 오래된 편집의 덮어쓰기를 거부한다. 자동 저장 실패 시 화면 draft를
  유지하고 재시도를 제공한다. 구성 변경의 composition dispose에서는 retained editor를 버리지
  않는다. 명시 탐색 종료/계정 변경만 editor 경계를 종료한다.

## Fact / 서버·화면 경계

- 초대 코드는 7일/32byte 랜덤 값이며 앱 영속 저장·로그에 넣지 않는다. 사용자 명시 복사/OS공유만 한다.
  받은 뒤 신규 가입한 사람도 claim→작성자 확인·승인으로 과거/미래 같은 guest 참가분을 이어받는다.
  이름 자동 매칭이나 계정 자동 병합은 하지 않는다. 승인 대상은 record count+scope digest로 묶는다.
- 받은 기록은 타인 별칭·메모·guest ID·비공개 peer ID를 비운 DTO를 검증한다.
  목록은 opaque cursor/30개 페이지와 더보기로 과거 전체에 접근한다.
- 받은 과거 기록에서 제거되면 server `archived` 보관본을 표시하고 현재 proposal/history/투표를
  조회하지 않는다. 보관본의 본인 overlay/숨김만 허용한다.
- 공식 제안의 snapshot 팀·모든 세트·게임 차·버전·전원 확인 상태를 함께 표시한다.
  정정은 현재 공식 점수에서 시작하며 개인 overlay를 초기값으로 사용하지 않는다.
  반려/취소/정정 대기 중 기존 공식 점수·랭킹을 유지한다. 기존 모집 결과는 import 후 같은 경로를 쓴다.
- 점수 picker는 A/B 순서를 바꾸지 않고 실제 자기 팀을 `내 팀/상대 팀`으로 표시한다.
  선택 날짜는 KST 자정→UTC로 보내고 KST 달력 날짜로 되돌려 표시한다.

## Fact / 검증과 한계

로컬 저장 11개·클라이언트 6개·KST 날짜 2개의 신규 회귀가 있다. 최초 미구현 RED,
재발급 claim `revoked` 실제 실패, 익명 guest A/B 충돌 2개 실제 실패를 확인한 뒤 수정했다.
최종 full `--rerun-tasks`는 앱192개·코어81개 총273개, 실패/오류/skip0이며
main/test APK 빌드와 필수 check-app(Kotlin→Go INV)도 통과했다.
`.harness/tmp/personal-records-device-v1/builds/final-v1/`에 XML·247개 입력 SHA·APK를 고정했다.
기존 Account/Kakao/HTTP/TLS 입력은 유지했고 실제 APK의 key/origin/callback/cert를 확인했다.
Go 필수 검사와 실제 PG 검증은 supervisor/별도 역할의 증거이며 Android 역할이 실행했다고 표시하지 않는다.

기기 계측은 `personalRecordsDevice=true`다. private cache의 일회성 입력을 검증 전에 읽고 즉시
삭제하며 원문 credential/code/token을 출력하지 않는다. A는 실제 새 TEST 이메일 가입·오프라인 UI·
재생성·동기화·게스트 승인/과거 기록/개인 overlay를 확인한다. B는 별도 QA DB의 신뢰된 합성
Kakao 자격과 실제 이메일 JWT로 단복식 확인·정정을 검증하며 실제 provider 인증4회로 부르지 않는다.
primary UI와 다른 actor의 실제 HTTP 동작을 구분한다. 기기 실행은 supervisor만 수행한다.
legacy 정정 뒤 metadata는 HTTP로 확인하고 Play의 최종 재진입 표시를 별도로 UI 검증했다고 주장하지 않는다.

## Fact / 실제 기기 A 검증과 테스트 탐색기 수정

v1은 첫 UI 생성 구간에서 멈췄고 파일이 없었다. v2 세분 진단에서는 실제 생성·원자 저장이 통과한 뒤
숫자 메뉴의 6을 찾지 못했다. 실제 팝업은 0~5 일부만 표시했다. supervisor가 관측한 팝업 범위 안을
스와이프하자 3~8이 보여 제품 메뉴 자체는 사용 가능함을 확인했다.
Compose1.9.1은 page-scroll/SHOW_ON_SCREEN을 구현하지만 숨은 숫자가 provider map에서 제외될 수 있다.
따라서 “AX 미지원”으로 단정하지 않는다. 테스트만 실제 own-popup 범위 안의 반 viewport 제스처 후
새로 찾은 정확한 visible/enabled/unique 숫자를 클릭하고 변경 label/VM 점수를 검증하도록 바꿨다.

v3은 숫자 두 개를 통과한 후 위쪽 지역 입력을 찾지 못했다. 공통 AX page-scroll 전략을 실제
own viewport 이동으로 대체했다. node ID와 clipped bounds의 진행 signature는 메모리에서만 비교하고,
진행이 멈추면 방향을 바꾼다. 제스처는 관측한 own viewport 안에서만, 최대10회/각20초이며
잠금·외부 패키지·모호한 target은 실패한다. 실패 진단은 raw text 대신 enum/whitelist bool/count만 쓴다.
제품 main APK는 계속 `9067b1c1…bc69`로 유지했고 v1/v2/v3 실패 로그와 APK를 보존했다.

v4 `device-a-v4.log`의 실제 결과는 `PASS mode=personal-email`, `INSTRUMENTATION_CODE:-1`이다.
신규 TEST 계정2개/reused0, 오프라인 숫자·지역·메모 저장/재열람, pending editor의 실제 Activity재생성,
초대 후 신규 가입→신청→작성자 승인, 과거2경기 ID/KST날짜/점수 보존, 별칭/메모 비공개,
참가자 본인 overlay와 이메일 계정 공식400 거부를 확인했다. 400 직전 지역·완료점수·회원연결을
모두 확인하므로 다른 입력 오류를 자격 거부로 세지 않는다.

B `device-b-v4.log`도 실제 `PASS mode=official-synthetic`, code-1이다. 별도 QA DB의 신뢰된 합성
Kakao 자격4명과 legacy 이메일2명은 실제 이메일/JWT 로그인만 사용했다. 실제 provider OAuth4회가 아니다.
단식2명/복식4명 확인, 정정 중 기존 점수 유지, 전원 동의 뒤 정확한 delta와 경기 수1 유지,
중복 확인 멱등, 개인 overlay와 공식 점수 분리, legacy 실제 Play 진입·import·정정 폼을 확인했다.
다른 참가자 일부의 동의는 실제 HTTP로 수행했고 최종 참가자의 체크박스·동의는 실제 MainActivity UI다.
legacy 정정 뒤 현재 metadata와 최초 result 보존은 HTTP로 검증했다. A/B 모두 동일 main
`9067b1c1…bc69`, v4 test `32cc2bf4…dd52`를 사용했다. 이후 제품/유닛 입력 변경이 없어
호스트273개를 다시 돌리지 않고 최초 XML/입력 SHA 증거를 유지한다.
