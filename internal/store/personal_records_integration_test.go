package store

import (
	"context"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"os"
	"strings"
	"sync"
	"testing"
	"time"
)

func personalTestStore(t *testing.T) *Store {
	t.Helper()
	dsn := os.Getenv("PERSONAL_RECORDS_TEST_DSN")
	if dsn == "" {
		t.Skip("PERSONAL_RECORDS_TEST_DSN absent; actual PG not run")
	}
	config, parseErr := pgxpool.ParseConfig(dsn)
	if parseErr != nil || !strings.HasPrefix(config.ConnConfig.Host, "/private/tmp/up-physical-456-pg.") || (config.ConnConfig.Database != "personal_records_test" && config.ConnConfig.Database != "nickname_owner_validation_test") {
		t.Fatal("exact approved personal fixture database required")
	}

	s, e := New(context.Background(), dsn)
	if e != nil {
		t.Fatal(e)
	}
	s.OfficialKakaoAppID = 1655676
	t.Cleanup(s.Close)
	return s
}
func personalInput(user, g string) pr.Input {
	return pr.Input{Mode: "singles", PlayedAt: time.Now().UTC(), Region: "seoul", Note: "owner-only-note", Participants: []pr.Participant{{Team: "a", UserID: user}, {Team: "b", GuestID: g}}, Sets: []matchplay.SetScore{{A: 6, B: 2}}}
}
func mustPersonalGuest(t *testing.T, s *Store, owner string) pr.Guest {
	t.Helper()
	g, e := s.PutPersonalGuest(context.Background(), owner, uuid.NewString(), "private-alias")
	if e != nil {
		t.Fatal(e)
	}
	return g
}
func personalUser(t *testing.T, s *Store, kakao bool) string {
	t.Helper()
	ctx := context.Background()
	var id string
	var e error
	if kakao {
		id, e = s.FindOrCreateKakaoUser(ctx, 1655676, time.Now().UnixNano())
	} else {
		id, e = s.CreateLocalUser(ctx, uuid.NewString()+"@example.invalid", "synthetic-hash")
	}
	if e != nil {
		t.Fatal(e)
	}
	return id
}
func TestPersonalGuestSignupHistoryPrivacyAndConcurrentClaim(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	owner := personalUser(t, s, false)
	other := personalUser(t, s, false)
	g := mustPersonalGuest(t, s, owner)
	first := uuid.NewString()
	in := personalInput(owner, g.ID)
	r, e := s.PutPersonalRecord(ctx, owner, first, in)
	if e != nil {
		t.Fatal(e)
	}
	second := uuid.NewString()
	if _, e = s.PutPersonalRecord(ctx, owner, second, in); e != nil {
		t.Fatal(e)
	}
	invite, e := s.CreatePersonalInvite(ctx, owner, g.ID)
	if e != nil {
		t.Fatal(e)
	}
	// Account signup happens after both personal matches and the invitation existed.
	claimant := personalUser(t, s, false)
	if _, e = s.PersonalRecord(ctx, claimant, first); e == nil {
		t.Fatal("pre-approval record leak")
	}
	var wg sync.WaitGroup
	results := make(chan pr.Claim, 8)
	errs := make(chan error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c, e := s.RequestPersonalClaim(ctx, claimant, pr.ClaimInput{Code: invite.Code, DisplayName: "self-selected"})
			results <- c
			errs <- e
		}()
	}
	wg.Wait()
	close(results)
	close(errs)
	for e := range errs {
		if e != nil {
			t.Fatal(e)
		}
	}
	cid := ""
	for c := range results {
		if cid == "" {
			cid = c.ID
		}
		if cid != c.ID {
			t.Fatal("duplicate pending claim")
		}
	}
	gs, e := s.PersonalGuests(ctx, owner)
	if e != nil || len(gs) != 1 {
		t.Fatal("guest scope")
	}
	snapshot := gs[0]
	in.BaseRevision = r.Revision
	in.Sets = []matchplay.SetScore{{A: 6, B: 3}}
	if _, e = s.PutPersonalRecord(ctx, owner, first, in); e != nil {
		t.Fatal(e)
	}
	if _, e = s.DecidePersonalClaim(ctx, owner, g.ID, cid, pr.ClaimApproval{ExpectedRecordCount: 2, ExpectedScopeDigest: snapshot.ScopeDigest}, true); e == nil {
		t.Fatal("same-count modified scope approved")
	}
	gs, e = s.PersonalGuests(ctx, owner)
	if e != nil {
		t.Fatal(e)
	}
	snapshot = gs[0]
	if _, e = s.DecidePersonalClaim(ctx, owner, g.ID, cid, pr.ClaimApproval{ExpectedRecordCount: 2, ExpectedScopeDigest: snapshot.ScopeDigest}, true); e != nil {
		t.Fatal(e)
	}
	records, e := s.ListPersonalRecords(ctx, claimant)
	if e != nil || len(records) != 2 {
		t.Fatal("past records not preserved", e, len(records))
	}
	page, e := s.ListPersonalRecordsPage(ctx, claimant, pr.Query{Limit: 1})
	if e != nil || len(page.Records) != 1 || page.NextCursor == "" {
		t.Fatal("first historical page", e)
	}
	bt, bi, e := matchplay.DecodeCursor(page.NextCursor)
	if e != nil {
		t.Fatal(e)
	}
	next, e := s.ListPersonalRecordsPage(ctx, claimant, pr.Query{Limit: 1, BeforeTime: bt, BeforeID: bi})
	if e != nil || len(next.Records) != 1 || next.Records[0].ID == page.Records[0].ID || next.NextCursor != "" {
		t.Fatal("historical pagination lost or duplicated record", e)
	}
	for _, record := range records {
		if record.Note != "" || record.OwnerID != "" {
			t.Fatal("owner private data exposed")
		}
		for _, p := range record.Participants {
			if p.GuestID != "" || p.Alias != "" {
				t.Fatal("private guest reference exposed")
			}
		}
	}
	received, e := s.PutPersonalOverlay(ctx, claimant, first, pr.OverlayInput{Sets: []matchplay.SetScore{{A: 2, B: 1}}, Note: "my received private note"})
	if e != nil || received.PersonalOverlay == nil {
		t.Fatal("approved local claimant cannot edit private view before official ranking", e)
	}
	authorView, e := s.PersonalRecord(ctx, owner, first)
	if e != nil || authorView.PersonalOverlay != nil {
		t.Fatal("claimant private overlay leaked to author", e)
	}
	if _, e = s.PersonalRecord(ctx, other, first); e == nil {
		t.Fatal("third party record leak")
	}
	if _, e = s.CreatePersonalInvite(ctx, owner, g.ID); e == nil {
		t.Fatal("linked guest rebind invite")
	}
	if _, e = s.ProposePersonalResult(ctx, owner, first, pr.ProposalInput{BaseRevision: 2, Sets: []matchplay.SetScore{{A: 6, B: 3}}}); e == nil {
		t.Fatal("local-only accounts ranked")
	}
}
func TestPersonalOfficialCorrectionVotesOverlayAndLedgerExactlyOnce(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, true)
	b := personalUser(t, s, true)
	g := mustPersonalGuest(t, s, a)
	id := uuid.NewString()
	in := personalInput(a, g.ID)
	r, e := s.PutPersonalRecord(ctx, a, id, in)
	if e != nil {
		t.Fatal(e)
	}
	invite, e := s.CreatePersonalInvite(ctx, a, g.ID)
	if e != nil {
		t.Fatal(e)
	}
	c, e := s.RequestPersonalClaim(ctx, b, pr.ClaimInput{Code: invite.Code})
	if e != nil {
		t.Fatal(e)
	}
	gs, e := s.PersonalGuests(ctx, a)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.DecidePersonalClaim(ctx, a, g.ID, c.ID, pr.ClaimApproval{ExpectedRecordCount: 1, ExpectedScopeDigest: gs[0].ScopeDigest}, true); e != nil {
		t.Fatal(e)
	}
	r, e = s.ProposePersonalResult(ctx, a, id, pr.ProposalInput{BaseRevision: r.Revision, Sets: in.Sets})
	if e != nil {
		t.Fatal(e)
	}
	stale := r.Proposal.ID
	in.BaseRevision = r.Revision
	in.Sets = []matchplay.SetScore{{A: 6, B: 4}}
	r, e = s.PutPersonalRecord(ctx, a, id, in)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.VotePersonalResult(ctx, b, id, stale, "confirm"); e == nil {
		t.Fatal("stale proposal reused")
	}
	r, e = s.ProposePersonalResult(ctx, a, id, pr.ProposalInput{BaseRevision: r.Revision, Sets: in.Sets})
	if e != nil {
		t.Fatal(e)
	}
	pid := r.Proposal.ID
	if _, e = s.VotePersonalResult(ctx, a, id, pid, "confirm"); e != nil {
		t.Fatal(e)
	}
	r, e = s.VotePersonalResult(ctx, b, id, pid, "confirm")
	if e != nil || r.ConfirmedVersion == 0 {
		t.Fatal("official confirmation", e)
	}
	rankings, e := s.PlayRankings(ctx, a, "seoul", "singles")
	if e != nil {
		t.Fatal(e)
	}
	found := false
	for _, row := range rankings {
		if row.UserID == a {
			found = true
			if row.Points != 2 || row.Matches != 1 {
				t.Fatal("initial combined rank", row.Points, row.Matches)
			}
		}
	}
	if !found {
		t.Fatal("personal match absent from common ranking")
	}
	officialVersion := r.ConfirmedVersion
	r, e = s.PutPersonalOverlay(ctx, b, id, pr.OverlayInput{Sets: []matchplay.SetScore{{A: 1, B: 0}}, Note: "my-private-note"})
	if e != nil || r.PersonalOverlay == nil {
		t.Fatal("personal immediate correction", e)
	}
	ownerView, e := s.PersonalRecord(ctx, a, id)
	if e != nil || ownerView.PersonalOverlay != nil {
		t.Fatal("other viewer overlay leaked")
	}
	r, e = s.ProposePersonalResult(ctx, b, id, pr.ProposalInput{BaseRevision: r.Revision, BaseConfirmedVersion: officialVersion, Sets: []matchplay.SetScore{{A: 6, B: 2}}})
	if e != nil {
		t.Fatal(e)
	}
	correction := r.Proposal.ID
	if _, e = s.VotePersonalResult(ctx, a, id, correction, "confirm"); e != nil {
		t.Fatal(e)
	}
	var wg sync.WaitGroup
	errs := make(chan error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() { defer wg.Done(); _, e := s.VotePersonalResult(ctx, b, id, correction, "confirm"); errs <- e }()
	}
	wg.Wait()
	close(errs)
	for e := range errs {
		if e != nil {
			t.Fatal(e)
		}
	}
	var events, points, matches int
	e = s.Pool.QueryRow(ctx, `SELECT count(*),COALESCE(sum(delta),0),COALESCE(sum(match_delta),0) FROM personal_score_events WHERE record_id=$1 AND user_id=$2`, id, a).Scan(&events, &points, &matches)
	if e != nil || events != 3 || points != 4 || matches != 1 {
		t.Fatal("correction duplicate or wrong ledger", events, points, matches, e)
	}
	rankings, e = s.PlayRankings(ctx, a, "seoul", "singles")
	if e != nil {
		t.Fatal(e)
	}
	for _, row := range rankings {
		if row.UserID == a && (row.Points != 4 || row.Matches != 1) {
			t.Fatal("corrected combined rank", row.Points, row.Matches)
		}
	}
	if _, e = s.HidePersonalRecord(ctx, b, id); e != nil {
		t.Fatal(e)
	}
	history, e := s.PersonalHistory(ctx, b, id)
	if e != nil || len(history) != 3 {
		t.Fatal("history lost", e, len(history))
	}
}

func TestPersonalLegacyServerProvenanceImportAndCorrection(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, false)
	b := personalUser(t, s, false)
	meeting, result := uuid.NewString(), uuid.NewString()
	// Explicit synthetic policy-cutover fixture: these statements represent data
	// that existed before 0009. The public APIs cannot write grandfather baselines.
	_, e := s.Pool.Exec(ctx, `INSERT INTO play_meetings(id,host_id,region,mode,title,court,starts_at,status) VALUES($1,$2,'seoul','singles','synthetic pre-policy','synthetic',now()-interval '1 day','closed')`, meeting, a)
	if e != nil {
		t.Fatal(e)
	}
	for _, u := range []string{a, b} {
		if _, e = s.Pool.Exec(ctx, `INSERT INTO play_members(meeting_id,user_id,display_name,state,accepted_at) VALUES($1,$2,'synthetic','accepted',now())`, meeting, u); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = s.Pool.Exec(ctx, `INSERT INTO play_results(id,meeting_id,submitted_by,mode,team_a,team_b,sets,delta,status) VALUES($1,$2,$3,'singles',ARRAY[$3::uuid],ARRAY[$4::uuid],'[{"a":6,"b":2}]',4,'confirmed')`, result, meeting, a, b); e != nil {
		t.Fatal(e)
	}
	for i, u := range []string{a, b} {
		d := 4
		if i == 1 {
			d = -4
		}
		if _, e = s.Pool.Exec(ctx, `INSERT INTO play_ranking_ledger(result_id,meeting_id,user_id,display_name,region,mode,delta) VALUES($1,$2,$3,'synthetic','seoul','singles',$4)`, result, meeting, u, d); e != nil {
			t.Fatal(e)
		}
	}
	if _, e = s.Pool.Exec(ctx, `INSERT INTO personal_legacy_baselines(meeting_id,result_id,snapshot) SELECT m.id,r.id,jsonb_build_object('mode',m.mode,'played_at',m.starts_at,'region',m.region,'team_a',r.team_a,'team_b',r.team_b,'sets',r.sets,'delta',r.delta) FROM play_meetings m JOIN play_results r ON r.meeting_id=m.id WHERE m.id=$1`, meeting); e != nil {
		t.Fatal(e)
	}
	for _, u := range []string{a, b} {
		if _, e = s.Pool.Exec(ctx, `INSERT INTO play_confirmations(result_id,user_id,approved) VALUES($1,$2,true)`, result, u); e != nil {
			t.Fatal(e)
		}
	}
	original := uuid.NewString()
	if _, e = s.PutPersonalGuest(ctx, a, original, "same namespace guest"); e != nil {
		t.Fatal(e)
	}
	if _, e = s.PutPersonalRecord(ctx, a, meeting, personalInput(a, original)); e != nil {
		t.Fatal(e)
	}
	imported, e := s.ImportLegacyPersonalRecord(ctx, b, meeting)
	if e != nil {
		t.Fatal("server import", e)
	}
	if imported.ID == meeting || imported.ConfirmedVersion != 1 || imported.Confirmed == nil || imported.Confirmed.Delta != 4 || len(imported.Confirmed.Confirmations) != 2 {
		t.Fatal("legacy collision or snapshot")
	}
	r, e := s.ProposePersonalResult(ctx, b, imported.ID, pr.ProposalInput{BaseRevision: imported.Revision, BaseConfirmedVersion: 1, Sets: []matchplay.SetScore{{A: 6, B: 4}}})
	if e != nil {
		t.Fatal("grandfather score-only correction", e)
	}
	for _, u := range []string{a, b} {
		r, e = s.VotePersonalResult(ctx, u, imported.ID, r.Proposal.ID, "confirm")
		if e != nil {
			t.Fatal(e)
		}
	}
	viewed, e := s.PlayMeeting(ctx, a, meeting)
	if e != nil || viewed.Result == nil || viewed.Result.Delta != 4 || viewed.OfficialCorrection == nil || viewed.OfficialCorrection.Delta != 2 || viewed.SourceRecordID != imported.ID {
		t.Fatal("current vs original legacy projection", e)
	}
	rankings, e := s.PlayRankings(ctx, a, "seoul", "singles")
	if e != nil {
		t.Fatal(e)
	}
	found := false
	for _, row := range rankings {
		if row.UserID == a {
			found = true
			if row.Points != 2 || row.Matches != 1 {
				t.Fatal("legacy correction changed match count or old points", row.Points, row.Matches)
			}
		}
	}
	if !found {
		t.Fatal("legacy rank lost")
	}
	var rawDelta int
	if e = s.Pool.QueryRow(ctx, `SELECT delta FROM play_ranking_ledger WHERE meeting_id=$1 AND user_id=$2`, meeting, a).Scan(&rawDelta); e != nil || rawDelta != 4 {
		t.Fatal("original legacy ledger mutated", e)
	}
}

func TestPersonalRemovedApprovedGuestRetainsSanitizedHistoryAndPrivateView(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, false)
	b := personalUser(t, s, false)
	g := mustPersonalGuest(t, s, a)
	id := uuid.NewString()
	in := personalInput(a, g.ID)
	originalDate := in.PlayedAt
	r, e := s.PutPersonalRecord(ctx, a, id, in)
	if e != nil {
		t.Fatal(e)
	}
	invite, e := s.CreatePersonalInvite(ctx, a, g.ID)
	if e != nil {
		t.Fatal(e)
	}
	c, e := s.RequestPersonalClaim(ctx, b, pr.ClaimInput{Code: invite.Code})
	if e != nil {
		t.Fatal(e)
	}
	gs, e := s.PersonalGuests(ctx, a)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.DecidePersonalClaim(ctx, a, g.ID, c.ID, pr.ClaimApproval{ExpectedRecordCount: 1, ExpectedScopeDigest: gs[0].ScopeDigest}, true); e != nil {
		t.Fatal(e)
	}
	newGuest := mustPersonalGuest(t, s, a)
	in.BaseRevision = r.Revision
	in.Participants[1].GuestID = newGuest.ID
	in.Sets = []matchplay.SetScore{{A: 6, B: 4}}
	in.PlayedAt = originalDate.Add(time.Hour)
	if _, e = s.PutPersonalRecord(ctx, a, id, in); e != nil {
		t.Fatal("owner cannot correct mistaken teammate", e)
	}
	received, e := s.PersonalRecord(ctx, b, id)
	if e != nil || !received.Archived || received.ID != id || !received.PlayedAt.Equal(originalDate) || received.Sets[0].B != 2 {
		t.Fatal("removed guest history lost/changed", e)
	}
	if received.OwnerID != "" || received.Note != "" || received.Proposal != nil || received.Confirmed != nil {
		t.Fatal("archive leaked private/current data")
	}
	for _, p := range received.Participants {
		if p.GuestID != "" || p.Alias != "" || (p.UserID != "" && p.UserID != b) {
			t.Fatal("archive participant privacy")
		}
	}
	list, e := s.ListPersonalRecords(ctx, b)
	if e != nil || len(list) != 1 || list[0].ID != id {
		t.Fatal("archive missing/duplicated in received list", e, len(list))
	}
	if _, e = s.PersonalHistory(ctx, b, id); e == nil {
		t.Fatal("removed participant can read new history")
	}
	if _, e = s.PutPersonalOverlay(ctx, b, id, pr.OverlayInput{Sets: []matchplay.SetScore{{A: 1, B: 0}}, Note: "archive only private note"}); e != nil {
		t.Fatal("archive owner cannot keep private note", e)
	}
	privateView, e := s.PersonalRecord(ctx, b, id)
	if e != nil || privateView.PersonalOverlay == nil || privateView.PersonalOverlay.Note != "archive only private note" {
		t.Fatal("archived private overlay not returned", e)
	}
	current, e := s.PersonalRecord(ctx, a, id)
	if e != nil || current.PersonalOverlay != nil || current.Sets[0].B != 4 {
		t.Fatal("archive edit changed author's current record", e)
	}
}

func TestPersonalOwnerEditLockDoesNotBlockUnrelatedClaimantForeignKey(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, false)
	b := personalUser(t, s, false)
	g := mustPersonalGuest(t, s, b)
	invite, e := s.CreatePersonalInvite(ctx, b, g.ID)
	if e != nil {
		t.Fatal(e)
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		t.Fatal(e)
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, a); e != nil {
		t.Fatal(e)
	}
	deadline, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if _, e = s.RequestPersonalClaim(deadline, a, pr.ClaimInput{Code: invite.Code}); e != nil {
		t.Fatal("unrelated owner edit blocks claimant identity FK", e)
	}
}

func TestPersonalReceivedHistoryBeyondHundredIsFullyPageable(t *testing.T) {
	s := personalTestStore(t)
	ctx := context.Background()
	a := personalUser(t, s, false)
	b := personalUser(t, s, false)
	g := mustPersonalGuest(t, s, a)
	invite, e := s.CreatePersonalInvite(ctx, a, g.ID)
	if e != nil {
		t.Fatal(e)
	}
	c, e := s.RequestPersonalClaim(ctx, b, pr.ClaimInput{Code: invite.Code})
	if e != nil {
		t.Fatal(e)
	}
	gs, e := s.PersonalGuests(ctx, a)
	if e != nil {
		t.Fatal(e)
	}
	if _, e = s.DecidePersonalClaim(ctx, a, g.ID, c.ID, pr.ClaimApproval{ExpectedRecordCount: 0, ExpectedScopeDigest: gs[0].ScopeDigest}, true); e != nil {
		t.Fatal(e)
	}
	for i := 0; i < 105; i++ {
		if _, e = s.PutPersonalRecord(ctx, a, uuid.NewString(), personalInput(a, g.ID)); e != nil {
			t.Fatal(e)
		}
	}
	q := pr.Query{Limit: 30}
	seen := map[string]bool{}
	pages := 0
	for {
		p, e := s.ListPersonalRecordsPage(ctx, b, q)
		if e != nil {
			t.Fatal(e)
		}
		pages++
		for _, r := range p.Records {
			if seen[r.ID] {
				t.Fatal("duplicate received historical record")
			}
			seen[r.ID] = true
		}
		if p.NextCursor == "" {
			break
		}
		q.BeforeTime, q.BeforeID, e = matchplay.DecodeCursor(p.NextCursor)
		if e != nil {
			t.Fatal(e)
		}
		if pages > 10 {
			t.Fatal("pagination did not terminate")
		}
	}
	if len(seen) != 105 || pages != 4 {
		t.Fatal("received historical records beyond100 inaccessible", len(seen), pages)
	}
}
