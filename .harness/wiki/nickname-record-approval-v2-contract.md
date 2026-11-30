# 닉네임 경기 연결·점수 검토 API v2

Intent /2026-11-18, QA CONDITIONAL 조건 반영. 기존 Bearer/origin-bound 세션·no-store·strict UTF8/duplicate/null/unknown JSON·body16KiB·generic error를 유지한다. 오류400/401/404/409/413/415, owner/target 무관 정보404. user/provider email·private alias·note·토큰/코드 원문 로그0.

## 공개 닉네임 / 검색
`GET /v1/profile/nickname`→`{profile:{nickname:"",searchable:false}}`.
`PUT /v1/profile/nickname` `{nickname:"테니스친구",searchable:true}`→동일profile. 선택 설정이며 빈 nickname+false는 해제다.2~20 Unicode letters/digits와 `_`·`-`만, NFKC+casefold 중복 거부409. 표시용정규화 nickname과 검색키는 분리한다.
`GET /v1/members/nickname-search?q=테니스`→`{members:[{user_id,nickname}],limited:false}`. 로그인 필요·정규화 prefix2~20·최대10·searchable 사용자만·본인 제외. nickname과 UUID만 반환한다. 가입 직후/나중 profile 설정이며 signup/auth SDK 계약은 바꾸지 않는다.

## 작성자가 보내는 연결 요청
`POST /v1/record-links` `{guest_id,target_user_id,expected_record_count,expected_scope_digest}`→`{request:LinkRequest}`. 작성자 자기 nickname 필수, guest owner만. target은 현재검색동의계정, 자기계정/이미linkedguest409. UUID로 대상을 고정한다. 같은 pending/동일scope·target 재시도 멱등, 다른 새요청은 이전 pending/코드claim을 revoke한다.
`GET /v1/record-links?box=incoming|outgoing&limit=30&cursor=...`→`{requests:[LinkRequest],next_cursor:""}`. 본인 target/author만, 최대100/page.
`GET /v1/record-links/{request}`→`{request:LinkRequest}`.
`LinkRequest={id,guest_id:"<author only>",target_user_id,author_nickname,target_nickname,status:"pending|accepted|declined|revoked|expired",record_count,scope_digest,expires_at,stale:boolean,changes_requested:boolean}`. 이름은 요청 당시 공개 label이며 변경돼도 target UUID는 그대로다.
`GET /v1/record-links/{request}/records?limit=30&cursor=...`→`{records:[PreviewRecord],next_cursor:""}`. author/target만 고정 snapshot을 페이지 조회한다.
`PreviewRecord={id,revision,mode,played_at,region,court,sets:[{a,b}],target_team:"a|b",base_proposal_version:0}`. peer UUID·guest UUID·alias·owner note는 없다. 실제 본인팀/모든 세트를 확인한다.
`PUT /v1/record-links/{request}/accept` `{expected_record_count,expected_scope_digest}`→`{request:LinkRequest}`. **target만**, expiry/current scope/revision/block/guest미연결 검증 후 단일Tx link. 과거·미래 profile참조 자료를 읽되 점수 자동동의0. 같은 accepted/동일payload retry만 멱등.
`PUT /v1/record-links/{request}/decline` `{}`→`{request:LinkRequest}` target만. `PUT /v1/record-links/{request}/cancel` `{}` author만. 모두 자료/원장 삭제0.
기존 `/v1/records/claims`는 본인이 코드로 먼저 신청한 경우만 owner 승인 가능하다. 새 author-request를 owner 승인으로 처리할 수 없고, 한 방식이 링크되면 다른 pending 방식은 무효다. 다른 owner/여러guest가 같은 계정에 연결될 수 있으나 공식 roster 중복 사용자는 거부한다.

## 실제 점수의 수정 요청
`POST /v1/records/{record}/score-requests` `{base_revision,base_proposal_version,sets:[{a,b}],reason:"점수가 달라요"}`→`{score_request:ScoreRequest}`. active 참가자만(archive0), 원 작성자에게 요청한다. reason1~300자·개인세트1~5/각0~99, 공식 재확인에는 완료세트 규칙 적용.
`POST /v1/record-links/{request}/score-requests` `{record_id,base_revision,base_proposal_version,sets,reason}`→동일. identity 수락 전 target은 이 전용 snapshot 범위에서만 요청할 수 있고 일반 record/history/vote 권한은 얻지 않는다.
`GET /v1/records/{record}/score-requests`→`{score_requests:[ScoreRequest]}`. author는해당기록전체, requester는본인것만 최근100. 무관한 사람404. target preaccept는 `GET /v1/record-links/{request}/score-requests`에서 자기 요청만 읽는다.
`ScoreRequest={id,record_id,requester_nickname,own:boolean,status:"open|responded|approved|withdrawn",base_revision,base_proposal_version,sets,reason,created_at,resolved_revision:0,resolved_proposal_version:0}`. 보관 snapshot/요청은 불변이며 상태·작성자응답정보만 변경한다. open/responded는hold_active=true다.
`PUT /v1/records/{record}/score-requests/{score_request}/resolve` `{base_revision,base_proposal_version,decision:"apply|decline"}`→`{record:Record}`. **original record.owner_id만**. apply는제안점수/decline은현재점수로새버전·작성자응답만생성하며 status=responded, **hold는해제하지않는다**. 이전표재사용0. 미연결개인기록은canonical revision+불변score이력, official snapshot이있으면v2새proposal을만든다.
`PUT /v1/records/{record}/score-requests/{score_request}/approve` `{base_revision,proposal_version}`→`{record:Record}`: **requester만** 현재실참가자/최신점수버전을명시확인해자기hold해제·공식proposal이있으면명시1표를함께기록한다. private-only proposal_version0은개인수정확인만하며공식표0이다. archived참가자는이행동404.
`DELETE /v1/records/{record}/review-hold` 빈본문→`{record:Record}`: 본인의open score/reject hold만명시취소, **점수표0/자동확정0**. archived사용자도자기hold취소만가능하며새명단/제안은반환하지않는다.
`PUT /v1/record-links/{request}/score-requests/{score_request}/withdraw` `{}`→`{score_request:ScoreRequest}`: target본인만preidentity request범위수정요청취소. identity decline도본인request범위hold를명시종료한다.
ScoreRequest에 `hold_active:boolean`, Record에 `my_hold_active:boolean,can_approve_own_hold:boolean`을추가한다. owner응답/새proposal/cancel/재제출/참가자제거는record+requester hold를지우지못한다. 제거된archive사용자는자기요청조회/withdraw만,미래proposal/history/roster/공식표권한0이다.
수정된 identity preview는자동수락/자동재전송0. 예전요청stale이면작성자가최신scope로재요청한다. 동일guest/target의미해결preidentity수정요청은identityaccept후해당현재기록의본인hold로이어지며자동점수동의0이다. 자료ID/date는유지한다.

## 점수 동의 / 정책 snapshot
personal `Proposal`과 기존play `Result`에 `policy_version:1|2,required_votes:int,approval_count:int,on_hold:boolean`을 추가한다. Record에는 `score_requests_pending:int,my_hold_active:boolean,can_approve_own_hold:boolean`을 추가한다. 기존DTO 필드/endpoint는 유지한다.
기존 pending v1은단식2/복식4를유지한다.0010 이후 새v2는단식2/복식3이며 작성자도명시표1명일뿐 필수/자동0이다. 네명모두 연결/Kakao자격은 여전히필수이며3표확정때4명모두±점수를받는다. identityaccept·제안작성은점수표가아니다.
확정 전 한 명이라도 반려/수정요청을 먼저 커밋하면 확정 보류다. 기존 pending을그대로승인해넘길수없고새버전에서재확인한다. 마지막필요표가먼저확정됐다면후속정정요청동안기존점수를유지한다. 같은 record/meeting 잠금으로경합을직렬화한다.
개인/oldplay의명시reject도record/meeting+requester hold를남긴다. hold생성때기존pending을종료하여이전표는재사용하지않는다. oldplay새result에도hold가유지되며본인최신confirm만자기hold해제+명시1표, `DELETE /v1/play/meetings/{meeting}/review-hold`는자기hold취소만/자동표0이다. 다른사람의hold가남으면정족수여도원장0이다. confirmed legacy정정은개인기록import·score-request/새proposal로같은정책을사용하며원래ledger/이력은덮어쓰지않는다.

작성자도연결요청전본인nickname등록필수다(개인기록은여전히익명가능). 공식팀label은현재generic회원short fallback을유지하며privatealias를사용하지않는다.

확정경합에서요청기반immutableproposal이같고record revision의유일한변화가그proposal확정+1이면후속정정요청으로받는다. canonical/roster/새proposal변경이있으면stale409다.
