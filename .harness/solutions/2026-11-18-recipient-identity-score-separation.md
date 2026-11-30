# 받은 참가 요청의 본인 연결과 점수 동의를 분리한다

## Fact — 2026-11-18 Android 구현 / host focused

`RecordMemberClient`는 선택 공개 profile/검색/고정 user UUID 요청과 요청 전용 preview를 처리한다.
`RecordMemberViewModel`은 origin+account가 바뀌면 검색 결과·공개 profile·inbox/outgoing·preview를
동시에 지우고 작업 generation/cancellation으로 늦은 응답의 새 계정 반영을 차단한다.
기존 `RecordViewModel`/Atomic 저장소는 개인 기록과 canonical 점수 확인을 맡는다.
새 profile은 로그인을 막는 필수 항목이 아니며 개인 별칭을 공개 닉네임으로 자동 변환하지 않는다.
작성자 guest card는 현재 계정의 private local alias를 해당 기기에서만 조회한다. 다른 기기에는
일반 게스트명+shortID+관련 경기 수로 보이며, 서버에 alias를 보내지 않는다.

`PUT /record-links/{id}/accept`는 target 본인만 수행하고 이 호출 뒤 점수 vote를 보내지 않는다.
받은 사람은 고정 snapshot의 KST 날짜/본인 팀/모든 세트를 먼저 보고 신원 수락·거절·수정 요청을
고른다. 점수 수정 요청은 identity 이전에도 해당 request 범위에서만 보내며 일반 기록 권한을
얻지 않는다. accepted 뒤 수정 요청은 canonical record ownhold로 이어진다.

## Intent — quorum과 보류

새 복식은 ANY3/4, 단식은2/2다. 작성자는 필수도 자동표도 아니다. 이전 v1 pending은
4명 전원 기준을 유지한다. 앱은 `policy_version/required_votes/approval_count/on_hold`를
받아 표시하고 확정 여부는 서버 status로만 표시한다.

수정 요청 중이면 '점수 수정 요청 중 · 랭킹 반영 보류'를 표시한다. 작성자의 apply/decline는
응답·새 버전일 뿐 hold를 지우지 않는다. 요청자 본인이 최신 팀·점수를 확인하면 자기 hold를
해결하면서 한 표만 보낸다. 직접 철회는 점수표도 자동 확정도 만들지 않는다. 새 버전은
예전 표를 재사용하지 않는다. archive는 자기 요청 조회/철회만 가능하고 새 공식 동의는 막는다.

## 발견한 경계 회귀

서버 `can_approve_own_hold=mine`만으로 표시하면 직전 proposal이 superseded인 상태에서도
최신 확인 버튼을 열고 반드시409가 된다. 실제 transport 회귀를 먼저 실패시켰고,
서버는 pending 또는 공식 제안이 없는 개인 기록일 때만 true를 반환하도록 owner가 수정했다.
클라이언트도 superseded 버전을 최신 확인으로 전송하지 않는다. 시험 로그는
`.harness/tmp/nickname-record-approval-v2/android-stalehold-{red,green}.log`다.

## Verification / 한계

새 순수 정책5+profile/request client6+review transport6 =17개 fail/error/skip0.
기존 RecordClient6/PlayClient4를 포함한 관련 focused 검사와 실제 AndroidTest Kotlin compile도
통과했다. 전체 fresh/requiredcheck-app/APK/기기 실행 결과는 최종 receipt로 따로 기록한다.

신규 기기 fixture `nicknameRecordsDevice=true`는18445 단독 QA DB만 허용한다. 두 email회원은
과거 guest경기 생성 뒤 실제 가입하고, publicprofile/search/inbox/점수 화면은 실제 Activity를
조작한다. 다른 actor는 실제 API로 협업한다. 네 trusted synthetic Kakao정책 계정은 별도DB의
자격검사용이며 실제 provider OAuth4명 수행으로 보고하지 않는다. 기존 v4 테스트의 고정
A/B 기록은 재실행하거나 초기화하지 않는다. 원래 캡처·미디어 선택/업로드도 하지 않는다.


최종 host fresh는 app209+core81=290/fail-error-skip0,52초/87tasks 및 required
check-app까지 통과했다. 255입력SHA불변과 기존 account/SDK/TLS/build14입력·signer·
packaged callback/origin/CA 검증은 `builds/final-v1/receipt.json`에 고정했다.
이 증거는 실제 기기 성공을 대신하지 않는다.

## 실제 폰 실패와 test-only 회귀 (2026-11-18)

- v1 실제 실행은 과거 경기2개 생성·전송 후 recipient signup까지 도달했으나
  profile opt-in에서 `IllegalStateException`/`CHECK_SNAPSHOT_ACK`로 실패했다.
- 진단 전 lastMatches0/Targets0은 기본값이었으므로 '후보 없음'의 증거로 쓰지 않는다.
- 별도 v2 profile-only 실제 진단은 label1/candidates5, 모두 sameLabelY=false,
  deltaY=-1129/-1129/-994/-994/-859를 관측했다. Compose의 의미 없는 Row가
  접근성 트리에서 접혀 label.parent의 형제에 멀리 위 탭들도 포함된 것이 원인이다.
- v3는 fresh ownTree 중 정확한 정적 label(입력 필드 값 제외)과 own semantic container의
  bounded ancestor 관계+같은 Y행을 가진 checkable/visible/enabled/clickable만 찾는다.
  없으면 기존 bounded scroll, 두 개 이상이면 FAIL이다. 클릭 후 새 트리에서 같은 연관관계의
  유일 항목이 checked=true인지를 다시 확인한다. 첫 후보 강제 선택이나 ambiguous 허용은 없다.
- production 소스·unit 입력은 불변이다. v3 testAPK만 새로 고정하고 기존 main5fc/290 검사를
  재사용한다. 실제 재실행 결과 전까지 성공으로 보고하지 않는다.
- 기존 C의 두 경기와 두 계정은 삭제하지 않았다. root의 timestamp proof가 두 경기 생성이
  recipient signup보다 앞섰음을 고정한다. strict resume는 private input의 exact2 IDs/guestID를
  로컬 저장소와 서버의 owner/origin/KST날짜/6:2·6:4/guest/count와 대조하고 새 기록을 만들지 않는다.
  계정은 실제409 뒤 로그인 검증으로 재사용하며, 이번 실행의 created/reused와 v1 가입을 분리한다.

v3 실제 재실행에서는 profile 체크박스의 unique/fresh checked=true 양성 대조와 두 profile
저장이 통과했다. 이어 writer의 RadioButton은 unique/clickAccepted=true였으나 fresh checked
사후조건에서2초 timeout으로 실패했다. 이는 클릭 전달 성공만으로 실제 선택 성공을 주장할 수
없음을 보여준다. `phone-v3-resume.log`를 보존하고 별도 v4 radio-only 진단으로 분리했다.
Compose1.9.1 bytecode는 Selected를 Tab만isSelected, 그외 RadioButton은isChecked로 매핑한다.
따라서 isSelected OR로 통과시키지 않는다. v4는 실제 profile/guest/search 읽기와 Radio 한 번
클릭만 수행하고, original/fresh node.refresh() cache bypass·checked/visible/상대Y를 별도 관측한다.
이 기록 시점에는 v4 실제 결과와 근본 원인은 아직 확정되지 않았다.

v4 실제 진단은 original.refresh=true/checked=true/own·visible·sameY=true, fresh radioVisible1/
radioChecked1/선택요약존재true를 관측했다. 따라서 실제 선택은 성공했고, 새 요약·체크 항목이
삽입돼 배치가 바뀐 후 label행 재검색이0이 되는 테스트 사후조건 문제가 원인으로 확정됐다.
물리 터치 양성 대조나 isSelected 대체는 필요하지 않아 수행하지 않았다.
v5는 초기 static label/같은행 유일성을 그대로 요구하되 클릭한 동일 semanticID를 refresh해
same class/own active window/visible/enabled/clickable/checkable/checked를 확인한다. 원래ID가
폐기된 경우에만 fresh 연관관계 유일 후보로 대체하며, 임의 첫 후보로 통과시키지 않는다.
main5fc/production/unit 입력은 계속 불변이고 testAPK만 다시 고정했다. 최종 실제 결과는 별도다.

v5 동일노드 방식도 실제FAIL했다. 추가 사후조건 중 clickable을 로그에서 빠뜨린 진단 누락이
있었다. root/QA 독립 확인과 Compose1.9.1 bytecode1336~1439는 Selected RadioButton/Tab을
정상적으로 setClickable(false)로 바꾼다는 근거를 제공했다. v6는 초기 클릭가능성은 유지하고,
사후에는 exact RadioButton+checked=true일 때만 플랫폼의 non-clickable 상태를 허용한다.
동일ID·cache bypass·own active window·sameclass·enabled·visible·checkable·checked는 그대로
필수이며 checkbox의 clickable 기준도 유지한다. 모든 conjunct를 safe boolean/public windowID로
기록해 다음 실패를 일부 상태만으로 추측하지 않게 했다. v6 실제 양성 전 성공 주장은 하지 않는다.

## 제품의 받은 목록 캐시 회귀 — v8

v7 실제 데이터는 accepted link/원래 두 기록6:3·6:4/approved score request/hold0/
proposal·events0였다. 즉 첫 detail 열기와 ownhold 승인도 성공했다. 초기 open busy 가설은
이 보존 상태로 반증됐다. 마지막 `shared(second.id)`는 identity 수락 전 비어 있던
`RecordViewModel.remote`를 기다리다 실패했다. 이미 shared tab이 선택돼 있으면
LaunchedEffect가 다시 실행되지 않고 detail/approve도 목록을 갱신하지 않은 것이 제품 원인이다.

`RecordClient.detailState`는 detail/history/reviews와 fresh list firstpage+nextCursor를
모두 읽어 성공한 뒤 VM에 반영한다. 그 결과 권한 변경 후 상세에서 돌아와도 과거 빈 목록이
남지 않는다. 진행 중 쓰기를 취소하는 navigation queue는 도입하지 않았다.
회귀3개는 empty→권한획득→detail 후 두 과거 ID/nextCursor, archive history 미조회,
refresh503일 때 fake current page 미반환을 확인한다. RED→GREEN과 fresh app212+core81=293,
fail/error/skip0·28초87tasks·requiredcheck-app PASS를 v8 artifact에 보존했다.

`linked-reviewed` 단계는 v7의 완료된 가입/연결/점수 확인을 재수행하지 않는다. 기존 두 계정의
password 로그인만 수행하며 가입 API는 호출하지 않는다. private input의 exact2 IDs/guest/accepted
request와 실제 canonical6:3·6:4/KST일자/currentscope·snapshot/approvedownreview/noholds/
공식0/privacy를 대조한 뒤 actual acceptedrequest→첫 detail→목록 복귀→둘째 detail UI만 수행한다.
이후 fresh synthetic 공식3case로 이어진다. v1의 가입 순서와 v7 실제 완료 행위는 별도 역사 증거이며
현재 run의 신규 행위로 보고하지 않는다. 실제 v8 기기 결과는 root의 로그가 최종 권위다.
