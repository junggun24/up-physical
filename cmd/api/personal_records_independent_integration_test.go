package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
)

// No external provider authentication is claimed. newPlayHarness permits only
// isolated matchplay_test, whose synthetic identities never enter device_qa.
type personalHTTPHarness struct{ *playHarness }

func newPersonalHTTPHarness(t *testing.T) *personalHTTPHarness {
	h := &personalHTTPHarness{newPlayHarness(t)}
	s := &server{st: h.st, jwtSecret: "matchplay-local-test-only"}
	(&personalRecordsAPI{repo: h.st, authenticate: s.resolveUserID}).routes(h.mux)
	h.mux.HandleFunc("POST /v1/auth/signup", s.handleSignup)
	h.mux.HandleFunc("POST /v1/auth/login", s.handleLogin)
	t.Cleanup(func() {
		ctx := context.Background()
		// Remove only this test's UUID-scoped descendants before base cleanup.
		for _, q := range []string{
			`DELETE FROM personal_review_holds WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_votes WHERE proposal_id IN(SELECT p.id FROM personal_proposals p JOIN personal_records r ON r.id=p.record_id WHERE r.owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_proposals WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_score_events WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_record_overlays WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_record_hidden WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_record_archives WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_record_guests WHERE record_id IN(SELECT id FROM personal_records WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_records WHERE owner_id=ANY($1::uuid[])`,
			`DELETE FROM personal_claims WHERE guest_id IN(SELECT id FROM personal_guests WHERE owner_id=ANY($1::uuid[]))`,
			`DELETE FROM personal_guests WHERE owner_id=ANY($1::uuid[])`,
			`DELETE FROM personal_legacy_baselines WHERE meeting_id IN(SELECT id FROM play_meetings WHERE host_id=ANY($1::uuid[]))`,
		} {
			if _, err := h.st.Pool.Exec(ctx, q, h.users); err != nil {
				t.Error("cannot clean isolated personal-record fixture")
			}
		}
	})
	return h
}

func (h *personalHTTPHarness) api(user, method, path string, body any, want int) string {
	h.t.Helper()
	var raw []byte
	if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			h.t.Fatal("cannot encode synthetic request")
		}
	}
	r := httptest.NewRequest(method, path, strings.NewReader(string(raw)))
	if user != "" {
		r.Header.Set("Authorization", "Bearer "+h.tokens[user])
	}
	if body != nil {
		r.Header.Set("Content-Type", "application/json")
	}
	w := httptest.NewRecorder()
	h.mux.ServeHTTP(w, r)
	if w.Code != want {
		h.t.Fatalf("%s %s HTTP%d want%d; body deliberately omitted (invite/token safety)", method, path, w.Code, want)
	}
	if w.Header().Get("Cache-Control") != "no-store" {
		h.t.Fatal("missing no-store at private boundary")
	}
	return w.Body.String()
}
func personalDecode[T any](t *testing.T, raw string) T {
	t.Helper()
	var result T
	if json.Unmarshal([]byte(raw), &result) != nil {
		t.Fatal("cannot decode private response; raw body deliberately omitted")
	}
	return result
}
func (h *personalHTTPHarness) signup() string {
	h.t.Helper()
	email := "records-qa-" + uuid.NewString() + "@example.invalid"
	reply := personalDecode[struct {
		Token string `json:"token"`
		ID    string `json:"user_id"`
	}](h.t, h.api("", "POST", "/v1/auth/signup", authReq{Email: email, Password: "synthetic-records-password"}, 200))
	claims, err := auth.Verify(reply.Token, "matchplay-local-test-only")
	if err != nil || claims.Sub != reply.ID {
		h.t.Fatal("real signup handler did not issue its own JWT")
	}
	h.users = append(h.users, reply.ID)
	h.tokens[reply.ID] = reply.Token
	return reply.ID
}
func (h *personalHTTPHarness) guest(owner, alias string) string {
	id := uuid.NewString()
	h.api(owner, "PUT", "/v1/records/guests/"+id+"/profile", map[string]any{"alias": alias}, 200)
	return id
}
func (h *personalHTTPHarness) guests(owner string) []pr.Guest {
	return personalDecode[struct {
		Guests []pr.Guest `json:"guests"`
	}](h.t, h.api(owner, "GET", "/v1/records/guests", nil, 200)).Guests
}
func (h *personalHTTPHarness) guestState(owner, id string) pr.Guest {
	for _, g := range h.guests(owner) {
		if g.ID == id {
			return g
		}
	}
	h.t.Fatal("owned guest missing")
	return pr.Guest{}
}
func (h *personalHTTPHarness) record(user, id string) pr.Record {
	return personalDecode[struct {
		Record pr.Record `json:"record"`
	}](h.t, h.api(user, "GET", "/v1/records/"+id, nil, 200)).Record
}
func (h *personalHTTPHarness) put(owner, id string, in pr.Input) pr.Record {
	return personalDecode[struct {
		Record pr.Record `json:"record"`
	}](h.t, h.api(owner, "PUT", "/v1/records/"+id, in, 200)).Record
}
func personalHTTPInput(owner string, guests ...string) pr.Input {
	mode := "singles"
	people := []pr.Participant{{Team: "a", UserID: owner}}
	if len(guests) == 3 {
		mode = "doubles"
	}
	for i, g := range guests {
		team := "b"
		if mode == "doubles" && i == 0 {
			team = "a"
		}
		people = append(people, pr.Participant{Team: team, GuestID: g})
	}
	return pr.Input{Mode: mode, PlayedAt: time.Date(2026, 11, 10, 3, 0, 0, 0, time.UTC), Region: "seoul", Court: "", Note: "PRIVATE_NOTE_OWNER", Participants: people, Sets: []matchplay.SetScore{{A: 6, B: 2}}}
}
func (h *personalHTTPHarness) invite(owner, guest string) pr.Invite {
	return personalDecode[pr.Invite](h.t, h.api(owner, "POST", "/v1/records/guests/"+guest+"/invite", map[string]any{}, 200))
}
func (h *personalHTTPHarness) claim(user, code string) pr.Claim {
	return personalDecode[struct {
		Claim pr.Claim `json:"claim"`
	}](h.t, h.api(user, "POST", "/v1/records/claims", pr.ClaimInput{Code: code, DisplayName: "[TEST] self-selected"}, 200)).Claim
}
func (h *personalHTTPHarness) approve(owner, guest, claim string) {
	g := h.guestState(owner, guest)
	h.api(owner, "PUT", "/v1/records/guests/"+guest+"/claims/"+claim+"/approve", pr.ClaimApproval{ExpectedRecordCount: g.RecordCount, ExpectedScopeDigest: g.ScopeDigest}, 200)
}
func (h *personalHTTPHarness) propose(user, id string, sets []matchplay.SetScore) pr.Record {
	r := h.record(user, id)
	return personalDecode[struct {
		Record pr.Record `json:"record"`
	}](h.t, h.api(user, "POST", "/v1/records/"+id+"/proposals", pr.ProposalInput{BaseRevision: r.Revision, BaseConfirmedVersion: r.ConfirmedVersion, Sets: sets}, 200)).Record
}
func (h *personalHTTPHarness) vote(user, id, proposal, action string, want int) {
	h.api(user, "PUT", "/v1/records/"+id+"/proposals/"+proposal+"/"+action, map[string]any{}, want)
}
func (h *personalHTTPHarness) concurrentVotes(id, proposal string, users []string) {
	h.t.Helper()
	type result struct {
		code    int
		noStore bool
	}
	results := make(chan result, len(users))
	var wg sync.WaitGroup
	for _, user := range users {
		wg.Add(1)
		go func(u string) {
			defer wg.Done()
			r := httptest.NewRequest("PUT", "/v1/records/"+id+"/proposals/"+proposal+"/confirm", strings.NewReader("{}"))
			r.Header.Set("Authorization", "Bearer "+h.tokens[u])
			r.Header.Set("Content-Type", "application/json")
			w := httptest.NewRecorder()
			h.mux.ServeHTTP(w, r)
			results <- result{w.Code, w.Header().Get("Cache-Control") == "no-store"}
		}(user)
	}
	wg.Wait()
	close(results)
	for r := range results {
		if r.code != 200 || !r.noStore {
			h.t.Errorf("concurrent vote HTTP%d noStore=%v; private body omitted", r.code, r.noStore)
		}
	}
}

func TestPersonalHTTPPostSignupHistoryOwnerApprovalAndNoIdentityMerge(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	owner := h.signup()
	g := h.guest(owner, "PRIVATE_ALIAS_SAME_NAME")
	otherGuest := h.guest(owner, "PRIVATE_ALIAS_SAME_NAME")
	first, second := uuid.NewString(), uuid.NewString()
	in := personalHTTPInput(owner, g)
	h.put(owner, first, in)
	h.put(owner, second, in)
	i := h.invite(owner, g)
	if len(i.Code) != 43 || i.RecordCount != 2 || time.Until(i.ExpiresAt) < 6*24*time.Hour || time.Until(i.ExpiresAt) > 7*24*time.Hour+time.Minute {
		t.Fatal("wrong invite entropy shape, scope or seven-day TTL")
	}
	var storedHash string
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT invite_hash FROM personal_guests WHERE id=$1`, g).Scan(&storedHash); err != nil {
		t.Fatal("cannot inspect isolated invitation hash")
	}
	digest := sha256.Sum256([]byte(i.Code))
	if storedHash != hex.EncodeToString(digest[:]) || storedHash == i.Code {
		t.Fatal("invitation secret was not stored hash-only")
	}
	// The invitation and two historical matches precede this real API signup.
	recipient := h.signup()
	h.api(recipient, "GET", "/v1/records/"+first, nil, 404)
	c := h.claim(recipient, i.Code)
	h.api(recipient, "GET", "/v1/records/"+first, nil, 404)
	h.api(h.users[4], "PUT", "/v1/records/guests/"+g+"/claims/"+c.ID+"/approve", pr.ClaimApproval{}, 404)
	h.api(owner, "PUT", "/v1/records/guests/"+otherGuest+"/claims/"+c.ID+"/approve", pr.ClaimApproval{}, 404)
	h.approve(owner, g, c.ID)
	for _, id := range []string{first, second} {
		raw := h.api(recipient, "GET", "/v1/records/"+id, nil, 200)
		r := personalDecode[struct {
			Record pr.Record `json:"record"`
		}](t, raw).Record
		if r.ID != id || !r.PlayedAt.Equal(in.PlayedAt) || len(r.Sets) != 1 || r.Sets[0] != in.Sets[0] || r.Own || r.OwnerID != "" || r.Note != "" || strings.Contains(raw, "PRIVATE_") {
			t.Fatal("history was rewritten or private owner data leaked")
		}
		for _, p := range r.Participants {
			if p.GuestID != "" || p.Alias != "" || p.UserID != "" && p.UserID != recipient {
				t.Fatal("unshared private participant identity leaked")
			}
		}
	}
	if h.guestState(owner, otherGuest).LinkedUserID != "" {
		t.Fatal("same-name guest was auto-linked")
	}
	r := h.record(owner, first)
	h.api(owner, "POST", "/v1/records/"+first+"/proposals", pr.ProposalInput{BaseRevision: r.Revision, Sets: r.Sets}, 400)
	var events int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_events WHERE record_id=ANY($1::uuid[])`, []string{first, second}).Scan(&events); err != nil || events != 0 {
		t.Fatal("email signup or guest linking automatically scored points")
	}
}

func TestPersonalHTTPInviteReissueExpiryAndScopeCannotBeReplayed(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	owner, recipient := h.users[0], h.users[1]
	g := h.guest(owner, "PRIVATE_ALIAS")
	id := uuid.NewString()
	in := personalHTTPInput(owner, g)
	r := h.put(owner, id, in)
	old := h.invite(owner, g)
	oldClaim := h.claim(recipient, old.Code)
	fresh := h.invite(owner, g)
	if fresh.Code == old.Code {
		t.Fatal("reissue reused the bearer secret")
	}
	h.api(recipient, "POST", "/v1/records/claims", pr.ClaimInput{Code: old.Code}, 404)
	h.api(owner, "PUT", "/v1/records/guests/"+g+"/claims/"+oldClaim.ID+"/approve", pr.ClaimApproval{}, 409)
	c := h.claim(recipient, fresh.Code)
	previous := h.guestState(owner, g)
	in.BaseRevision = r.Revision
	in.Sets = []matchplay.SetScore{{A: 6, B: 3}}
	h.put(owner, id, in)
	h.api(owner, "PUT", "/v1/records/guests/"+g+"/claims/"+c.ID+"/approve", pr.ClaimApproval{ExpectedRecordCount: previous.RecordCount, ExpectedScopeDigest: previous.ScopeDigest}, 409)
	if _, err := h.st.Pool.Exec(context.Background(), `UPDATE personal_guests SET invite_expires_at=now()-interval '1 second' WHERE id=$1 AND owner_id=$2`, g, owner); err != nil {
		t.Fatal("cannot expire isolated fixture")
	}
	latest := h.guestState(owner, g)
	h.api(owner, "PUT", "/v1/records/guests/"+g+"/claims/"+c.ID+"/approve", pr.ClaimApproval{ExpectedRecordCount: latest.RecordCount, ExpectedScopeDigest: latest.ScopeDigest}, 409)
	h.api(recipient, "GET", "/v1/records/"+id, nil, 404)
	if h.record(owner, id).ID != id || h.guestState(owner, g).LinkedUserID != "" {
		t.Fatal("expiry removed history or linked an account")
	}
}

func TestPersonalHTTPRevisionCorrectionAndPrivateOverlayAreIndependent(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	owner, recipient := h.users[0], h.users[1]
	g := h.guest(owner, "PRIVATE_ALIAS")
	id := uuid.NewString()
	in := personalHTTPInput(owner, g)
	h.put(owner, id, in)
	c := h.claim(recipient, h.invite(owner, g).Code)
	h.approve(owner, g, c.ID)
	p1 := h.propose(owner, id, in.Sets).Proposal.ID
	h.vote(owner, id, p1, "confirm", 200)
	in.BaseRevision = h.record(owner, id).Revision
	in.Sets = []matchplay.SetScore{{A: 6, B: 3}}
	h.put(owner, id, in)
	h.vote(recipient, id, p1, "confirm", 409)
	p2 := h.propose(owner, id, in.Sets).Proposal.ID
	h.concurrentVotes(id, p2, []string{owner, recipient, owner, recipient})
	r := h.record(recipient, id)
	h.api(recipient, "PUT", "/v1/records/"+id+"/personal", pr.OverlayInput{Sets: []matchplay.SetScore{{A: 9, B: 9}}, Note: "RECIPIENT_PRIVATE_OVERLAY"}, 200)
	if own := h.record(owner, id); own.PersonalOverlay != nil || own.Confirmed.Delta != 3 {
		t.Fatal("private overlay leaked or changed official score")
	}
	r = h.record(recipient, id)
	if r.PersonalOverlay == nil || r.PersonalOverlay.Note != "RECIPIENT_PRIVATE_OVERLAY" || r.Confirmed.Delta != 3 {
		t.Fatal("participant cannot edit own private score after confirmation")
	}
	correction := h.propose(recipient, id, []matchplay.SetScore{{A: 6, B: 1}}).Proposal.ID
	h.vote(owner, id, correction, "reject", 200)
	if h.record(owner, id).Confirmed.Delta != 3 {
		t.Fatal("rejected correction changed the prior official result")
	}
	correction = h.propose(recipient, id, []matchplay.SetScore{{A: 6, B: 1}}).Proposal.ID
	h.concurrentVotes(id, correction, []string{owner, recipient, owner, recipient})
	var points, matches, rows int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT COALESCE(sum(delta),0)::int,COALESCE(sum(match_delta),0)::int,count(*)::int FROM personal_score_events WHERE record_id=$1 AND user_id=$2`, id, owner).Scan(&points, &matches, &rows); err != nil || points != 5 || matches != 1 || rows != 3 {
		t.Fatal("correction did not reverse/apply exactly once", points, matches, rows)
	}
	if err := h.st.SetCommunityBlock(context.Background(), owner, recipient, true); err != nil {
		t.Fatal(err)
	}
	newID := uuid.NewString()
	in.BaseRevision = 0
	h.put(owner, newID, in) // Owner may still keep a private record after blocking.
	h.api(recipient, "GET", "/v1/records/"+newID, nil, 404)
	newRecord := h.record(owner, newID)
	h.api(owner, "POST", "/v1/records/"+newID+"/proposals", pr.ProposalInput{BaseRevision: newRecord.Revision, Sets: newRecord.Sets}, 404)
	if h.record(recipient, id).Confirmed.Delta != 5 {
		t.Fatal("block removed access to the actual historical confirmed snapshot")
	}
	p := h.propose(recipient, id, []matchplay.SetScore{{A: 6, B: 2}}).Proposal.ID
	h.vote(recipient, id, p, "cancel", 200)
}

func TestPersonalHTTPEmailRecipientCanEditOwnOverlayBeforeOfficialConfirmation(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	owner, recipient := h.users[0], h.signup()
	g := h.guest(owner, "PRIVATE_ALIAS")
	id := uuid.NewString()
	h.put(owner, id, personalHTTPInput(owner, g))
	c := h.claim(recipient, h.invite(owner, g).Code)
	h.approve(owner, g, c.ID)
	h.api(recipient, "PUT", "/v1/records/"+id+"/personal", pr.OverlayInput{Sets: []matchplay.SetScore{{A: 4, B: 4}}, Note: "RECIPIENT_BEFORE_OFFICIAL"}, 200)
	r := h.record(recipient, id)
	if r.ConfirmedVersion != 0 || r.PersonalOverlay == nil || r.PersonalOverlay.Note != "RECIPIENT_BEFORE_OFFICIAL" {
		t.Fatal("approved email recipient could not save private unconfirmed history")
	}
	if ownerView := h.record(owner, id); ownerView.PersonalOverlay != nil || ownerView.Sets[0] != (matchplay.SetScore{A: 6, B: 2}) {
		t.Fatal("recipient overlay changed or leaked into owner view")
	}
}

// A privileged fixture reproduces the migration-time snapshot of a pre-policy
// local-account result. No HTTP caller can write the baseline table or this flag.
func (h *personalHTTPHarness) legacyCutoverFixture(capturedBeforePolicy bool) string {
	h.t.Helper()
	setPlayFixtureIdentity(h.t, h.playHarness, 0, "local:legacy-owner@example.invalid")
	setPlayFixtureIdentity(h.t, h.playHarness, 1, "local:legacy-peer@example.invalid")
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	rid := uuid.NewString()
	ctx := context.Background()
	if _, err := h.st.Pool.Exec(ctx, `INSERT INTO play_results(id,meeting_id,submitted_by,mode,team_a,team_b,sets,delta,status) VALUES($1,$2,$3,'singles',$4::uuid[],$5::uuid[],'[{"a":6,"b":2}]',4,'confirmed')`, rid, id, h.users[0], h.users[:1], h.users[1:2]); err != nil {
		h.t.Fatal("cannot seed isolated historical result")
	}
	for i, user := range h.users[:2] {
		delta := 4
		if i == 1 {
			delta = -4
		}
		if _, err := h.st.Pool.Exec(ctx, `INSERT INTO play_ranking_ledger(result_id,meeting_id,user_id,display_name,region,mode,delta)VALUES($1,$2,$3,'[TEST] pre-policy synthetic','seoul','singles',$4)`, rid, id, user, delta); err != nil {
			h.t.Fatal("cannot seed isolated historical ledger")
		}
	}
	if _, err := h.st.Pool.Exec(ctx, `UPDATE play_meetings SET status='closed' WHERE id=$1`, id); err != nil {
		h.t.Fatal(err)
	}
	if capturedBeforePolicy {
		if _, err := h.st.Pool.Exec(ctx, `INSERT INTO personal_legacy_baselines(meeting_id,result_id,snapshot)
		 SELECT m.id,r.id,jsonb_build_object('mode',m.mode,'played_at',m.starts_at,'region',m.region,'team_a',r.team_a,'team_b',r.team_b,'sets',r.sets,'delta',r.delta)
		 FROM play_results r JOIN play_meetings m ON m.id=r.meeting_id WHERE m.id=$1`, id); err != nil {
			h.t.Fatal("cannot seed isolated migration-cutover snapshot")
		}
	}
	return id
}

func TestPersonalHTTPLegacyGrandfatherCorrectionAndRecordIDCollision(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	meeting := h.legacyCutoverFixture(true)
	attackerGuest := h.guest(h.users[4], "PRIVATE_ATTACKER_ALIAS")
	attackInput := personalHTTPInput(h.users[4], attackerGuest)
	attackInput.Note = "PRIVATE_ATTACKER_NOTE"
	h.put(h.users[4], meeting, attackInput) // Public meeting UUID is already occupied privately.
	decode := func(raw string) pr.Record {
		return personalDecode[struct {
			Record pr.Record `json:"record"`
		}](t, raw).Record
	}
	imported := decode(h.api(h.users[0], "POST", "/v1/records/legacy/"+meeting+"/import", map[string]any{}, 200))
	if imported.ID == meeting || imported.ConfirmedVersion != 1 || imported.Confirmed == nil || imported.Confirmed.Delta != 4 || imported.Note != "" {
		t.Fatal("legacy import reused an attacker ID or rewrote historical snapshot")
	}
	again := decode(h.api(h.users[1], "POST", "/v1/records/legacy/"+meeting+"/import", map[string]any{}, 200))
	if again.ID != imported.ID {
		t.Fatal("same legacy source imported twice")
	}
	h.api(h.users[4], "POST", "/v1/records/legacy/"+meeting+"/import", map[string]any{}, 404)
	h.api(h.users[0], "GET", "/v1/records/"+meeting, nil, 404)
	if h.record(h.users[4], meeting).Note != "PRIVATE_ATTACKER_NOTE" {
		t.Fatal("import overwrote unrelated private record")
	}
	var initialEvents int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM personal_score_events WHERE record_id=$1`, imported.ID).Scan(&initialEvents); err != nil || initialEvents != 0 {
		t.Fatal("import itself credited points")
	}
	if err := h.st.SetCommunityBlock(context.Background(), h.users[0], h.users[1], true); err != nil {
		t.Fatal(err)
	}
	p := h.propose(h.users[1], imported.ID, []matchplay.SetScore{{A: 6, B: 0}}).Proposal.ID
	h.concurrentVotes(imported.ID, p, []string{h.users[0], h.users[1], h.users[0], h.users[1]})
	if h.record(h.users[1], imported.ID).Confirmed.Delta != 6 {
		t.Fatal("local-account grandfather cannot correct original score")
	}
	var newPoints, matchAdjustment int
	if err := h.st.Pool.QueryRow(context.Background(), `SELECT COALESCE(sum(delta),0)::int,COALESCE(sum(match_delta),0)::int FROM personal_score_events WHERE record_id=$1 AND user_id=$2`, imported.ID, h.users[0]).Scan(&newPoints, &matchAdjustment); err != nil || newPoints != 2 || matchAdjustment != 0 {
		t.Fatal("legacy correction double counted original points/match", newPoints, matchAdjustment)
	}
	if count, sum := h.ledger(meeting); count != 2 || sum != 0 {
		t.Fatal("legacy correction mutated original ledger")
	}
}

func TestPersonalHTTPLegacyAfterCutoverCannotManufactureGrandfather(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	meeting := h.legacyCutoverFixture(false)
	// Merely finding a local-account confirmed row/ledger is insufficient: it
	// must have the actual server-captured pre-policy provenance as well.
	h.api(h.users[0], "POST", "/v1/records/legacy/"+meeting+"/import", map[string]any{}, 400)
}

func TestPersonalHTTPRemovedApprovedParticipantRetainsOnlyArchivedSnapshot(t *testing.T) {
	h := newPersonalHTTPHarness(t)
	owner, recipient := h.users[0], h.users[1]
	g := h.guest(owner, "PRIVATE_REMOVED_ALIAS")
	replacement := h.guest(owner, "PRIVATE_REPLACEMENT_ALIAS")
	id, other := uuid.NewString(), uuid.NewString()
	in := personalHTTPInput(owner, g)
	in.Court = "[TEST] old court"
	h.put(owner, id, in)
	h.put(owner, other, in)
	invite := h.invite(owner, g)
	claim := h.claim(recipient, invite.Code)
	h.approve(owner, g, claim.ID)
	old := h.record(owner, id)
	prior := h.propose(owner, id, in.Sets).Proposal.ID
	h.api(recipient, "PUT", "/v1/records/"+id+"/personal", pr.OverlayInput{Sets: []matchplay.SetScore{{A: 4, B: 4}}, Note: "RECIPIENT_ONLY_NOTE"}, 200)
	in.BaseRevision = old.Revision
	in.Participants = personalHTTPInput(owner, replacement).Participants
	in.Sets = []matchplay.SetScore{{A: 6, B: 0}}
	in.Court = "[TEST] replacement court"
	h.put(owner, id, in)
	archived := h.record(recipient, id)
	if !archived.Archived || archived.ID != id || archived.OwnerID != "" || archived.Note != "" || archived.Proposal != nil || archived.Confirmed != nil || archived.Court != "[TEST] old court" || archived.Sets[0] != (matchplay.SetScore{A: 6, B: 2}) || !archived.PlayedAt.Equal(old.PlayedAt) || archived.PersonalOverlay == nil || archived.PersonalOverlay.Note != "RECIPIENT_ONLY_NOTE" {
		t.Fatal("removed recipient lost old history or received current/private state")
	}
	for _, p := range archived.Participants {
		if p.GuestID != "" || p.Alias != "" || (p.UserID != "" && p.UserID != recipient) {
			t.Fatal("archive leaked another participant identity")
		}
	}
	h.api(recipient, "GET", "/v1/records/"+id+"/history", nil, 404)
	h.vote(recipient, id, prior, "confirm", 404)
	h.api(recipient, "POST", "/v1/records/"+id+"/proposals", pr.ProposalInput{BaseRevision: archived.Revision, Sets: archived.Sets}, 404)
	h.api(recipient, "PUT", "/v1/records/"+id+"/personal", pr.OverlayInput{BaseRevision: 1, Sets: []matchplay.SetScore{{A: 3, B: 3}}, Note: "ARCHIVE_MY_NOTE"}, 200)
	if h.record(owner, id).PersonalOverlay != nil || h.record(owner, id).Sets[0].B != 0 {
		t.Fatal("archive overlay changed current owner state")
	}
	page := personalDecode[pr.Page](t, h.api(recipient, "GET", "/v1/records?limit=1", nil, 200))
	seen := map[string]bool{}
	for {
		for _, r := range page.Records {
			if seen[r.ID] {
				t.Fatal("archive/current duplicated list ID")
			}
			seen[r.ID] = true
		}
		if page.NextCursor == "" {
			break
		}
		page = personalDecode[pr.Page](t, h.api(recipient, "GET", "/v1/records?limit=1&cursor="+page.NextCursor, nil, 200))
	}
	if len(seen) != 2 || !seen[id] || !seen[other] {
		t.Fatal("archive pagination lost original received records")
	}
	// Re-add the same approved profile: current projection wins without duplicating ID.
	current := h.record(owner, id)
	in.BaseRevision = current.Revision
	in.Participants = personalHTTPInput(owner, g).Participants
	h.put(owner, id, in)
	if r := h.record(recipient, id); r.Archived || r.Sets[0].B != 0 {
		t.Fatal("stale archive overrode restored current access")
	}
	current = h.record(owner, id)
	in.BaseRevision = current.Revision
	in.Participants = personalHTTPInput(owner, replacement).Participants
	h.put(owner, id, in)
	h.api(recipient, "DELETE", "/v1/records/"+id, nil, 204)
	all := personalDecode[pr.Page](t, h.api(recipient, "GET", "/v1/records", nil, 200))
	if len(all.Records) != 1 || all.Records[0].ID != other {
		t.Fatal("archive hide changed other received records")
	}
	if h.record(owner, id).Hidden {
		t.Fatal("recipient hiding affected owner")
	}
}
