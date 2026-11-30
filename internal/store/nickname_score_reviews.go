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
	"time"
)

func scoreLoad(ctx context.Context, db playReader, id, viewer string) (pr.ScoreRequest, error) {
	var r pr.ScoreRequest
	var raw []byte
	var link *string
	e := db.QueryRow(ctx, `SELECT id::text,record_id::text,requester_id::text,link_request_id::text,hold_scope,status,base_revision,base_proposal_version,sets,reason,created_at,responded_revision,responded_proposal_version FROM personal_score_requests WHERE id=$1`, id).Scan(&r.ID, &r.RecordID, &r.RequesterID, &link, &r.HoldScope, &r.Status, &r.BaseRevision, &r.BaseProposalVersion, &raw, &r.Reason, &r.CreatedAt, &r.ResolvedRevision, &r.ResolvedProposalVersion)
	if errors.Is(e, pgx.ErrNoRows) {
		return r, pr.Missing
	}
	if e != nil {
		return r, e
	}
	if json.Unmarshal(raw, &r.Sets) != nil {
		return r, pr.Conflict
	}
	if link != nil {
		r.LinkRequestID = *link
	}
	r.Own = viewer == r.RequesterID
	r.HoldActive = r.Status == "open" || r.Status == "responded"
	r.RequesterNickname, e = publicNickname(ctx, db, r.RequesterID)
	if r.RequesterNickname == "" {
		r.RequesterNickname = matchplay.Name("", r.RequesterID)
	}
	return r, e
}
func latestPersonalProposal(ctx context.Context, db playReader, id string) (*pr.Proposal, error) {
	var pid string
	e := db.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 ORDER BY version DESC LIMIT 1`, id).Scan(&pid)
	if errors.Is(e, pgx.ErrNoRows) {
		return nil, nil
	}
	if e != nil {
		return nil, e
	}
	p, e := personalProposal(ctx, db, pid)
	return &p, e
}
func scoreVersionMatches(r pr.Record, p *pr.Proposal, in pr.ScoreInput) bool {
	version := 0
	if p != nil {
		version = p.Version
	}
	if version != in.BaseProposalVersion {
		return false
	}
	if r.Revision == in.BaseRevision {
		return true
	}
	return p != nil && p.Status == "confirmed" && r.ConfirmedVersion == p.Version && p.BaseRecordRevision == in.BaseRevision && r.Revision == in.BaseRevision+1
}
func (s *Store) RequestScoreReview(ctx context.Context, viewer, id, linkID string, in pr.ScoreInput) (pr.ScoreRequest, error) {
	if !pr.ScoresValid(in.Sets) || !matchplay.Text(in.Reason, 1, 300) || in.BaseRevision < 1 || in.BaseProposalVersion < 0 {
		return pr.ScoreRequest{}, pr.Invalid
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.ScoreRequest{}, e
	}
	defer tx.Rollback(ctx)
	var r pr.Record
	scope := "record"
	if linkID != "" {
		l, previews, e := linkLoad(ctx, tx, viewer, linkID, false)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
		if l.TargetUserID != viewer || l.Status != "pending" || !l.ExpiresAt.After(time.Now().UTC()) {
			return pr.ScoreRequest{}, pr.Missing
		}
		id = in.RecordID
		if e = personalOwnerLock(ctx, tx, l.OwnerID); e != nil {
			return pr.ScoreRequest{}, e
		}
		var lock string
		if e = tx.QueryRow(ctx, `SELECT id::text FROM personal_guests WHERE id=$1 FOR UPDATE`, l.GuestID).Scan(&lock); e != nil {
			return pr.ScoreRequest{}, e
		}
		l, previews, e = linkLoad(ctx, tx, viewer, linkID, true)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
		// The request may have been accepted, declined, revoked or expired while
		// this transaction waited for the owner's/guest's locks. Never create an
		// orphan link-only hold after identity acceptance has already carried it.
		if l.TargetUserID != viewer || l.Status != "pending" || !l.ExpiresAt.After(time.Now().UTC()) {
			return pr.ScoreRequest{}, pr.Conflict
		}
		count, digest, e := personalScope(ctx, tx, l.GuestID)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
		if count != l.RecordCount || digest != l.ScopeDigest {
			return pr.ScoreRequest{}, pr.Conflict
		}
		found := false
		for _, p := range previews {
			if p.ID == id && p.Revision == in.BaseRevision && p.BaseProposalVersion == in.BaseProposalVersion {
				found = true
			}
		}
		if !found {
			return pr.ScoreRequest{}, pr.Missing
		}
		r, e = personalLoad(ctx, tx, l.OwnerID, id, true)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
		scope = "link"
	} else {
		r, e = personalLoad(ctx, tx, viewer, id, false)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
		if e = personalOwnerLock(ctx, tx, r.OwnerID); e != nil {
			return pr.ScoreRequest{}, e
		}
		r, e = personalLoad(ctx, tx, viewer, id, true)
		if e != nil {
			return pr.ScoreRequest{}, e
		}
	}
	latest, e := latestPersonalProposal(ctx, tx, id)
	if e != nil {
		return pr.ScoreRequest{}, e
	}
	if !scoreVersionMatches(r, latest, in) {
		return pr.ScoreRequest{}, pr.Conflict
	}
	var existing string
	e = tx.QueryRow(ctx, `SELECT id::text FROM personal_score_requests WHERE record_id=$1 AND requester_id=$2 AND hold_scope=$3 AND ($3='record' OR link_request_id=$4::uuid) AND status IN('open','responded') ORDER BY created_at DESC LIMIT 1`, id, viewer, scope, nullablePersonalID(linkID)).Scan(&existing)
	if e == nil {
		old, e := scoreLoad(ctx, tx, existing, viewer)
		if e != nil {
			return old, e
		}
		if old.BaseRevision != in.BaseRevision || old.BaseProposalVersion != in.BaseProposalVersion || old.Reason != in.Reason || !reflect.DeepEqual(old.Sets, in.Sets) {
			return old, pr.Conflict
		}
		return old, tx.Commit(ctx)
	}
	if !errors.Is(e, pgx.ErrNoRows) {
		return pr.ScoreRequest{}, e
	}
	rid := uuid.NewString()
	raw, _ := json.Marshal(in.Sets)
	_, e = tx.Exec(ctx, `INSERT INTO personal_score_requests(id,record_id,requester_id,link_request_id,hold_scope,status,base_revision,base_proposal_version,sets,reason) VALUES($1,$2,$3,$4,$5,'open',$6,$7,$8,$9)`, rid, id, viewer, nullablePersonalID(linkID), scope, in.BaseRevision, in.BaseProposalVersion, raw, in.Reason)
	if e != nil {
		return pr.ScoreRequest{}, e
	}
	if scope == "record" {
		if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status='superseded' WHERE record_id=$1 AND status='pending'`, id); e != nil {
			return pr.ScoreRequest{}, e
		}
	}
	result, e := scoreLoad(ctx, tx, rid, viewer)
	if e != nil {
		return result, e
	}
	return result, tx.Commit(ctx)
}
func (s *Store) ScoreReviews(ctx context.Context, viewer, id, linkID string) ([]pr.ScoreRequest, error) {
	all := false
	if linkID != "" {
		l, _, e := linkLoad(ctx, s.Pool, viewer, linkID, false)
		if e != nil {
			return nil, e
		}
		if l.TargetUserID != viewer {
			return nil, pr.Missing
		}
	} else {
		r, e := personalLoad(ctx, s.Pool, viewer, id, false)
		if errors.Is(e, pr.Missing) {
			r, e = personalArchiveLoad(ctx, s.Pool, viewer, id)
		}
		if e != nil {
			return nil, e
		}
		all = r.Own
	}
	rows, e := s.Pool.Query(ctx, `SELECT id::text FROM personal_score_requests WHERE (($3::uuid IS NOT NULL AND link_request_id=$3 AND requester_id=$1) OR ($3::uuid IS NULL AND record_id=$2::uuid AND ($4 OR (hold_scope='record' AND requester_id=$1)))) ORDER BY created_at DESC,id DESC LIMIT 100`, viewer, nullablePersonalID(id), nullablePersonalID(linkID), all)
	if e != nil {
		return nil, e
	}
	ids := []string{}
	for rows.Next() {
		var rid string
		if e = rows.Scan(&rid); e != nil {
			rows.Close()
			return nil, e
		}
		ids = append(ids, rid)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return nil, e
	}
	out := []pr.ScoreRequest{}
	for _, rid := range ids {
		r, e := scoreLoad(ctx, s.Pool, rid, viewer)
		if e != nil {
			return nil, e
		}
		out = append(out, r)
	}
	return out, nil
}
func (s *Store) ResolveScoreReview(ctx context.Context, viewer, id, rid string, in pr.ScoreResolve) (pr.Record, error) {
	if in.Decision != "apply" && in.Decision != "decline" {
		return pr.Record{}, pr.Invalid
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, viewer); e != nil {
		return pr.Record{}, e
	}
	r, e := personalLoad(ctx, tx, viewer, id, true)
	if e != nil {
		return r, e
	}
	if !r.Own {
		return pr.Record{}, pr.Missing
	}
	request, e := scoreLoad(ctx, tx, rid, viewer)
	if e != nil {
		return r, e
	}
	if request.RecordID != id || !request.HoldActive {
		return r, pr.Missing
	}
	latest, e := latestPersonalProposal(ctx, tx, id)
	if e != nil {
		return r, e
	}
	version := 0
	if latest != nil {
		version = latest.Version
	}
	if in.BaseRevision != r.Revision || in.BaseProposalVersion != version {
		return r, pr.Conflict
	}
	sets := r.Sets
	if latest != nil {
		sets = latest.Sets
	}
	if in.Decision == "apply" {
		sets = request.Sets
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status='superseded' WHERE record_id=$1 AND status='pending'`, id); e != nil {
		return r, e
	}
	if r.ConfirmedVersion == 0 {
		body := r.Input
		body.Sets = sets
		raw, _ := json.Marshal(body)
		if _, e = tx.Exec(ctx, `UPDATE personal_records SET revision=revision+1,body=$2 WHERE id=$1`, id, raw); e != nil {
			return r, e
		}
		r.Input = body
		r.Revision++
		if _, e = tx.Exec(ctx, `INSERT INTO personal_score_revisions(record_id,revision,sets,source_request_id) VALUES($1,$2,$3,$4)`, id, r.Revision, mustScoreJSON(sets), rid); e != nil {
			return r, e
		}
	}
	proposed := 0
	if latest != nil {
		body := r.Input
		body.Sets = sets
		var a, b []string
		if r.ConfirmedVersion > 0 {
			var oldID string
			if e = tx.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 AND version=$2`, id, r.ConfirmedVersion).Scan(&oldID); e != nil {
				return r, e
			}
			old, e := personalProposal(ctx, tx, oldID)
			if e != nil {
				return r, e
			}
			a, b = old.TeamA, old.TeamB
			body.Mode = old.Mode
			body.Region = old.Region
			body.PlayedAt = old.PlayedAt
		} else {
			a, b, e = personalRoster(ctx, tx, r)
			if e != nil {
				return r, e
			}
		}
		snapshot, e := pr.OfficialSnapshot(body, a, b)
		if e != nil {
			return r, e
		}
		if !r.Grandfather {
			if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, snapshot.Users()); e != nil {
				return r, e
			}
		}
		proposed, e = personalInsertReviewProposal(ctx, tx, viewer, r, snapshot)
		if e != nil {
			return r, e
		}
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_score_requests SET status='responded',response_decision=$2,responded_revision=$3,responded_proposal_version=$4 WHERE id=$1`, rid, in.Decision, r.Revision, proposed); e != nil {
		return r, e
	}
	r, e = personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func personalInsertReviewProposal(ctx context.Context, tx pgx.Tx, viewer string, r pr.Record, snapshot pr.Snapshot) (int, error) {
	var version int
	e := tx.QueryRow(ctx, `SELECT COALESCE(max(version),0)+1 FROM personal_proposals WHERE record_id=$1`, r.ID).Scan(&version)
	if e != nil {
		return 0, e
	}
	raw, _ := json.Marshal(snapshot)
	_, e = tx.Exec(ctx, `INSERT INTO personal_proposals(id,record_id,version,base_confirmed_version,submitted_by,snapshot,status,policy_version,required_votes,base_record_revision) VALUES($1,$2,$3,$4,$5,$6,'pending',2,$7,$8)`, uuid.NewString(), r.ID, version, r.ConfirmedVersion, viewer, raw, pr.RequiredVotes(snapshot.Mode, 2), r.Revision)
	return version, e
}
func mustScoreJSON(sets []matchplay.SetScore) []byte { raw, _ := json.Marshal(sets); return raw }
func (s *Store) ApproveScoreReview(ctx context.Context, viewer, id, rid string, in pr.ScoreApprove) (pr.Record, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	r, e := personalLoad(ctx, tx, viewer, id, true)
	if e != nil {
		return r, e
	}
	request, e := scoreLoad(ctx, tx, rid, viewer)
	if e != nil {
		return r, e
	}
	if !request.Own || request.RecordID != id || request.HoldScope != "record" || !request.HoldActive {
		return pr.Record{}, pr.Missing
	}
	if in.BaseRevision != r.Revision {
		return r, pr.Conflict
	}
	latest, e := latestPersonalProposal(ctx, tx, id)
	if e != nil {
		return r, e
	}
	if in.ProposalVersion == 0 {
		if latest != nil || r.ConfirmedVersion > 0 {
			return r, pr.Conflict
		}
		if e = personalClearOwnHold(ctx, tx, id, viewer, "approved"); e != nil {
			return r, e
		}
		r, e = personalDetails(ctx, tx, viewer, id)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if latest == nil || latest.Version != in.ProposalVersion || latest.Status != "pending" {
		return r, pr.Conflict
	}
	return s.personalVoteTx(ctx, tx, viewer, id, latest.ID, "confirm", r)
}
func (s *Store) WithdrawLinkScoreReview(ctx context.Context, viewer, linkID, rid string) (pr.ScoreRequest, error) {
	l, _, e := linkLoad(ctx, s.Pool, viewer, linkID, false)
	if e != nil {
		return pr.ScoreRequest{}, e
	}
	if l.TargetUserID != viewer {
		return pr.ScoreRequest{}, pr.Missing
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.ScoreRequest{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, l.OwnerID); e != nil {
		return pr.ScoreRequest{}, e
	}
	request, e := scoreLoad(ctx, tx, rid, viewer)
	if e != nil {
		return request, e
	}
	if !request.Own || request.LinkRequestID != linkID || request.HoldScope != "link" {
		return pr.ScoreRequest{}, pr.Missing
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_score_requests SET status='withdrawn' WHERE id=$1`, rid); e != nil {
		return request, e
	}
	request, e = scoreLoad(ctx, tx, rid, viewer)
	if e != nil {
		return request, e
	}
	return request, tx.Commit(ctx)
}
