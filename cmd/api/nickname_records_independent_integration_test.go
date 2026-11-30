package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
)

func newApprovalHTTPHarness(t *testing.T) *personalHTTPHarness {
	h := newPersonalHTTPHarness(t)
	(&nicknameRecordsAPI{repo: h.st, authenticate: (&server{st: h.st, jwtSecret: "matchplay-local-test-only"}).resolveUserID}).routes(h.mux)
	t.Cleanup(func() {
		for _, q := range []string{
			`DELETE FROM personal_score_revisions WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_review_holds WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM play_review_holds WHERE meeting_id IN(SELECT id FROM play_meetings WHERE host_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_score_requests WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_link_requests WHERE owner_id=ANY($1::uuid[])`,
			`DELETE FROM user_public_nicknames WHERE user_id=ANY($1::uuid[])`,
		} {
			if _, err := h.st.Pool.Exec(context.Background(), q, h.users); err != nil {
				t.Error("cannot clean isolated v2 fixture descendants")
			}
		}
	})
	return h
}

// These trusted synthetic provider subjects exist only in guarded matchplay_test.
// A nickname, invitation acceptance, or proposal never counts as a score vote.
func linkedApprovalRecord(t *testing.T, mode string) (*personalHTTPHarness, pr.Record) {
	t.Helper()
	h := newApprovalHTTPHarness(t)
	n := 1
	if mode == "doubles" {
		n = 3
	}
	guests := []string{}
	for i := 0; i < n; i++ {
		g := h.guest(h.users[0], "PRIVATE_QA_ALIAS")
		guests = append(guests, g)
	}
	r := h.put(h.users[0], uuid.NewString(), personalHTTPInput(h.users[0], guests...))
	for i, g := range guests {
		invite := h.invite(h.users[0], g)
		c := h.claim(h.users[i+1], invite.Code)
		h.approve(h.users[0], g, c.ID)
	}
	return h, h.record(h.users[0], r.ID)
}

func TestPersonalV2DoublesAnyThreeMayConfirmWithoutAuthorVote(t *testing.T) {
	h, r := linkedApprovalRecord(t, "doubles")
	r = h.propose(h.users[0], r.ID, r.Sets)
	if r.Proposal == nil || len(r.Proposal.Confirmations) != 0 {
		t.Fatal("proposal automatically approved a score")
	}
	pid := r.Proposal.ID
	h.vote(h.users[4], r.ID, pid, "confirm", 404)
	h.vote(h.users[1], r.ID, pid, "confirm", 200)
	h.vote(h.users[2], r.ID, pid, "confirm", 200)
	if h.record(h.users[0], r.ID).ConfirmedVersion != 0 {
		t.Fatal("two of four votes finalized a doubles result")
	}
	h.vote(h.users[3], r.ID, pid, "confirm", 200)
	result := h.record(h.users[0], r.ID)
	if result.ConfirmedVersion != r.Proposal.Version || result.Confirmed == nil {
		t.Fatal("three distinct non-author participants did not finalize new doubles policy")
	}
	var automaticAuthorVote, events int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_votes WHERE proposal_id=$1 AND user_id=$2 AND approved`, pid, h.users[0]).Scan(&automaticAuthorVote); err != nil || automaticAuthorVote != 0 {
		t.Fatal("author was implicitly approved")
	}
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_events WHERE record_id=$1`, r.ID).Scan(&events); err != nil || events != 4 {
		t.Fatal("three votes did not apply exactly one contribution for each of four participants")
	}
	h.vote(h.users[3], r.ID, pid, "confirm", 200)
	var ownPoints, ownMatches int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT sum(delta)::int,sum(match_delta)::int FROM personal_score_events WHERE record_id=$1 AND user_id=$2`, r.ID, h.users[0]).Scan(&ownPoints, &ownMatches); err != nil || ownPoints != 4 || ownMatches != 1 {
		t.Fatal("retry duplicated score or match contribution")
	}
}

func TestPersonalV2SinglesStillRequiresTwoExplicitVotes(t *testing.T) {
	h, r := linkedApprovalRecord(t, "singles")
	r = h.propose(h.users[0], r.ID, []matchplay.SetScore{{A: 6, B: 2}})
	if r.Proposal == nil || len(r.Proposal.Confirmations) != 0 {
		t.Fatal("proposal counted as an approval")
	}
	h.vote(h.users[1], r.ID, r.Proposal.ID, "confirm", 200)
	if h.record(h.users[0], r.ID).ConfirmedVersion != 0 {
		t.Fatal("opponent alone finalized singles")
	}
	h.vote(h.users[0], r.ID, r.Proposal.ID, "confirm", 200)
	if h.record(h.users[0], r.ID).ConfirmedVersion != r.Proposal.Version {
		t.Fatal("both explicit singles votes did not finalize")
	}
}

func TestPersonalV2ExistingPersonalPendingKeepsItsUnanimousPolicySnapshot(t *testing.T) {
	h, r := linkedApprovalRecord(t, "doubles")
	r = h.propose(h.users[0], r.ID, r.Sets)
	// Trusted pre-cutover fixture: the migration's actual preservation roundtrip is
	// checked separately; this HTTP regression checks the retained v1 snapshot.
	if _, err := h.st.Pool.Exec(context.Background(), `UPDATE personal_proposals SET policy_version=1,required_votes=4 WHERE id=$1`, r.Proposal.ID); err != nil {
		t.Fatal("cannot mark isolated pre-cutover fixture")
	}
	for _, user := range h.users[1:4] {
		h.vote(user, r.ID, r.Proposal.ID, "confirm", 200)
	}
	pending := h.record(h.users[0], r.ID)
	if pending.ConfirmedVersion != 0 || pending.Proposal.PolicyVersion != 1 || pending.Proposal.RequiredVotes != 4 || pending.Proposal.ApprovalCount != 3 {
		t.Fatal("existing unanimous policy was retroactively changed")
	}
	h.vote(h.users[0], r.ID, r.Proposal.ID, "confirm", 200)
	if result := h.record(h.users[0], r.ID); result.Confirmed == nil || result.Confirmed.PolicyVersion != 1 || result.Confirmed.RequiredVotes != 4 {
		t.Fatal("fourth explicit vote did not retain v1 metadata")
	}
}

func approvalMeeting(h *personalHTTPHarness) (string, string) {
	h.t.Helper()
	id := h.meeting("doubles")
	for i := 1; i < 4; i++ {
		h.join(id, i)
		h.accept(id, i)
	}
	rid, _ := h.playHarness.propose(id, "doubles", []matchplay.SetScore{{A: 6, B: 2}})
	return id, rid
}
func approvalMeetingResult(h *personalHTTPHarness, id string) matchplay.Result {
	h.t.Helper()
	out := personalDecode[struct {
		Meeting matchplay.Meeting `json:"meeting"`
	}](h.t, h.api(h.users[0], "GET", "/v1/play/meetings/"+id, nil, 200))
	if out.Meeting.Result == nil {
		h.t.Fatal("participant meeting result missing")
	}
	return *out.Meeting.Result
}
func approvalMeetingVote(h *personalHTTPHarness, user, id, rid, action string, want int) {
	h.t.Helper()
	h.api(user, "PUT", "/v1/play/meetings/"+id+"/results/"+rid+"/"+action, nil, want)
}

func TestPersonalV2ExistingPlayPendingKeepsUnanimityButNewPlayUsesAnyThree(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	old, rid := approvalMeeting(h)
	if _, err := h.st.Pool.Exec(context.Background(), `UPDATE play_results SET policy_version=1,required_votes=4 WHERE id=$1`, rid); err != nil {
		t.Fatal("cannot mark isolated old-play cutover fixture")
	}
	for _, user := range h.users[1:4] {
		approvalMeetingVote(h, user, old, rid, "confirm", 200)
	}
	if r := approvalMeetingResult(h, old); r.Status != "pending" || r.PolicyVersion != 1 || r.RequiredVotes != 4 || r.ApprovalCount != 3 {
		t.Fatal("old-play v1 pending was changed to three-vote policy")
	}
	approvalMeetingVote(h, h.users[0], old, rid, "confirm", 200)
	fresh, newrid := approvalMeeting(h)
	for _, user := range h.users[1:4] {
		approvalMeetingVote(h, user, fresh, newrid, "confirm", 200)
	}
	if r := approvalMeetingResult(h, fresh); r.Status != "confirmed" || r.PolicyVersion != 2 || r.RequiredVotes != 3 || r.ApprovalCount != 3 {
		t.Fatal("new old-play result did not use explicit any-three policy")
	}
	if count, sum := h.ledger(fresh); count != 4 || sum != 0 {
		t.Fatal("new play quorum omitted or duplicated participant ledger")
	}
}

func TestPersonalV2LegacyImportPreservesSourceVotePolicyAndActualVotes(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	meeting, rid := approvalMeeting(h)
	for _, user := range h.users[1:4] {
		approvalMeetingVote(h, user, meeting, rid, "confirm", 200)
	}
	imported := personalDecode[struct {
		Record pr.Record `json:"record"`
	}](t, h.api(h.users[0], "POST", "/v1/records/legacy/"+meeting+"/import", map[string]any{}, 200)).Record
	if imported.Confirmed == nil || imported.Confirmed.PolicyVersion != 2 || imported.Confirmed.RequiredVotes != 3 || len(imported.Confirmed.Confirmations) != 3 {
		t.Fatal("legacy import changed source policy or invented approvals")
	}
}

func TestPersonalV2RejectHoldSurvivesNewPersonalVersionAndOtherThree(t *testing.T) {
	h, r := linkedApprovalRecord(t, "doubles")
	r = h.propose(h.users[0], r.ID, r.Sets)
	first := r.Proposal.ID
	h.vote(h.users[3], r.ID, first, "reject", 200)
	r = h.propose(h.users[0], r.ID, r.Sets) // unchanged content/new version cannot clear their veto
	next := r.Proposal.ID
	if !r.Proposal.OnHold {
		t.Fatal("new personal proposal lost participant's unresolved veto")
	}
	for _, user := range h.users[:3] {
		h.vote(user, r.ID, next, "confirm", 409)
	}
	if h.record(h.users[0], r.ID).ConfirmedVersion != 0 {
		t.Fatal("other three bypassed personal reject hold")
	}
	h.vote(h.users[3], r.ID, first, "confirm", 409)
	h.vote(h.users[3], r.ID, next, "confirm", 200) // same participant explicitly confirms the latest version
	h.vote(h.users[1], r.ID, next, "confirm", 200)
	h.vote(h.users[2], r.ID, next, "confirm", 200)
	if final := h.record(h.users[0], r.ID); final.Confirmed == nil || final.Confirmed.ApprovalCount != 3 || final.Confirmed.OnHold {
		t.Fatal("fresh explicit requester confirmation did not resolve only their hold")
	}
}

func TestPersonalV2RejectHoldSurvivesNewPlayResultAndOtherThree(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	meeting, rid := approvalMeeting(h)
	approvalMeetingVote(h, h.users[3], meeting, rid, "reject", 200)
	next, _ := h.playHarness.propose(meeting, "doubles", []matchplay.SetScore{{A: 6, B: 2}})
	if r := approvalMeetingResult(h, meeting); !r.OnHold || r.RequiredVotes != 3 {
		t.Fatal("new legacy result lost persistent participant hold")
	}
	for _, user := range h.users[:3] {
		approvalMeetingVote(h, user, meeting, next, "confirm", 409)
	}
	if count, _ := h.ledger(meeting); count != 0 {
		t.Fatal("old-play resubmit bypassed prior rejection")
	}
	approvalMeetingVote(h, h.users[3], meeting, rid, "confirm", 409)
	approvalMeetingVote(h, h.users[3], meeting, next, "confirm", 200)
	approvalMeetingVote(h, h.users[1], meeting, next, "confirm", 200)
	approvalMeetingVote(h, h.users[2], meeting, next, "confirm", 200)
	if r := approvalMeetingResult(h, meeting); r.Status != "confirmed" || r.OnHold || r.ApprovalCount != 3 {
		t.Fatal("new current-version acceptance did not resolve own play hold")
	}
	if count, sum := h.ledger(meeting); count != 4 || sum != 0 {
		t.Fatal("legacy hold resolution duplicated or omitted ledger")
	}
}

func TestPersonalV2StoreRecipientAloneCanAcceptMinimalPreviewAndRenameDoesNotRetarget(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	ctx := context.Background()
	owner, target, other := h.users[0], h.users[1], h.users[2]
	beforeName := "QATarget" + uuid.NewString()[:8]
	for _, v := range []struct{ user, name string }{{owner, "QAOwner" + uuid.NewString()[:8]}, {target, beforeName}} {
		if _, err := h.st.SetNicknameProfile(ctx, v.user, pr.PublicProfile{Nickname: v.name, Searchable: true}); err != nil {
			t.Fatal("cannot set isolated public profile")
		}
	}
	guest := h.guest(owner, "PRIVATE_ALIAS_PREVIEW")
	id := uuid.NewString()
	h.put(owner, id, personalHTTPInput(owner, guest))
	scope := h.guestState(owner, guest)
	request, err := h.st.CreateRecordLink(ctx, owner, pr.LinkInput{GuestID: guest, TargetUserID: target, ExpectedRecordCount: scope.RecordCount, ExpectedScopeDigest: scope.ScopeDigest})
	if err != nil {
		t.Fatal("cannot create owner-target request")
	}
	preview, err := h.st.RecordLinkPreviews(ctx, target, request.ID, pr.Query{Limit: 10})
	if err != nil || len(preview.Records) != 1 || preview.Records[0].ID != id || preview.Records[0].TargetTeam != "b" || preview.Records[0].Sets[0] != (matchplay.SetScore{A: 6, B: 2}) {
		t.Fatal("target preview lost exact shared score/self team")
	}
	raw, err := json.Marshal(preview)
	if err != nil {
		t.Fatal("cannot inspect minimal preview")
	}
	for _, secret := range []string{guest, owner, "PRIVATE_ALIAS_PREVIEW", "PRIVATE_NOTE_OWNER", "private@example.invalid", "kakao:"} {
		if strings.Contains(string(raw), secret) {
			t.Fatal("minimal preview exposed unshared identity/private data")
		}
	}
	if _, err = h.st.RecordLink(ctx, other, request.ID); err != pr.Missing {
		t.Fatal("unrelated user read incoming request")
	}
	accept := pr.ClaimApproval{ExpectedRecordCount: request.RecordCount, ExpectedScopeDigest: request.ScopeDigest}
	if _, err = h.st.DecideRecordLink(ctx, owner, request.ID, "accept", accept); err != pr.Missing {
		t.Fatal("author unilaterally accepted target identity")
	}
	h.api(target, "GET", "/v1/records/"+id, nil, 404)
	if _, err = h.st.SetNicknameProfile(ctx, target, pr.PublicProfile{Nickname: "QARenamed" + uuid.NewString()[:8], Searchable: true}); err != nil {
		t.Fatal("cannot rename target profile")
	}
	if _, err = h.st.SetNicknameProfile(ctx, other, pr.PublicProfile{Nickname: beforeName, Searchable: true}); err != nil {
		t.Fatal("cannot reuse now-unclaimed nickname")
	}
	latest, err := h.st.RecordLink(ctx, target, request.ID)
	if err != nil || latest.TargetUserID != target || latest.TargetNickname != beforeName || latest.GuestID != "" {
		t.Fatal("nickname change retargeted request or leaked author guest identity")
	}
	accepted, err := h.st.DecideRecordLink(ctx, target, request.ID, "accept", accept)
	if err != nil || accepted.Status != "accepted" {
		t.Fatal("recipient did not accept own stable target request")
	}
	h.api(other, "GET", "/v1/records/"+id, nil, 404)
	if got := h.record(target, id); got.ID != id || got.Note != "" || got.OwnerID != "" {
		t.Fatal("accepted participant history projection changed/leaked")
	}
	var votes, events int
	if err = h.st.Pool.QueryRow(ctx, `SELECT count(*) FROM personal_votes WHERE proposal_id IN(SELECT id FROM personal_proposals WHERE record_id=$1)`, id).Scan(&votes); err != nil {
		t.Fatal("cannot inspect fixture approvals")
	}
	if err = h.st.Pool.QueryRow(ctx, `SELECT count(*) FROM personal_score_events WHERE record_id=$1`, id).Scan(&events); err != nil || votes != 0 || events != 0 {
		t.Fatal("nickname or identity acceptance automatically approved or scored")
	}
}

func TestPersonalV2StoreNicknameOptInNormalizationAndSearchArePrivateAndBounded(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	ctx := context.Background()
	suffix := uuid.NewString()[:8]
	first, err := h.st.SetNicknameProfile(ctx, h.users[0], pr.PublicProfile{Nickname: "ＦＯＯ" + suffix, Searchable: true})
	if err != nil || first.Nickname != "FOO"+suffix {
		t.Fatal("nickname did not use declared normalization")
	}
	if _, err = h.st.SetNicknameProfile(ctx, h.users[1], pr.PublicProfile{Nickname: "foo" + suffix, Searchable: true}); err != pr.Conflict {
		t.Fatal("casefold-equivalent nickname was duplicated")
	}
	hidden := "Hide" + suffix
	if _, err = h.st.SetNicknameProfile(ctx, h.users[2], pr.PublicProfile{Nickname: hidden, Searchable: false}); err != nil {
		t.Fatal("cannot set unlisted nickname")
	}
	out, err := h.st.SearchNicknames(ctx, h.users[1], "foo"+suffix)
	if err != nil || len(out.Members) != 1 || out.Members[0].UserID != h.users[0] {
		t.Fatal("normalized search did not resolve explicit candidate UUID")
	}
	out, err = h.st.SearchNicknames(ctx, h.users[0], "foo"+suffix)
	if err != nil || len(out.Members) != 0 {
		t.Fatal("self was returned as a new connection candidate")
	}
	out, err = h.st.SearchNicknames(ctx, h.users[1], hidden)
	if err != nil || len(out.Members) != 0 {
		t.Fatal("non-opted-in profile was searchable")
	}
	for _, q := range []string{"", "x", "%", "foo space", "foo@example.invalid"} {
		if _, err = h.st.SearchNicknames(ctx, h.users[1], q); err != pr.Invalid {
			t.Fatal("unbounded/invalid public search input was accepted")
		}
	}
	// Trusted extra public profiles exercise the actual SQL cap; no auth/provider
	// verification or production identity bypass is claimed by these fixture rows.
	prefix := "Bound" + suffix
	for i := 0; i < 12; i++ {
		id := uuid.NewString()
		h.users = append(h.users, id)
		name := fmt.Sprintf("%s%02d", prefix, i)
		if _, err = h.st.Pool.Exec(ctx, `INSERT INTO users(id,external_id)VALUES($1,$2)`, id, "local:isolated-public-search:"+id); err != nil {
			t.Fatal("cannot seed isolated search subject")
		}
		if _, err = h.st.SetNicknameProfile(ctx, id, pr.PublicProfile{Nickname: name, Searchable: true}); err != nil {
			t.Fatal("cannot seed explicit public search profile")
		}
	}
	out, err = h.st.SearchNicknames(ctx, h.users[1], prefix)
	if err != nil || !out.Limited || len(out.Members) != 10 {
		t.Fatal("public member search exceeded or hid its candidate cap")
	}
	raw, err := json.Marshal(out)
	if err != nil {
		t.Fatal("cannot inspect public search projection")
	}
	for _, s := range []string{"email", "external_id", "password", "alias", "kakao:", "private@example.invalid"} {
		if strings.Contains(string(raw), s) {
			t.Fatal("public search leaked non-public attributes")
		}
	}
}

func nicknameProfile(h *personalHTTPHarness, user, prefix string) {
	h.t.Helper()
	h.api(user, "PUT", "/v1/profile/nickname", pr.PublicProfile{Nickname: prefix + uuid.NewString()[:8], Searchable: true}, 200)
}
func nicknameLink(h *personalHTTPHarness, owner, guest, target string) pr.LinkRequest {
	h.t.Helper()
	g := h.guestState(owner, guest)
	return personalDecode[struct {
		Request pr.LinkRequest `json:"request"`
	}](h.t, h.api(owner, "POST", "/v1/record-links", pr.LinkInput{GuestID: guest, TargetUserID: target, ExpectedRecordCount: g.RecordCount, ExpectedScopeDigest: g.ScopeDigest}, 200)).Request
}
func nicknameLinkAccept(h *personalHTTPHarness, user string, l pr.LinkRequest) {
	h.t.Helper()
	h.api(user, "PUT", "/v1/record-links/"+l.ID+"/accept", pr.ClaimApproval{ExpectedRecordCount: l.RecordCount, ExpectedScopeDigest: l.ScopeDigest}, 200)
}
func nicknameReview(h *personalHTTPHarness, user string, r pr.Record, link string, sets []matchplay.SetScore) pr.ScoreRequest {
	h.t.Helper()
	version := 0
	if r.Proposal != nil {
		version = r.Proposal.Version
	}
	body := map[string]any{"base_revision": r.Revision, "base_proposal_version": version, "sets": sets, "reason": "[TEST] score differs"}
	path := "/v1/records/" + r.ID + "/score-requests"
	if link != "" {
		path = "/v1/record-links/" + link + "/score-requests"
		body["record_id"] = r.ID
	}
	return personalDecode[struct {
		Request pr.ScoreRequest `json:"score_request"`
	}](h.t, h.api(user, "POST", path, body, 200)).Request
}
func nicknameResolve(h *personalHTTPHarness, user, id, review, decision string) pr.Record {
	h.t.Helper()
	r := h.record(user, id)
	version := 0
	if r.Proposal != nil {
		version = r.Proposal.Version
	}
	return personalDecode[struct {
		Record pr.Record `json:"record"`
	}](h.t, h.api(user, "PUT", "/v1/records/"+id+"/score-requests/"+review+"/resolve", pr.ScoreResolve{BaseRevision: r.Revision, BaseProposalVersion: version, Decision: decision}, 200)).Record
}
func nicknameAttempt(h *personalHTTPHarness, user, method, path string, body any) (int, string) {
	h.t.Helper()
	raw := ""
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			h.t.Fatal("cannot encode fixture request")
		}
		raw = string(b)
	}
	req := httptest.NewRequest(method, path, strings.NewReader(raw))
	req.Header.Set("Authorization", "Bearer "+h.tokens[user])
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	rec := httptest.NewRecorder()
	h.mux.ServeHTTP(rec, req)
	return rec.Code, rec.Body.String()
}

func TestPersonalV2PreidentityReviewCarriesAcrossReissueAndBothAcceptancePaths(t *testing.T) {
	for _, path := range []string{"nickname", "legacy-code"} {
		t.Run(path, func(t *testing.T) {
			h := newApprovalHTTPHarness(t)
			owner, target := h.users[0], h.users[1]
			nicknameProfile(h, owner, "Owner")
			nicknameProfile(h, target, "Target")
			guests := []string{h.guest(owner, "PRIVATE1"), h.guest(owner, "PRIVATE2"), h.guest(owner, "PRIVATE3")}
			r := h.put(owner, uuid.NewString(), personalHTTPInput(owner, guests...))
			for i, g := range guests[1:] {
				code := h.invite(owner, g)
				claim := h.claim(h.users[i+2], code.Code)
				h.approve(owner, g, claim.ID)
			}
			old := nicknameLink(h, owner, guests[0], target)
			review := nicknameReview(h, target, r, old.ID, []matchplay.SetScore{{A: 6, B: 4}})
			authorInbox := personalDecode[struct {
				Requests []pr.ScoreRequest `json:"score_requests"`
			}](t, h.api(owner, "GET", "/v1/records/"+r.ID+"/score-requests", nil, 200))
			if len(authorInbox.Requests) != 1 || authorInbox.Requests[0].ID != review.ID {
				t.Fatal("author cannot discover preidentity review to respond through actual UI/API")
			}
			peerInbox := personalDecode[struct {
				Requests []pr.ScoreRequest `json:"score_requests"`
			}](t, h.api(h.users[2], "GET", "/v1/records/"+r.ID+"/score-requests", nil, 200))
			if len(peerInbox.Requests) != 0 {
				t.Fatal("unshared participant read another recipient's preidentity review")
			}
			h.api(target, "GET", "/v1/records/"+r.ID, nil, 404)
			h.api(target, "GET", "/v1/records/"+r.ID+"/history", nil, 404)
			r = nicknameResolve(h, owner, r.ID, review.ID, "apply")
			h.api(owner, "PUT", "/v1/record-links/"+old.ID+"/cancel", map[string]any{}, 200)
			fresh := nicknameLink(h, owner, guests[0], target)
			if path == "nickname" {
				nicknameLinkAccept(h, target, fresh)
			} else {
				code := h.invite(owner, guests[0])
				claim := h.claim(target, code.Code)
				h.approve(owner, guests[0], claim.ID)
			}
			r = h.propose(owner, r.ID, r.Sets)
			for _, u := range []string{owner, h.users[2], h.users[3]} {
				status, _ := nicknameAttempt(h, u, "PUT", "/v1/records/"+r.ID+"/proposals/"+r.Proposal.ID+"/confirm", map[string]any{})
				if status != 200 && status != 409 {
					t.Fatal("unexpected held-vote response")
				}
			}
			current := h.record(owner, r.ID)
			var events int
			if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_events WHERE record_id=$1`, r.ID).Scan(&events); err != nil {
				t.Fatal("cannot inspect fixture events")
			}
			if current.ConfirmedVersion != 0 || events != 0 {
				t.Fatal("reissue/acceptance path discarded unresolved preidentity review and let other three score")
			}
			mine := h.record(target, r.ID)
			if !mine.MyHoldActive || !current.Proposal.OnHold {
				t.Fatal("unresolved preidentity review did not transfer to participant hold")
			}
			h.api(owner, "PUT", "/v1/records/"+r.ID+"/score-requests/"+review.ID+"/approve", pr.ScoreApprove{BaseRevision: mine.Revision, ProposalVersion: mine.Proposal.Version}, 404)
			h.api(target, "PUT", "/v1/records/"+r.ID+"/score-requests/"+review.ID+"/approve", pr.ScoreApprove{BaseRevision: mine.Revision, ProposalVersion: mine.Proposal.Version}, 200)
			h.vote(owner, r.ID, mine.Proposal.ID, "confirm", 200)
			h.vote(h.users[2], r.ID, mine.Proposal.ID, "confirm", 200)
			if final := h.record(owner, r.ID); final.Confirmed == nil || final.Confirmed.Delta != 2 {
				t.Fatal("requester's explicit latest approval did not permit corrected score")
			}
		})
	}
}

func TestPersonalV2AuthorResponseCancelAndUnchangedResubmitCannotClearScoreHold(t *testing.T) {
	for _, decision := range []string{"apply", "decline"} {
		t.Run(decision, func(t *testing.T) {
			h, r := linkedApprovalRecord(t, "doubles")
			owner, requester := h.users[0], h.users[3]
			r = h.propose(owner, r.ID, r.Sets)
			oldVersion := r.Proposal.Version
			review := nicknameReview(h, requester, r, "", []matchplay.SetScore{{A: 6, B: 4}})
			r = nicknameResolve(h, owner, r.ID, review.ID, decision)
			if r.Proposal == nil || !r.Proposal.OnHold || r.Proposal.ApprovalCount != 0 || r.ConfirmedVersion != 0 {
				t.Fatal("author response silently resolved requester hold or reused votes")
			}
			h.api(requester, "PUT", "/v1/records/"+r.ID+"/score-requests/"+review.ID+"/approve", pr.ScoreApprove{BaseRevision: r.Revision, ProposalVersion: oldVersion}, 409)
			h.vote(owner, r.ID, r.Proposal.ID, "cancel", 200)
			r = h.propose(owner, r.ID, r.Sets)
			for _, u := range h.users[:3] {
				h.vote(u, r.ID, r.Proposal.ID, "confirm", 409)
			}
			if !h.record(requester, r.ID).MyHoldActive || h.record(owner, r.ID).ConfirmedVersion != 0 {
				t.Fatal("cancel/new unchanged version bypassed unresolved score review")
			}
			if decision == "apply" {
				h.api(requester, "PUT", "/v1/records/"+r.ID+"/score-requests/"+review.ID+"/approve", pr.ScoreApprove{BaseRevision: r.Revision, ProposalVersion: r.Proposal.Version}, 200)
				h.vote(owner, r.ID, r.Proposal.ID, "confirm", 200)
				h.vote(h.users[1], r.ID, r.Proposal.ID, "confirm", 200)
			} else {
				withdrawn := personalDecode[struct {
					Record pr.Record `json:"record"`
				}](t, h.api(requester, "DELETE", "/v1/records/"+r.ID+"/review-hold", nil, 200)).Record
				if withdrawn.ConfirmedVersion != 0 || withdrawn.Proposal.ApprovalCount != 0 || withdrawn.MyHoldActive {
					t.Fatal("withdrawal automatically voted or finalized")
				}
				for _, u := range h.users[:3] {
					h.vote(u, r.ID, r.Proposal.ID, "confirm", 200)
				}
			}
			final := h.record(owner, r.ID)
			want := 4
			if decision == "apply" {
				want = 2
			}
			if final.Confirmed == nil || final.Confirmed.Delta != want || final.Confirmed.ApprovalCount != 3 {
				t.Fatal("explicit requester resolution did not permit exactly the latest score")
			}
		})
	}
}

type nicknameRPC struct {
	code int
	raw  string
}

func nicknameFire(h *personalHTTPHarness, user, method, path, body string) nicknameRPC {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+h.tokens[user])
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	h.mux.ServeHTTP(rec, req)
	return nicknameRPC{rec.Code, rec.Body.String()}
}
func awaitNicknameRowWaiters(t *testing.T, h *personalHTTPHarness, pid, want int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		var count int
		err := h.st.Pool.QueryRow(context.Background(), `WITH RECURSIVE blocked(pid,blocker) AS (SELECT pid,unnest(pg_blocking_pids(pid)) FROM pg_stat_activity WHERE datname=current_database() UNION SELECT b.pid,x.pid FROM blocked b CROSS JOIN LATERAL unnest(pg_blocking_pids(b.blocker)) AS x(pid)) SELECT count(DISTINCT pid)::int FROM blocked WHERE blocker=$1`, pid).Scan(&count)
		if err != nil {
			t.Fatal("cannot inspect isolated lock queue")
		}
		if count >= want {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("required actual row-lock waiters were not observed")
}
func TestPersonalV2ThirdApprovalAndScoreRequestSerializeBothCommitOrders(t *testing.T) {
	for _, reviewFirst := range []bool{true, false} {
		name := "approval-first"
		if reviewFirst {
			name = "review-first"
		}
		t.Run(name, func(t *testing.T) {
			h, r := linkedApprovalRecord(t, "doubles")
			r = h.propose(h.users[0], r.ID, r.Sets)
			h.vote(h.users[0], r.ID, r.Proposal.ID, "confirm", 200)
			h.vote(h.users[1], r.ID, r.Proposal.ID, "confirm", 200)
			body, err := json.Marshal(map[string]any{"base_revision": r.Revision, "base_proposal_version": r.Proposal.Version, "sets": []matchplay.SetScore{{A: 6, B: 4}}, "reason": "[TEST] concurrent correction"})
			if err != nil {
				t.Fatal("cannot encode race fixture")
			}
			tx, err := h.st.Pool.Begin(context.Background())
			if err != nil {
				t.Fatal("cannot begin isolated barrier")
			}
			defer tx.Rollback(context.Background())
			var pid int
			if err = tx.QueryRow(context.Background(), `SELECT pg_backend_pid() FROM personal_records WHERE id=$1 FOR UPDATE`, r.ID).Scan(&pid); err != nil {
				t.Fatal("cannot hold fixture record barrier")
			}
			review := make(chan nicknameRPC, 1)
			vote := make(chan nicknameRPC, 1)
			var workers sync.WaitGroup
			t.Cleanup(func() {
				_ = tx.Rollback(context.Background())
				finished := make(chan struct{})
				go func() { workers.Wait(); close(finished) }()
				select {
				case <-finished:
				case <-time.After(5 * time.Second):
					t.Error("race fixture workers did not stop before cleanup")
				}
			})
			startReview := func() {
				workers.Add(1)
				go func() {
					defer workers.Done()
					review <- nicknameFire(h, h.users[3], "POST", "/v1/records/"+r.ID+"/score-requests", string(body))
				}()
			}
			startVote := func() {
				workers.Add(1)
				go func() {
					defer workers.Done()
					vote <- nicknameFire(h, h.users[2], "PUT", "/v1/records/"+r.ID+"/proposals/"+r.Proposal.ID+"/confirm", "{}")
				}()
			}
			if reviewFirst {
				startReview()
			} else {
				startVote()
			}
			awaitNicknameRowWaiters(t, h, pid, 1)
			if reviewFirst {
				startVote()
			} else {
				startReview()
			}
			awaitNicknameRowWaiters(t, h, pid, 2)
			if err = tx.Commit(context.Background()); err != nil {
				t.Fatal("cannot release fixture barrier")
			}
			receive := func(ch <-chan nicknameRPC) nicknameRPC {
				select {
				case x := <-ch:
					return x
				case <-time.After(5 * time.Second):
					t.Fatal("race request did not complete")
					return nicknameRPC{}
				}
			}
			rr, vr := receive(review), receive(vote)
			if rr.code != 200 {
				t.Fatal("same immutable proposal correction was discarded after confirmation-only transition", rr.code)
			}
			got := h.record(h.users[3], r.ID)
			var events int
			if err = h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_events WHERE record_id=$1`, r.ID).Scan(&events); err != nil {
				t.Fatal("cannot inspect race contributions")
			}
			if reviewFirst {
				if vr.code != 409 || got.ConfirmedVersion != 0 || events != 0 {
					t.Fatal("review-first race finalized old votes")
				}
			} else {
				if vr.code != 200 || got.Confirmed == nil || got.Confirmed.Delta != 4 || events != 4 {
					t.Fatal("approval-first race lost or reversed original confirmed result")
				}
			}
			if !got.MyHoldActive {
				t.Fatal("score requester hold vanished in race")
			}
			parsed := personalDecode[struct {
				Request pr.ScoreRequest `json:"score_request"`
			}](t, rr.raw)
			if !parsed.Request.HoldActive || parsed.Request.Status != "open" {
				t.Fatal("post-confirmation correction was not retained as pending review")
			}
		})
	}
}

func TestPersonalV2QueuedPreidentityReviewRechecksAcceptedLinkAfterLocks(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	owner, target := h.users[0], h.users[1]
	nicknameProfile(h, owner, "Owner")
	nicknameProfile(h, target, "Target")
	guest := h.guest(owner, "PRIVATE_REVIEW_RACE")
	r := h.put(owner, uuid.NewString(), personalHTTPInput(owner, guest))
	link := nicknameLink(h, owner, guest, target)
	acceptBody, _ := json.Marshal(pr.ClaimApproval{ExpectedRecordCount: link.RecordCount, ExpectedScopeDigest: link.ScopeDigest})
	reviewBody, _ := json.Marshal(map[string]any{"record_id": r.ID, "base_revision": r.Revision, "base_proposal_version": 0, "sets": []matchplay.SetScore{{A: 6, B: 4}}, "reason": "[TEST] queued preidentity"})
	barrier, err := h.st.Pool.Begin(context.Background())
	if err != nil {
		t.Fatal("cannot start isolated guest barrier")
	}
	var pid int
	if err = barrier.QueryRow(context.Background(), `SELECT pg_backend_pid() FROM personal_guests WHERE id=$1 FOR UPDATE`, guest).Scan(&pid); err != nil {
		t.Fatal("cannot lock fixture guest")
	}
	var workers sync.WaitGroup
	t.Cleanup(func() {
		_ = barrier.Rollback(context.Background())
		finished := make(chan struct{})
		go func() { workers.Wait(); close(finished) }()
		select {
		case <-finished:
		case <-time.After(5 * time.Second):
			t.Error("fixture workers failed to stop")
		}
	})
	accepted := make(chan nicknameRPC, 1)
	reviewed := make(chan nicknameRPC, 1)
	workers.Add(1)
	go func() {
		defer workers.Done()
		accepted <- nicknameFire(h, target, "PUT", "/v1/record-links/"+link.ID+"/accept", string(acceptBody))
	}()
	awaitNicknameRowWaiters(t, h, pid, 1)
	workers.Add(1)
	go func() {
		defer workers.Done()
		reviewed <- nicknameFire(h, target, "POST", "/v1/record-links/"+link.ID+"/score-requests", string(reviewBody))
	}()
	awaitNicknameRowWaiters(t, h, pid, 2)
	if err = barrier.Commit(context.Background()); err != nil {
		t.Fatal("cannot release accepted-link race")
	}
	receive := func(ch <-chan nicknameRPC) nicknameRPC {
		select {
		case x := <-ch:
			return x
		case <-time.After(5 * time.Second):
			t.Fatal("link race request did not complete")
			return nicknameRPC{}
		}
	}
	acceptResult, reviewResult := receive(accepted), receive(reviewed)
	if acceptResult.code != 200 {
		t.Fatal("first queued recipient acceptance did not commit")
	}
	var lateRows int
	if err = h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_requests WHERE link_request_id=$1 AND hold_scope='link' AND status IN('open','responded')`, link.ID).Scan(&lateRows); err != nil {
		t.Fatal("cannot inspect late scoped review")
	}
	if (reviewResult.code != 404 && reviewResult.code != 409) || lateRows != 0 {
		t.Fatalf("queued review accepted after recipient identity transition: HTTP%d, orphan link holds=%d", reviewResult.code, lateRows)
	}
	if h.record(target, r.ID).MyHoldActive {
		t.Fatal("rejected stale request silently created canonical hold")
	}
}

func TestPersonalV2HTTPNicknameAndSearchStrictAuthenticatedBoundary(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	user := h.users[0]
	h.api("", "GET", "/v1/profile/nickname", nil, 401)
	h.api("", "GET", "/v1/members/nickname-search?q=aa", nil, 401)
	h.api("", "GET", "/v1/record-links", nil, 401)
	for _, body := range []string{`{"nickname":"ValidNick","searchable":true,"user_id":"forged"}`, `{"nickname":null,"searchable":true}`, `{"nickname":"aa","nickname":"bb","searchable":true}`, `{"nickname":"aa","searchable":null}`, `{"nickname":"aa"}`, "{\"nickname\":\"A\xff\",\"searchable\":true}"} {
		if got := nicknameFire(h, user, "PUT", "/v1/profile/nickname", body).code; got != 400 {
			t.Fatal("invalid nickname JSON crossed HTTP boundary", got)
		}
	}
	over := `{"nickname":"` + strings.Repeat("A", 17000) + `","searchable":true}`
	if got := nicknameFire(h, user, "PUT", "/v1/profile/nickname", over).code; got != 413 {
		t.Fatal("nickname body was not bounded", got)
	}
	for _, q := range []string{"", "q=", "q=a", "q=aa&q=bb", "q=aa&limit=999", "q=%FF", "q=%25%25", "q=" + strings.Repeat("x", 600)} {
		h.api(user, "GET", "/v1/members/nickname-search?"+q, nil, 400)
	}
	for _, q := range []string{"box=other", "limit=0", "limit=101", "cursor=bad", "limit=1&limit=2", "unknown=x"} {
		h.api(user, "GET", "/v1/record-links?"+q, nil, 400)
	}
	nicknameProfile(h, user, "Http")
	h.api(user, "GET", "/v1/profile/nickname", nil, 200)
}

func TestPersonalV2HTTPRecipientScopeExpiryStalenessAndDecline(t *testing.T) {
	h := newApprovalHTTPHarness(t)
	owner, target, outsider := h.users[0], h.users[1], h.users[2]
	nicknameProfile(h, owner, "Author")
	nicknameProfile(h, target, "Member")
	guest := h.guest(owner, "PRIVATE_NICKNAME_ALIAS")
	sameName := h.guest(owner, "PRIVATE_NICKNAME_ALIAS")
	one, two := uuid.NewString(), uuid.NewString()
	in := personalHTTPInput(owner, guest)
	h.put(owner, one, in)
	h.put(owner, two, in)
	link := nicknameLink(h, owner, guest, target)
	accept := pr.ClaimApproval{ExpectedRecordCount: link.RecordCount, ExpectedScopeDigest: link.ScopeDigest}
	if link.RecordCount != 2 || time.Until(link.ExpiresAt) < 6*24*time.Hour {
		t.Fatal("wrong recipient scope or expiry")
	}
	h.api(owner, "PUT", "/v1/record-links/"+link.ID+"/accept", accept, 404)
	h.api(outsider, "GET", "/v1/record-links/"+link.ID, nil, 404)
	h.api(outsider, "GET", "/v1/record-links/"+link.ID+"/records", nil, 404)
	h.api(outsider, "PUT", "/v1/record-links/"+link.ID+"/accept", accept, 404)
	raw := h.api(target, "GET", "/v1/record-links/"+link.ID+"/records?limit=1", nil, 200)
	page := personalDecode[pr.PreviewPage](t, raw)
	if len(page.Records) != 1 || page.NextCursor == "" {
		t.Fatal("recipient-safe snapshot did not paginate")
	}
	for _, secret := range []string{owner, guest, sameName, "PRIVATE_NICKNAME_ALIAS", "PRIVATE_NOTE_OWNER"} {
		if strings.Contains(raw, secret) {
			t.Fatal("request preview leaked private data")
		}
	}
	h.api(target, "GET", "/v1/records/"+one, nil, 404)
	if _, err := h.st.Pool.Exec(context.Background(), `UPDATE personal_link_requests SET expires_at=now()-interval '1 second' WHERE id=$1`, link.ID); err != nil {
		t.Fatal("cannot expire own isolated request")
	}
	h.api(target, "PUT", "/v1/record-links/"+link.ID+"/accept", accept, 409)
	link = nicknameLink(h, owner, guest, target)
	current := h.record(owner, one)
	in.BaseRevision = current.Revision
	in.Sets = []matchplay.SetScore{{A: 6, B: 3}}
	h.put(owner, one, in)
	h.api(target, "PUT", "/v1/record-links/"+link.ID+"/accept", pr.ClaimApproval{ExpectedRecordCount: link.RecordCount, ExpectedScopeDigest: link.ScopeDigest}, 409)
	stale := personalDecode[struct {
		Request pr.LinkRequest `json:"request"`
	}](t, h.api(target, "GET", "/v1/record-links/"+link.ID, nil, 200)).Request
	if !stale.Stale || stale.GuestID != "" {
		t.Fatal("stale scope or private guest projection was lost")
	}
	fresh := nicknameLink(h, owner, guest, target)
	h.api(target, "PUT", "/v1/record-links/"+fresh.ID+"/decline", map[string]any{}, 200)
	h.api(target, "PUT", "/v1/record-links/"+fresh.ID+"/accept", pr.ClaimApproval{ExpectedRecordCount: fresh.RecordCount, ExpectedScopeDigest: fresh.ScopeDigest}, 409)
	if h.guestState(owner, guest).LinkedUserID != "" || h.guestState(owner, sameName).LinkedUserID != "" {
		t.Fatal("decline or same nickname linked an identity")
	}
}
