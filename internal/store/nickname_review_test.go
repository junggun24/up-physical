package store

import (
	"context"
	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"testing"
)

func TestNicknameScoreReviewInvalidInputNeverTouchesDatabase(t *testing.T) {
	s := &Store{}
	if _, e := s.RequestScoreReview(context.Background(), "", "", "", pr.ScoreInput{Reason: ""}); e == nil {
		t.Fatal("invalid score request reached persistence")
	}
}

func TestNicknameRecipientScoreHoldNeedsOwnLatestApproval(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, true)
	b := personalUser(t, s, true)
	_, e := s.SetNicknameProfile(ctx, a, pr.PublicProfile{Nickname: "작성자" + a[len(a)-6:], Searchable: true})
	if e != nil {
		t.Fatal(e)
	}
	_, e = s.SetNicknameProfile(ctx, b, pr.PublicProfile{Nickname: "동반자" + b[len(b)-6:], Searchable: true})
	if e != nil {
		t.Fatal(e)
	}
	g := mustPersonalGuest(t, s, a)
	id := uuid.NewString()
	r, e := s.PutPersonalRecord(ctx, a, id, personalInput(a, g.ID))
	if e != nil {
		t.Fatal(e)
	}
	gs, e := s.PersonalGuests(ctx, a)
	if e != nil {
		t.Fatal(e)
	}
	link, e := s.CreateRecordLink(ctx, a, pr.LinkInput{GuestID: g.ID, TargetUserID: b, ExpectedRecordCount: 1, ExpectedScopeDigest: gs[0].ScopeDigest})
	if e != nil {
		t.Fatal(e)
	}
	preview, e := s.RecordLinkPreviews(ctx, b, link.ID, pr.Query{Limit: 30})
	if e != nil || len(preview.Records) != 1 || preview.Records[0].TargetTeam != "b" {
		t.Fatal("recipient minimal score preview", e)
	}
	sr, e := s.RequestScoreReview(ctx, b, "", link.ID, pr.ScoreInput{RecordID: id, BaseRevision: r.Revision, Sets: []matchplay.SetScore{{A: 6, B: 4}}, Reason: "점수 수정 요청"})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.PersonalRecord(ctx, b, id); e == nil {
		t.Fatal("preview granted canonical access")
	}
	if _, e = s.DecideRecordLink(ctx, a, link.ID, "accept", pr.ClaimApproval{ExpectedRecordCount: 1, ExpectedScopeDigest: link.ScopeDigest}); e == nil {
		t.Fatal("writer accepted for recipient")
	}
	if _, e = s.DecideRecordLink(ctx, b, link.ID, "accept", pr.ClaimApproval{ExpectedRecordCount: 1, ExpectedScopeDigest: link.ScopeDigest}); e != nil {
		t.Fatal(e)
	}
	r, e = s.ProposePersonalResult(ctx, a, id, pr.ProposalInput{BaseRevision: r.Revision, Sets: r.Sets})
	if e != nil {
		t.Fatal(e)
	}
	if !r.Proposal.OnHold || r.Proposal.ApprovalCount != 0 {
		t.Fatal("preidentity dissent lost after acceptance")
	}
	r, e = s.ResolveScoreReview(ctx, a, id, sr.ID, pr.ScoreResolve{BaseRevision: r.Revision, BaseProposalVersion: r.Proposal.Version, Decision: "apply"})
	if e != nil {
		t.Fatal(e)
	}
	if !r.Proposal.OnHold || r.Proposal.Sets[0].B != 4 {
		t.Fatal("owner resolved recipient hold unilaterally")
	}
	if _, e = s.VotePersonalResult(ctx, a, id, r.Proposal.ID, "confirm"); e == nil {
		t.Fatal("other actor bypassed unresolved hold")
	}
	r, e = s.ApproveScoreReview(ctx, b, id, sr.ID, pr.ScoreApprove{BaseRevision: r.Revision, ProposalVersion: r.Proposal.Version})
	if e != nil {
		t.Fatal(e)
	}
	if r.Proposal.OnHold || r.Proposal.ApprovalCount != 1 || r.ConfirmedVersion != 0 {
		t.Fatal("recipient latest approval not isolated")
	}
	r, e = s.VotePersonalResult(ctx, a, id, r.Proposal.ID, "confirm")
	if e != nil || r.Confirmed == nil || r.Confirmed.Delta != 2 {
		t.Fatal("unanimous singles latest score", e)
	}
}
