package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"reflect"
	"sort"
	"time"
)

func personalOwnerLock(ctx context.Context, tx pgx.Tx, owner string) error {
	var id string
	// Serialize this owner's reference edits without blocking FK KEY SHARE on
	// their identity (reciprocal guest approvals must not deadlock each other).
	e := tx.QueryRow(ctx, `SELECT id::text FROM users WHERE id=$1 FOR NO KEY UPDATE`, owner).Scan(&id)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Missing
	}
	return e
}
func personalLoad(ctx context.Context, db playReader, viewer, id string, lock bool) (pr.Record, error) {
	var r pr.Record
	var raw []byte
	var legacy *string
	sql := `SELECT id::text,owner_id::text,revision,body,confirmed_version,legacy_meeting_id::text,legacy_grandfather FROM personal_records WHERE id=$1`
	if lock {
		sql += ` FOR UPDATE`
	}
	e := db.QueryRow(ctx, sql, id).Scan(&r.ID, &r.OwnerID, &r.Revision, &raw, &r.ConfirmedVersion, &legacy, &r.Grandfather)
	if errors.Is(e, pgx.ErrNoRows) {
		return r, pr.Missing
	}
	if e != nil {
		return r, e
	}
	if json.Unmarshal(raw, &r.Input) != nil {
		return r, pr.Conflict
	}
	if legacy != nil {
		r.LegacyMeetingID = *legacy
	}
	r.Own = r.OwnerID == viewer
	allowed := r.Own
	for _, p := range r.Participants {
		if p.UserID == viewer {
			allowed = true
		}
		if p.GuestID != "" {
			var linked *string
			e = db.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2`, p.GuestID, r.OwnerID).Scan(&linked)
			if e != nil {
				return r, e
			}
			if linked != nil && *linked == viewer {
				allowed = true
			}
		}
	}
	if !allowed {
		return pr.Record{}, pr.Missing
	}
	if !r.Own && r.ConfirmedVersion == 0 {
		peers := []string{r.OwnerID}
		for _, p := range r.Participants {
			if p.UserID != "" {
				peers = append(peers, p.UserID)
			}
			if p.GuestID != "" {
				var linked *string
				if e = db.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1`, p.GuestID).Scan(&linked); e != nil {
					return r, e
				}
				if linked != nil {
					peers = append(peers, *linked)
				}
			}
		}
		for _, peer := range peers {
			if peer == viewer {
				continue
			}
			blocked, e := playBlocked(ctx, db, viewer, peer)
			if e != nil {
				return r, e
			}
			if blocked {
				return pr.Record{}, pr.Missing
			}
		}
	}
	return r, nil
}
func personalProposal(ctx context.Context, db playReader, id string) (pr.Proposal, error) {
	var p pr.Proposal
	var raw []byte
	e := db.QueryRow(ctx, `SELECT id::text,version,base_confirmed_version,submitted_by::text,snapshot,status,policy_version,required_votes,base_record_revision FROM personal_proposals WHERE id=$1`, id).Scan(&p.ID, &p.Version, &p.BaseConfirmedVersion, &p.SubmittedBy, &raw, &p.Status, &p.PolicyVersion, &p.RequiredVotes, &p.BaseRecordRevision)
	if errors.Is(e, pgx.ErrNoRows) {
		return p, pr.Missing
	}
	if e != nil {
		return p, e
	}
	if json.Unmarshal(raw, &p.Snapshot) != nil {
		return p, pr.Conflict
	}
	p.Confirmations = []pr.Vote{}
	rows, e := db.Query(ctx, `SELECT user_id::text,approved FROM personal_votes WHERE proposal_id=$1 ORDER BY user_id`, id)
	if e != nil {
		return p, e
	}
	defer rows.Close()
	for rows.Next() {
		var v pr.Vote
		if e = rows.Scan(&v.UserID, &v.Approved); e != nil {
			return p, e
		}
		p.Confirmations = append(p.Confirmations, v)
		if v.Approved {
			p.ApprovalCount++
		}
	}
	return p, rows.Err()
}
func personalDetails(ctx context.Context, db playReader, viewer, id string) (pr.Record, error) {
	r, e := personalLoad(ctx, db, viewer, id, false)
	if errors.Is(e, pr.Missing) {
		r, e = personalArchiveLoad(ctx, db, viewer, id)
		if e != nil {
			return r, e
		}
		if e = personalPrivateFields(ctx, db, viewer, &r); e != nil {
			return r, e
		}
		_, mine, he := personalHoldState(ctx, db, id, viewer)
		if he != nil {
			return r, he
		}
		r.MyHoldActive = mine
		r.CanApproveOwnHold = false
		return r, nil
	}
	if e != nil {
		return r, e
	}
	var latest string
	e = db.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 ORDER BY version DESC LIMIT 1`, id).Scan(&latest)
	if e == nil {
		p, e := personalProposal(ctx, db, latest)
		if e != nil {
			return r, e
		}
		r.Proposal = &p
	} else if !errors.Is(e, pgx.ErrNoRows) {
		return r, e
	}
	if r.ConfirmedVersion > 0 {
		var pid string
		e = db.QueryRow(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 AND version=$2 AND status='confirmed'`, id, r.ConfirmedVersion).Scan(&pid)
		if e != nil {
			return r, e
		}
		p, e := personalProposal(ctx, db, pid)
		if e != nil {
			return r, e
		}
		r.Confirmed = &p
	}
	if e = personalPrivateFields(ctx, db, viewer, &r); e != nil {
		return r, e
	}
	count, mine, holdErr := personalHoldState(ctx, db, id, viewer)
	if holdErr != nil {
		return r, holdErr
	}
	r.ScoreRequestsPending = count
	r.MyHoldActive = mine
	r.CanApproveOwnHold = mine && ((r.Proposal == nil && r.ConfirmedVersion == 0) || (r.Proposal != nil && r.Proposal.Status == "pending"))
	if r.Proposal != nil {
		r.Proposal.OnHold = count > 0 && r.Proposal.Status == "pending"
	}
	for i := range r.Participants {
		p := &r.Participants[i]
		if p.GuestID != "" {
			var linked *string
			e = db.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1`, p.GuestID).Scan(&linked)
			if e != nil {
				return r, e
			}
			if linked != nil {
				p.UserID = *linked
			}
		}
		if !r.Own {
			p.GuestID = ""
			p.Alias = ""
			if p.UserID != viewer {
				p.UserID = ""
			}
		}
	}
	if !r.Own {
		r.Note = ""
		r.OwnerID = ""
		if r.Proposal != nil && !r.Proposal.Has(viewer) {
			r.Proposal = nil
		}
		if r.Confirmed != nil && !r.Confirmed.Has(viewer) {
			r.Confirmed = nil
		}
	}
	r.BaseRevision = 0
	return r, nil
}
func (s *Store) PersonalRecord(ctx context.Context, viewer, id string) (pr.Record, error) {
	return personalDetails(ctx, s.Pool, viewer, id)
}
func (s *Store) ListPersonalRecords(ctx context.Context, viewer string) ([]pr.Record, error) {
	p, e := s.ListPersonalRecordsPage(ctx, viewer, pr.Query{Limit: 100})
	return p.Records, e
}
func (s *Store) ListPersonalRecordsPage(ctx context.Context, viewer string, q pr.Query) (pr.Page, error) {
	out := pr.Page{Records: []pr.Record{}}
	if q.Limit < 1 || q.Limit > 100 {
		return out, pr.Invalid
	}
	var before any
	if !q.BeforeTime.IsZero() {
		before = q.BeforeTime
	}
	rows, e := s.Pool.Query(ctx, `SELECT r.id::text,r.created_at FROM personal_records r WHERE (r.owner_id=$1 OR EXISTS(SELECT 1 FROM personal_record_guests rg JOIN personal_guests g ON g.id=rg.guest_id WHERE rg.record_id=r.id AND g.linked_user_id=$1) OR r.body->'participants' @> jsonb_build_array(jsonb_build_object('user_id',$1::text)) OR EXISTS(SELECT 1 FROM personal_record_archives a WHERE a.record_id=r.id AND a.user_id=$1)) AND NOT EXISTS(SELECT 1 FROM personal_record_hidden h WHERE h.record_id=r.id AND h.user_id=$1) AND($2::timestamptz IS NULL OR (r.created_at,r.id)<($2,$3::uuid)) ORDER BY r.created_at DESC,r.id DESC LIMIT $4`, viewer, before, nullablePersonalID(q.BeforeID), q.Limit+1)
	if e != nil {
		return out, e
	}
	type item struct {
		id      string
		created time.Time
	}
	ids := []item{}
	for rows.Next() {
		var i item
		if e = rows.Scan(&i.id, &i.created); e != nil {
			rows.Close()
			return out, e
		}
		ids = append(ids, i)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return out, e
	}
	if len(ids) > q.Limit {
		ids = ids[:q.Limit]
		last := ids[len(ids)-1]
		out.NextCursor = matchplay.EncodeCursor(last.created, last.id)
	}
	for _, i := range ids {
		r, e := personalDetails(ctx, s.Pool, viewer, i.id)
		if errors.Is(e, pr.Missing) {
			continue
		}
		if e != nil {
			return out, e
		}
		out.Records = append(out.Records, r)
	}
	return out, nil
}
func nullablePersonalID(id string) any {
	if id == "" {
		return nil
	}
	return id
}
func (s *Store) PutPersonalRecord(ctx context.Context, viewer, id string, in pr.Input) (pr.Record, error) {
	if e := in.Validate(viewer); e != nil {
		return pr.Record{}, e
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, viewer); e != nil {
		return pr.Record{}, e
	}
	// Owner row serializes every edit to this owner's guest references, so approval
	// scope checks cannot race an equal-count replacement or private score edit.
	gids := []string{}
	for _, p := range in.Participants {
		if p.GuestID != "" {
			gids = append(gids, p.GuestID)
		}
	}
	sort.Strings(gids)
	for _, g := range gids {
		var found string
		e = tx.QueryRow(ctx, `SELECT id::text FROM personal_guests WHERE id=$1 AND owner_id=$2 FOR UPDATE`, g, viewer).Scan(&found)
		if errors.Is(e, pgx.ErrNoRows) {
			return pr.Record{}, pr.Missing
		}
		if e != nil {
			return pr.Record{}, e
		}
	}
	old, e := personalLoad(ctx, tx, viewer, id, true)
	exists := e == nil
	if e != nil && !errors.Is(e, pr.Missing) {
		return old, e
	}
	// UUID collision must never treat a foreign private record as an insert.
	if !exists {
		var found bool
		if e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM personal_records WHERE id=$1)`, id).Scan(&found); e != nil {
			return old, e
		}
		if found {
			return pr.Record{}, pr.Conflict
		}
	}
	if exists {
		if !old.Own || old.ConfirmedVersion > 0 || old.LegacyMeetingID != "" {
			return old, pr.Conflict
		}
		a, b := old.Input, in
		a.BaseRevision = 0
		b.BaseRevision = 0
		if reflect.DeepEqual(a, b) {
			r, e := personalDetails(ctx, tx, viewer, id)
			if e != nil {
				return r, e
			}
			return r, tx.Commit(ctx)
		}
		if in.BaseRevision != old.Revision {
			return old, pr.Conflict
		}
	} else {
		if in.BaseRevision != 0 {
			return old, pr.Conflict
		}
		var count int
		e = tx.QueryRow(ctx, `SELECT count(*) FROM personal_records WHERE owner_id=$1`, viewer).Scan(&count)
		if e != nil {
			return old, e
		}
		if count >= 1000 {
			return old, pr.Conflict
		}
	}
	if exists {
		if e = personalArchiveRemoved(ctx, tx, old, in); e != nil {
			return old, e
		}
	}
	in.BaseRevision = 0
	raw, _ := json.Marshal(in)
	if exists {
		_, e = tx.Exec(ctx, `UPDATE personal_records SET revision=revision+1,body=$2 WHERE id=$1`, id, raw)
	} else {
		_, e = tx.Exec(ctx, `INSERT INTO personal_records(id,owner_id,revision,body) VALUES($1,$2,1,$3)`, id, viewer, raw)
	}
	if e != nil {
		return old, e
	}
	if _, e = tx.Exec(ctx, `DELETE FROM personal_record_guests WHERE record_id=$1`, id); e != nil {
		return old, e
	}
	for _, g := range gids {
		if _, e = tx.Exec(ctx, `INSERT INTO personal_record_guests(record_id,guest_id) VALUES($1,$2)`, id, g); e != nil {
			return old, e
		}
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status='superseded' WHERE record_id=$1 AND status='pending'`, id); e != nil {
		return old, e
	}
	r, e := personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func (s *Store) HidePersonalRecord(ctx context.Context, viewer, id string) (bool, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return false, e
	}
	defer tx.Rollback(ctx)
	if _, e = personalLoad(ctx, tx, viewer, id, true); errors.Is(e, pr.Missing) {
		_, e = personalArchiveLoad(ctx, tx, viewer, id)
	}
	if e != nil {
		return false, e
	}
	_, e = tx.Exec(ctx, `INSERT INTO personal_record_hidden(record_id,user_id) VALUES($1,$2) ON CONFLICT DO NOTHING`, id, viewer)
	if e != nil {
		return false, e
	}
	return true, tx.Commit(ctx)
}
func (s *Store) PersonalHistory(ctx context.Context, viewer, id string) ([]pr.Proposal, error) {
	if _, e := personalLoad(ctx, s.Pool, viewer, id, false); e != nil {
		return nil, e
	}
	rows, e := s.Pool.Query(ctx, `SELECT id::text FROM personal_proposals WHERE record_id=$1 ORDER BY version DESC LIMIT 100`, id)
	if e != nil {
		return nil, e
	}
	ids := []string{}
	for rows.Next() {
		var pid string
		if e = rows.Scan(&pid); e != nil {
			rows.Close()
			return nil, e
		}
		ids = append(ids, pid)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return nil, e
	}
	out := []pr.Proposal{}
	for _, pid := range ids {
		p, e := personalProposal(ctx, s.Pool, pid)
		if e != nil {
			return nil, e
		}
		if p.Has(viewer) {
			out = append(out, p)
		}
	}
	return out, nil
}
func (s *Store) PutPersonalOverlay(ctx context.Context, viewer, id string, in pr.OverlayInput) (pr.Record, error) {
	if in.BaseRevision < 0 || !pr.ScoresValid(in.Sets) || !personalText(in.Note, 500) {
		return pr.Record{}, pr.Invalid
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Record{}, e
	}
	defer tx.Rollback(ctx)
	r, e := personalLoad(ctx, tx, viewer, id, true)
	if errors.Is(e, pr.Missing) {
		r, e = personalArchiveLoad(ctx, tx, viewer, id)
	}
	if e != nil {
		return r, e
	}
	// Read-authorized owners and explicitly linked guests can keep their own
	// private view before official confirmation too. This never grants canonical
	// edit rights and never changes official snapshots or votes.
	var rev int
	var raw []byte
	var note string
	e = tx.QueryRow(ctx, `SELECT revision,sets,note FROM personal_record_overlays WHERE record_id=$1 AND user_id=$2`, id, viewer).Scan(&rev, &raw, &note)
	if e != nil && !errors.Is(e, pgx.ErrNoRows) {
		return r, e
	}
	payload, _ := json.Marshal(in.Sets)
	var oldSets []matchplay.SetScore
	_ = json.Unmarshal(raw, &oldSets)
	if rev > 0 && reflect.DeepEqual(oldSets, in.Sets) && note == in.Note {
		r, e = personalDetails(ctx, tx, viewer, id)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if in.BaseRevision != rev {
		return r, pr.Conflict
	}
	_, e = tx.Exec(ctx, `INSERT INTO personal_record_overlays(record_id,user_id,revision,sets,note) VALUES($1,$2,1,$3,$4) ON CONFLICT(record_id,user_id) DO UPDATE SET revision=personal_record_overlays.revision+1,sets=EXCLUDED.sets,note=EXCLUDED.note`, id, viewer, payload, in.Note)
	if e != nil {
		return r, e
	}
	r, e = personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
