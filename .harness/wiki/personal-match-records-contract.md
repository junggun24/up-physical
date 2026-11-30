# 개인 경기기록 API 계약

이 문서는 v1 구현·실측 당시의 API 이력이다. 현재 추가 동작과 점수 동의 정책은 [v2 계약](nickname-record-approval-v2-contract.md)을 따른다. 기존 v1 pending/confirmed의 policy snapshot과 아래 실제 검증 기록을 소급 변경하지 않는다.

Fact v1 / 구현·격리 DB·실기기 A/B v4 검증. [기능·실측 한계](personal-match-records.md). 모든 경로는 기존 Bearer JWT·origin-bound 공통 계정, no-store·strict bounded JSON. 성공200,204(delete-hide), 입력400/415/413, 미인증401, 비소유/무관404, revision/state409. 최대 body16KiB, 목록기본30/최대100·cursor페이지, owner별 records1000/guests200, 초대신청 claimant당 guest별1개 pending. 비밀코드/토큰/raw DB 오류는 로그0.

## DTO / 개인 저장
`RecordInput={base_revision:0,mode:"singles",played_at:"2026-11-18T03:00:00Z",region:"seoul",court:"",note:"",participants:[{team:"a",user_id:"<self UUID>",guest_id:""},{team:"b",user_id:"",guest_id:"<owned guest UUID>"}],sets:[{a:6,b:2}]}`.
모든 필드 필수(선택값은 빈 문자열), note500/court100/alias40자. team a/b, 단식각1·복식각2. 본인 user_id 정확히1회, 나머지는 소유 guest UUID, 중복0. 서버가 guest 연결 계정을 해석하며 임의 타계정 user_id 지정을 거부한다. local-only 기록은 인증 없이 Android 전용 저장소에 보관하고 사용자 명시 동기화 때만 전송한다.
`Record={id,owner_id,revision,mode,played_at,region,court,note,participants,sets,own:boolean,hidden:boolean,confirmed_version:0,proposal:Proposal|null}`. participant는 `{team,user_id,guest_id,alias}`; claimant/비owner에게 alias/note는 빈값이며 다른 사용자 개인 별칭을 노출하지 않는다. 참가자연결 뒤 원래 record ID/date/sets는 바뀌지 않는다.
개인 점수는1~5세트/각 게임0~99, 공식 요청에만 완료세트 규칙을 적용한다. `alias`/`note`는 Android에서 항상 빈값 또는 generic 게스트 값으로 보내도 된다. 같은 owner/UUID/동일 payload의 PUT 재시도는 base_revision이 과거여도 현재기록을 반환한다(내용이 다르면409).
`GET /v1/records?limit=30&cursor=<opaque>`→`{records:[Record],next_cursor:""|opaque}`: 본인 소유 또는 승인 연결로 참가한 기록만. `GET /v1/records/{record}`→`{record:Record}`.
`PUT /v1/records/{record}` RecordInput→`{record:Record}`. 최초 base_revision0, 수정은 현재revision. 서버 revision+1. pending proposal은 superseded·votes효력상실. confirmed 기록 직접 변경409(정정 경로 사용).
`DELETE /v1/records/{record}`→204: 해당 사용자 목록에서만 숨김. 기록/상대권한/랭킹 삭제0. GET 단건·정정 권한은 유지한다.
Record에 `archived:boolean`(기본false), `confirmed:Proposal|null`, `personal_overlay:{revision,sets,note}|null`도 반환한다. overlay는현재viewer의값만반환한다. `PUT /v1/records/{record}/personal` `{base_revision:0,sets:[{a:6,b:4}],note:"개인 메모"}`→`{record:Record}`: 읽기권한있는owner/승인guest참가자의개인보기점수/메모만미확정때도즉시수정한다. 개인세트0..99/1..5,overlayrevision CAS·동일payload재시도멱등. canonical/공식랭킹/다른사람보기불변. UI는overlay→confirmed.sets→record.sets순으로보여주고개인수정표시한다.

## guest / 가입후 연결
`PUT /v1/records/guests/{guest}/profile` `{alias:"동반자"}`→`{guest:Guest}`. `GET /v1/records/guests`→`{guests:[Guest]}`.
`Guest={id,alias,linked_user_id:"",record_count:0,scope_digest:"<SHA256>",claims:[{id,claimant_user_id,claimant_display_name,claimant_kakao_eligible:boolean,status,record_count}]}`. owner에게만 반환, 표시이름은 실명검증 아님. 한 guest UUID를 여러 기록에 재사용한다. linkedguest 재초대/다른계정 rebind409. 원장표시명은 private alias가 아닌 안전한 회원short만 사용한다.
`POST /v1/records/guests/{guest}/invite` `{}`→`{code:"<43char base64url>",expires_at:"...",record_count:2}`.32 random bytes,7일,재발급시이전코드/pendingclaim무효. code는 이 응답1회만 원문 반환한다.
`POST /v1/records/claims` `{code:"...",display_name:"본인이 선택한 표시명"}`→`{claim:{id,status:"pending",record_count:2}}`. display_name0~40자(빈값은회원short). 로그인후 직접 제출, GET/미리보기자동consume0. 자기guest claim400. 같은 claimant/동일payload 재시도 같은claim, 다르면409; 이미다른 claimant pending이면409.
`PUT /v1/records/guests/{guest}/claims/{claim}/approve` `{expected_record_count:2,expected_scope_digest:"<Guest.scope_digest>"}`→`{guest:Guest}`. owner 명시승인·영향기록수와참조ID/revision집합digest 최신일치필수, code consume·guest link·claim approved 원자처리. 그 계정에 과거/미래 guest 참가 기록 노출, 별칭/메모 노출0. 이메일 신규가입 계정도 허용, 공식랭킹자격과 별개다. 승인 전 미래참조도연결되며점수자동동의는아님을안내한다.
`PUT /v1/records/guests/{guest}/claims/{claim}/reject` `{}`→`{guest:Guest}`. owner 거절, 연결0.

## 공식 결과·정정
`Proposal={id,version,base_confirmed_version,status:"pending|confirmed|rejected|superseded|cancelled",sets:[...],delta:4,team_a:[userUUID],team_b:[userUUID],confirmations:[{user_id,approved:boolean}]}`. version은 기록별 증가하고 매 요청 새proposal UUID. proposer 자동찬성0. 현재 설정 앱의 Kakao 계정2/4명+완료세트+region 필수. 연결 자체는 동의0.
Proposal에 `submitted_by`도 반환한다. `GET /v1/records/{record}/history`→`{proposals:[Proposal]}`는 기록권한자만 최근100개 버전을 최신순으로 반환한다. confirmed 항목을 포함하므로 현재 확정 세트와 제안 세트의 차이·반려/취소 이력을 표시할 수 있다. 원래 history는 삭제하지 않는다.
`POST /v1/records/{record}/proposals` `{base_revision:1,base_confirmed_version:0,sets:[{a:6,b:2}]}`→`{record:Record}`. 최초는 owner만 현재기록과 같은 sets, 정정은 확정snapshot 참가자 누구나 같은roster/region의 새sets. pending 중 다른제안409. 첫반영 전 owner 수정은 기존pending무효화.
`PUT /v1/records/{record}/proposals/{proposal}/confirm` `{}`→`{record:Record}`. 실제snapshot참가자만,최신pending/confirmed본인중복멱등. 전원확인후원자확정.
`PUT /v1/records/{record}/proposals/{proposal}/reject` `{}`→`{record:Record}`. snapshot참가자만·확정전반려, 이미찬성했어도가능. 이전확정점수유지.
`PUT /v1/records/{record}/proposals/{proposal}/cancel` `{}`→`{record:Record}`. proposer만확정전취소. 기존랭킹유지.
`POST /v1/records/legacy/{meeting}/import` `{}`→`{record:Record}`. 기존confirmed실제팀참가자만import,server생성UUID+uniquelegacyFK로멱등·원장0변경,위정정API재사용. 클라이언트는 반환record.id를 사용한다.
비owner 개인기록은 private guest_id와 타인 user_id·owner_id도 빈값으로 projection한다. 자기userID와명시공유공식snapshot계정은허용하며 notes/alias는항상빈값이다.
실제 oldledger가 있는 legacy confirmed 기록은 서버 원본 snapshot에서만 grandfather 자격을 도출한다. 원래 참가자는 로컬 이메일 계정이어도 score-only 정정에 참여할 수 있으며 roster/team/region/mode는 변경할 수 없다. 임의 `PUT record`로 이 자격을 만들 수 없고, 새 경기 최초랭킹은 모든경로 Kakao전원필수다.
랭킹은 기존 `GET /v1/play/rankings?region=seoul&mode=singles`에 함께 반영한다. 전세트 gamesA-gamesB합,복식각팀원동일±, 정정전원동의전기존점수유지. 차단은새연결차단/기존참여정정권한보존, 과거점수삭제0.

페이지 limit1~100/default30, cursor는이전next_cursor 그대로보내며빈cursor는생략한다. 더보기를통해받은과거기록전체에접근한다. legacy GETplay Meeting은참가자에게만 source_record_id와 official_correction:{version,sets,delta,pending}을선택반환하여현재공식점수/원본result를구분한다.

승인된guest가미확정기록에서제거되면동일Tx에제거직전공유필드만viewer별archive한다. archived=true는같은recordID/date/score의보관본이며privateguestID/ownerID/alias/note/새proposal/history/vote권한0,자기overlay/숨김만허용한다. 현재참가권이있으면currentview를우선하며목록중복0이다.
