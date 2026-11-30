package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"reflect"
)

func personalRoster(ctx context.Context, db playReader, r pr.Record) ([]string, []string, error) {
	a, b := []string{}, []string{}
	for _, p := range r.Participants {
		id := p.UserID
		if p.GuestID != "" {
			var linked *string
			if e := db.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2`, p.GuestID, r.OwnerID).Scan(&linked); e != nil {
				return nil, nil, e
			}
			if linked == nil {
				return nil, nil, pr.Ineligible
			}
			id = *linked
		}
		if p.Team == "a" {
			a = append(a, id)
		} else {
			b = append(b, id)
		}
	}
	return a, b, nil
}
func personalBlockRoster(ctx context.Context, db playReader, users []string) error {
	for i, a := range users {
		for _, b := range users[i+1:] {
			blocked, e := playBlocked(ctx, db, a, b)
			if e != nil {
				return e
			}
			if blocked {
				return pr.Missing
			}
		}
	}
	return nil
}
func (s *Store) ProposePersonalResult(ctx context.Context, viewer, id string, in pr.ProposalInput) (pr.Record, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	r, e := personalLoad(ctx, tx, viewer, id, false)
	if e != nil {
		return r, e
	}
	if e = personalOwnerLock(ctx, tx, r.OwnerID); e != nil {
		return r, e
	}
	r, e = personalLoad(ctx, tx, viewer, id, true)
	if e != nil {
		return r, e
	}
	if in.BaseRevision != r.Revision || in.BaseConfirmedVersion != r.ConfirmedVersion {
		return r, pr.Conflict
	}
	var pending bool
	if e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM personal_proposals WHERE record_id=$1 AND status='pending')`, id).Scan(&pending); e != nil {
		return r, e
	}
	if pending {
		return r, pr.Conflict
	}
	body := r.Input
	var a, b []string
	if r.ConfirmedVersion == 0 {
		if !r.Own {
			return pr.Record{}, pr.Missing
		}
		if !reflect.DeepEqual(body.Sets, in.Sets) {
			return r, pr.Invalid
		}
		a, b, e = personalRoster(ctx, tx, r)
		if e != nil {
			return r, e
		}
	} else {
		var pid string
		if e = tx.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 AND version=$2 AND status='confirmed'`, id, r.ConfirmedVersion).Scan(&pid); e != nil {
			return r, e
		}
		old, e := personalProposal(ctx, tx, pid)
		if e != nil {
			return r, e
		}
		if !old.Has(viewer) {
			return pr.Record{}, pr.Missing
		}
		a, b = old.TeamA, old.TeamB
		body.Mode = old.Mode
		body.PlayedAt = old.PlayedAt
		body.Region = old.Region
	}
	body.Sets = in.Sets
	snapshot, e := pr.OfficialSnapshot(body, a, b)
	if e != nil {
		return r, e
	}
	if !r.Grandfather {
		if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, snapshot.Users()); e != nil {
			return r, e
		}
	}
	if r.ConfirmedVersion == 0 {
		if e = personalBlockRoster(ctx, tx, snapshot.Users()); e != nil {
			return r, e
		}
	}
	var version int
	if e = tx.QueryRow(ctx, `SELECT COALESCE(max(version),0)+1 FROM personal_proposals WHERE record_id=$1`, id).Scan(&version); e != nil {
		return r, e
	}
	raw, _ := json.Marshal(snapshot)
	_, e = tx.Exec(ctx, `INSERT INTO personal_proposals(id,record_id,version,base_confirmed_version,submitted_by,snapshot,status,policy_version,required_votes,base_record_revision) VALUES($1,$2,$3,$4,$5,$6,'pending',2,$7,$8)`, uuid.NewString(), id, version, r.ConfirmedVersion, viewer, raw, pr.RequiredVotes(r.Mode, 2), r.Revision)
	if e != nil {
		return r, e
	}
	r, e = personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func (s *Store) VotePersonalResult(ctx context.Context, viewer, id, pid, action string) (pr.Record, error) {
	if action != "confirm" && action != "reject" && action != "cancel" {
		return pr.Record{}, pr.Invalid
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	r, e := personalLoad(ctx, tx, viewer, id, true)
	if e != nil {
		return r, e
	}
	return s.personalVoteTx(ctx, tx, viewer, id, pid, action, r)
}
func (s *Store) personalVoteTx(ctx context.Context, tx pgx.Tx, viewer, id, pid, action string, r pr.Record) (pr.Record, error) {
	var e error
	var recordID string
	if e = tx.QueryRow(ctx, `SELECT record_id::text FROM personal_proposals WHERE id=$1`, pid).Scan(&recordID); errors.Is(e, pgx.ErrNoRows) {
		return pr.Record{}, pr.Missing
	} else if e != nil {
		return r, e
	}
	if recordID != id {
		return pr.Record{}, pr.Missing
	}
	p, e := personalProposal(ctx, tx, pid)
	if e != nil {
		return r, e
	}
	if !p.Has(viewer) {
		return pr.Record{}, pr.Missing
	}
	if action == "cancel" && p.SubmittedBy != viewer {
		return pr.Record{}, pr.Missing
	}
	target := map[string]string{"confirm": "confirmed", "reject": "rejected", "cancel": "cancelled"}[action]
	if p.Status == target {
		r, e = personalDetails(ctx, tx, viewer, id)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if p.Status != "pending" || p.BaseConfirmedVersion != r.ConfirmedVersion {
		return r, pr.Conflict
	}
	if action != "confirm" {
		if action == "reject" {
			if e = personalStartHold(ctx, tx, id, viewer); e != nil {
				return r, e
			}

			if _, e = tx.Exec(ctx, `INSERT INTO personal_votes(proposal_id,user_id,approved) VALUES($1,$2,false) ON CONFLICT(proposal_id,user_id) DO UPDATE SET approved=false`, pid, viewer); e != nil {
				return r, e
			}
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status=$2 WHERE id=$1`, pid, target); e != nil {
			return r, e
		}
		r, e = personalDetails(ctx, tx, viewer, id)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if _, e = pr.OfficialSnapshot(pr.Input{Mode: p.Mode, PlayedAt: p.PlayedAt, Region: p.Region, Sets: p.Sets}, p.TeamA, p.TeamB); e != nil {
		return r, e
	}
	held, myHold, he := personalHoldState(ctx, tx, id, viewer)
	if he != nil {
		return r, he
	}
	if held > 0 && !myHold {
		return r, pr.Conflict
	}
	if myHold {
		if e = personalClearOwnHold(ctx, tx, id, viewer, "approved"); e != nil {
			return r, e
		}
	}
	if !r.Grandfather {
		if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, p.Users()); e != nil {
			return r, e
		}
	}
	// Existing pending confirmations remain rejectable across blocks, while a new
	// unconfirmed official result cannot become a new connection across a block.
	if r.ConfirmedVersion == 0 {
		if e = personalBlockRoster(ctx, tx, p.Users()); e != nil {
			return r, e
		}
	}
	if _, e = tx.Exec(ctx, `INSERT INTO personal_votes(proposal_id,user_id,approved) VALUES($1,$2,true) ON CONFLICT(proposal_id,user_id) DO UPDATE SET approved=true`, pid, viewer); e != nil {
		return r, e
	}
	var votes int
	if e = tx.QueryRow(ctx, `SELECT count(*) FROM personal_votes WHERE proposal_id=$1 AND approved AND user_id=ANY($2::uuid[])`, pid, p.Users()).Scan(&votes); e != nil {
		return r, e
	}
	held, _, he = personalHoldState(ctx, tx, id, viewer)
	if he != nil {
		return r, he
	}
	if votes >= p.RequiredVotes && held == 0 {
		if r.ConfirmedVersion > 0 {
			var oldID string
			if e = tx.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 AND version=$2 AND status='confirmed'`, id, r.ConfirmedVersion).Scan(&oldID); e != nil {
				return r, e
			}
			old, e := personalProposal(ctx, tx, oldID)
			if e != nil {
				return r, e
			}
			for _, u := range old.Users() {
				if e = personalEvent(ctx, tx, id, p.Version, u, old.Snapshot, -1, "reverse"); e != nil {
					return r, e
				}
			}
		}
		for _, u := range p.Users() {
			if e = personalEvent(ctx, tx, id, p.Version, u, p.Snapshot, 1, "apply"); e != nil {
				return r, e
			}
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status='confirmed' WHERE id=$1`, pid); e != nil {
			return r, e
		}
		tag, e := tx.Exec(ctx, `UPDATE personal_records SET confirmed_version=$2,revision=revision+1 WHERE id=$1 AND confirmed_version=$3`, id, p.Version, p.BaseConfirmedVersion)
		if e != nil {
			return r, e
		}
		if tag.RowsAffected() != 1 {
			return r, pr.Conflict
		}
	}
	r, e = personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func personalEvent(ctx context.Context, tx pgx.Tx, id string, version int, user string, snapshot pr.Snapshot, mult int, kind string) error {
	_, e := tx.Exec(ctx, `INSERT INTO personal_score_events(record_id,version,user_id,display_name,region,mode,delta,match_delta,kind) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9)`, id, version, user, matchplay.Name("", user), snapshot.Region, snapshot.Mode, mult*snapshot.Points(user), mult, kind)
	return e
}
func (s *Store) ImportLegacyPersonalRecord(ctx context.Context, viewer, meeting string) (pr.Record, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, meeting, true)
	if e != nil {
		return pr.Record{}, e
	}
	var resultID string
	e = tx.QueryRow(ctx, `SELECT id::text FROM play_results WHERE meeting_id=$1 AND status='confirmed'`, meeting).Scan(&resultID)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Record{}, pr.Conflict
	}
	if e != nil {
		return pr.Record{}, e
	}
	old, e := loadPlayResult(ctx, tx, resultID)
	if e != nil {
		return pr.Record{}, e
	}
	if !containsPlayUser(old.TeamA, viewer) && !containsPlayUser(old.TeamB, viewer) {
		return pr.Record{}, pr.Missing
	}
	var existing string
	e = tx.QueryRow(ctx, `SELECT id::text FROM personal_records WHERE legacy_meeting_id=$1`, meeting).Scan(&existing)
	if e == nil {
		r, e := personalDetails(ctx, tx, viewer, existing)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if !errors.Is(e, pgx.ErrNoRows) {
		return pr.Record{}, e
	}
	in := pr.Input{Mode: m.Mode, PlayedAt: m.StartsAt, Region: m.Region, Court: m.Court, Note: "", Participants: []pr.Participant{}, Sets: old.Sets}
	for _, u := range old.TeamA {
		in.Participants = append(in.Participants, pr.Participant{Team: "a", UserID: u})
	}
	for _, u := range old.TeamB {
		in.Participants = append(in.Participants, pr.Participant{Team: "b", UserID: u})
	}
	snapshot, e := pr.OfficialSnapshot(in, old.TeamA, old.TeamB)
	if e != nil {
		return pr.Record{}, e
	}
	// Require the actual complete original ledger, not just a client-named result.
	var ledgerCount int
	e = tx.QueryRow(ctx, `SELECT count(*) FROM play_ranking_ledger WHERE meeting_id=$1 AND result_id=$2`, meeting, resultID).Scan(&ledgerCount)
	if e != nil {
		return pr.Record{}, e
	}
	if ledgerCount != len(snapshot.Users()) {
		return pr.Record{}, pr.Conflict
	}
	for _, u := range snapshot.Users() {
		var delta int
		var region, mode string
		e = tx.QueryRow(ctx, `SELECT delta,region,mode FROM play_ranking_ledger WHERE meeting_id=$1 AND result_id=$2 AND user_id=$3`, meeting, resultID, u).Scan(&delta, &region, &mode)
		if e != nil || delta != snapshot.Points(u) || region != snapshot.Region || mode != snapshot.Mode {
			return pr.Record{}, pr.Conflict
		}
	}
	grandfather := false
	var baseline []byte
	e = tx.QueryRow(ctx, `SELECT snapshot FROM personal_legacy_baselines WHERE meeting_id=$1 AND result_id=$2`, meeting, resultID).Scan(&baseline)
	if e == nil {
		var snap pr.Snapshot
		if json.Unmarshal(baseline, &snap) != nil || !reflect.DeepEqual(snap, snapshot) {
			return pr.Record{}, pr.Conflict
		}
		grandfather = true
	} else if !errors.Is(e, pgx.ErrNoRows) {
		return pr.Record{}, e
	}
	if !grandfather {
		if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, snapshot.Users()); e != nil {
			return pr.Record{}, e
		}
	}
	id := uuid.NewString()
	body, _ := json.Marshal(in)
	raw, _ := json.Marshal(snapshot)
	created := false
	for attempt := 0; attempt < 3; attempt++ {
		tag, insertErr := tx.Exec(ctx, `INSERT INTO personal_records(id,owner_id,revision,body,confirmed_version,legacy_meeting_id,legacy_grandfather) VALUES($1,$2,1,$3,1,$4,$5) ON CONFLICT(id) DO NOTHING`, id, m.HostID, body, meeting, grandfather)
		if insertErr != nil {
			return pr.Record{}, insertErr
		}
		if tag.RowsAffected() == 1 {
			created = true
			break
		}
		id = uuid.NewString()
	}
	if !created {
		return pr.Record{}, pr.Conflict
	}
	proposalID := uuid.NewString()
	_, e = tx.Exec(ctx, `INSERT INTO personal_proposals(id,record_id,version,base_confirmed_version,submitted_by,snapshot,status,policy_version,required_votes,base_record_revision) VALUES($1,$2,1,0,$3,$4,'confirmed',$5,$6,1)`, proposalID, id, old.SubmittedBy, raw, old.PolicyVersion, old.RequiredVotes)
	if e != nil {
		return pr.Record{}, e
	}
	// Copy only actually persisted source approvals; never invent consents.
	_, e = tx.Exec(ctx, `INSERT INTO personal_votes(proposal_id,user_id,approved) SELECT $1,user_id,approved FROM play_confirmations WHERE result_id=$2 AND user_id=ANY($3::uuid[])`, proposalID, resultID, snapshot.Users())
	if e != nil {
		return pr.Record{}, e
	}
	r, e := personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
