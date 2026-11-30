package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"time"
)

type linkPreviewSnapshot struct {
	pr.PreviewRecord
	CreatedAt time.Time `json:"created_at"`
}

func linkLoad(ctx context.Context, db playReader, viewer, id string, lock bool) (pr.LinkRequest, []linkPreviewSnapshot, error) {
	var r pr.LinkRequest
	var raw []byte
	q := `SELECT id::text,owner_id::text,guest_id::text,target_id::text,author_nickname,target_nickname,status,record_count,scope_digest,expires_at,created_at,previews FROM personal_link_requests WHERE id=$1 AND(owner_id=$2 OR target_id=$2)`
	if lock {
		q += ` FOR UPDATE`
	}
	e := db.QueryRow(ctx, q, id, viewer).Scan(&r.ID, &r.OwnerID, &r.GuestID, &r.TargetUserID, &r.AuthorNickname, &r.TargetNickname, &r.Status, &r.RecordCount, &r.ScopeDigest, &r.ExpiresAt, &r.CreatedAt, &raw)
	if errors.Is(e, pgx.ErrNoRows) {
		return r, nil, pr.Missing
	}
	if e != nil {
		return r, nil, e
	}
	var previews []linkPreviewSnapshot
	if json.Unmarshal(raw, &previews) != nil {
		return r, nil, pr.Conflict
	}
	return r, previews, nil
}
func linkProjection(ctx context.Context, db playReader, viewer string, r pr.LinkRequest) (pr.LinkRequest, error) {
	count, digest, e := personalScope(ctx, db, r.GuestID)
	if e != nil {
		return r, e
	}
	r.Stale = count != r.RecordCount || digest != r.ScopeDigest
	if r.Status == "pending" && !r.ExpiresAt.After(time.Now()) {
		r.Status = "expired"
	}
	e = db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM personal_score_requests s JOIN personal_link_requests l ON l.id=s.link_request_id WHERE l.guest_id=$1 AND l.target_id=$2 AND s.status IN('open','responded'))`, r.GuestID, r.TargetUserID).Scan(&r.ChangesRequested)
	if viewer != r.OwnerID {
		r.GuestID = ""
	}
	return r, e
}
func (s *Store) RecordLink(ctx context.Context, viewer, id string) (pr.LinkRequest, error) {
	r, _, e := linkLoad(ctx, s.Pool, viewer, id, false)
	if e != nil {
		return r, e
	}
	return linkProjection(ctx, s.Pool, viewer, r)
}
func (s *Store) ListRecordLinks(ctx context.Context, viewer, box string, q pr.Query) (pr.LinkPage, error) {
	out := pr.LinkPage{Requests: []pr.LinkRequest{}}
	if q.Limit < 1 || q.Limit > 100 || (box != "incoming" && box != "outgoing") {
		return out, pr.Invalid
	}
	var before any
	if !q.BeforeTime.IsZero() {
		before = q.BeforeTime
	}
	column := "target_id"
	if box == "outgoing" {
		column = "owner_id"
	}
	rows, e := s.Pool.Query(ctx, `SELECT id::text,created_at FROM personal_link_requests WHERE `+column+`=$1 AND($2::timestamptz IS NULL OR(created_at,id)<($2,$3::uuid)) ORDER BY created_at DESC,id DESC LIMIT $4`, viewer, before, nullablePersonalID(q.BeforeID), q.Limit+1)
	if e != nil {
		return out, e
	}
	type item struct {
		id string
		t  time.Time
	}
	items := []item{}
	for rows.Next() {
		var i item
		if e = rows.Scan(&i.id, &i.t); e != nil {
			rows.Close()
			return out, e
		}
		items = append(items, i)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return out, e
	}
	if len(items) > q.Limit {
		items = items[:q.Limit]
		i := items[len(items)-1]
		out.NextCursor = matchplay.EncodeCursor(i.t, i.id)
	}
	for _, i := range items {
		r, e := s.RecordLink(ctx, viewer, i.id)
		if e != nil {
			return out, e
		}
		out.Requests = append(out.Requests, r)
	}
	return out, nil
}
func (s *Store) RecordLinkPreviews(ctx context.Context, viewer, id string, q pr.Query) (pr.PreviewPage, error) {
	out := pr.PreviewPage{Records: []pr.PreviewRecord{}}
	if q.Limit < 1 || q.Limit > 100 {
		return out, pr.Invalid
	}
	_, previews, e := linkLoad(ctx, s.Pool, viewer, id, false)
	if e != nil {
		return out, e
	}
	filtered := []linkPreviewSnapshot{}
	for _, p := range previews {
		if !q.BeforeTime.IsZero() && (p.CreatedAt.After(q.BeforeTime) || (p.CreatedAt.Equal(q.BeforeTime) && p.ID >= q.BeforeID)) {
			continue
		}
		filtered = append(filtered, p)
	}
	if len(filtered) > q.Limit {
		filtered = filtered[:q.Limit]
		p := filtered[len(filtered)-1]
		out.NextCursor = matchplay.EncodeCursor(p.CreatedAt, p.ID)
	}
	for _, p := range filtered {
		out.Records = append(out.Records, p.PreviewRecord)
	}
	return out, nil
}
func linkSnapshots(ctx context.Context, db playReader, owner, guest string) ([]linkPreviewSnapshot, error) {
	rows, e := db.Query(ctx, `SELECT r.id::text,r.revision,r.body,r.created_at,COALESCE((SELECT max(version) FROM personal_proposals p WHERE p.record_id=r.id),0)::int FROM personal_record_guests g JOIN personal_records r ON r.id=g.record_id WHERE g.guest_id=$1 AND r.owner_id=$2 ORDER BY r.created_at DESC,r.id DESC`, guest, owner)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	out := []linkPreviewSnapshot{}
	for rows.Next() {
		var p linkPreviewSnapshot
		var raw []byte
		if e = rows.Scan(&p.ID, &p.Revision, &raw, &p.CreatedAt, &p.BaseProposalVersion); e != nil {
			return nil, e
		}
		var in pr.Input
		if json.Unmarshal(raw, &in) != nil {
			return nil, pr.Conflict
		}
		p.Mode = in.Mode
		p.PlayedAt = in.PlayedAt
		p.Region = in.Region
		p.Court = in.Court
		p.Sets = in.Sets
		for _, seat := range in.Participants {
			if seat.GuestID == guest {
				p.TargetTeam = seat.Team
			}
		}
		out = append(out, p)
	}
	return out, rows.Err()
}
func (s *Store) CreateRecordLink(ctx context.Context, owner string, in pr.LinkInput) (pr.LinkRequest, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, owner); e != nil {
		return pr.LinkRequest{}, e
	}
	author, e := publicNickname(ctx, tx, owner)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	if author == "" || in.TargetUserID == owner {
		return pr.LinkRequest{}, pr.Invalid
	}
	var target string
	e = tx.QueryRow(ctx, `SELECT nickname FROM user_public_nicknames WHERE user_id=$1 AND searchable`, in.TargetUserID).Scan(&target)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.LinkRequest{}, pr.Missing
	}
	if e != nil {
		return pr.LinkRequest{}, e
	}
	var linked *string
	e = tx.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2 FOR UPDATE`, in.GuestID, owner).Scan(&linked)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.LinkRequest{}, pr.Missing
	}
	if e != nil {
		return pr.LinkRequest{}, e
	}
	if linked != nil {
		return pr.LinkRequest{}, pr.Conflict
	}
	blocked, e := playBlocked(ctx, tx, owner, in.TargetUserID)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	if blocked {
		return pr.LinkRequest{}, pr.Missing
	}
	count, digest, e := personalScope(ctx, tx, in.GuestID)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	if count != in.ExpectedRecordCount || digest != in.ExpectedScopeDigest {
		return pr.LinkRequest{}, pr.Conflict
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status='expired' WHERE guest_id=$1 AND status='pending' AND expires_at<=now()`, in.GuestID); e != nil {
		return pr.LinkRequest{}, e
	}
	var existing string
	e = tx.QueryRow(ctx, `SELECT id::text FROM personal_link_requests WHERE guest_id=$1 AND status='pending' AND target_id=$2 AND scope_digest=$3 AND record_count=$4`, in.GuestID, in.TargetUserID, digest, count).Scan(&existing)
	if e == nil {
		r, _, e := linkLoad(ctx, tx, owner, existing, false)
		if e != nil {
			return r, e
		}
		r, e = linkProjection(ctx, tx, owner, r)
		if e != nil {
			return r, e
		}
		return r, tx.Commit(ctx)
	}
	if !errors.Is(e, pgx.ErrNoRows) {
		return pr.LinkRequest{}, e
	}
	previews, e := linkSnapshots(ctx, tx, owner, in.GuestID)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	raw, _ := json.Marshal(previews)
	if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status='revoked' WHERE guest_id=$1 AND status='pending'`, in.GuestID); e != nil {
		return pr.LinkRequest{}, e
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_claims SET status='revoked' WHERE guest_id=$1 AND status='pending'`, in.GuestID); e != nil {
		return pr.LinkRequest{}, e
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_guests SET invite_hash=NULL,invite_expires_at=NULL,invite_generation=invite_generation+1 WHERE id=$1`, in.GuestID); e != nil {
		return pr.LinkRequest{}, e
	}
	id := uuid.NewString()
	_, e = tx.Exec(ctx, `INSERT INTO personal_link_requests(id,owner_id,guest_id,target_id,author_nickname,target_nickname,record_count,scope_digest,previews,status,expires_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,'pending',now()+interval '7 days')`, id, owner, in.GuestID, in.TargetUserID, author, target, count, digest, raw)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	r, _, e := linkLoad(ctx, tx, owner, id, false)
	if e != nil {
		return r, e
	}
	r, e = linkProjection(ctx, tx, owner, r)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func (s *Store) DecideRecordLink(ctx context.Context, viewer, id, action string, in pr.ClaimApproval) (pr.LinkRequest, error) {
	initial, _, e := linkLoad(ctx, s.Pool, viewer, id, false)
	if e != nil {
		return initial, e
	}
	if (action == "cancel" && viewer != initial.OwnerID) || (action != "cancel" && viewer != initial.TargetUserID) {
		return pr.LinkRequest{}, pr.Missing
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, initial.OwnerID); e != nil {
		return pr.LinkRequest{}, e
	}
	var linked *string
	e = tx.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2 FOR UPDATE`, initial.GuestID, initial.OwnerID).Scan(&linked)
	if e != nil {
		return pr.LinkRequest{}, e
	}
	r, _, e := linkLoad(ctx, tx, viewer, id, true)
	if e != nil {
		return r, e
	}
	target := map[string]string{"accept": "accepted", "decline": "declined", "cancel": "revoked"}[action]
	if target == "" {
		return r, pr.Invalid
	}
	if r.Status == target {
		if action == "accept" && (in.ExpectedRecordCount != r.RecordCount || in.ExpectedScopeDigest != r.ScopeDigest) {
			return r, pr.Conflict
		}
		projected, e := linkProjection(ctx, tx, viewer, r)
		if e != nil {
			return r, e
		}
		return projected, tx.Commit(ctx)
	}
	if r.Status != "pending" {
		return r, pr.Conflict
	}
	if action == "accept" {
		if linked != nil || !r.ExpiresAt.After(time.Now()) {
			return r, pr.Conflict
		}
		count, digest, e := personalScope(ctx, tx, r.GuestID)
		if e != nil {
			return r, e
		}
		if count != r.RecordCount || digest != r.ScopeDigest || count != in.ExpectedRecordCount || digest != in.ExpectedScopeDigest {
			return r, pr.Conflict
		}
		if e = linkBlockPeers(ctx, tx, r.OwnerID, r.GuestID, r.TargetUserID); e != nil {
			return r, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_guests SET linked_user_id=$2,invite_hash=NULL,invite_expires_at=NULL WHERE id=$1`, r.GuestID, r.TargetUserID); e != nil {
			return r, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_claims SET status='revoked' WHERE guest_id=$1 AND status='pending'`, r.GuestID); e != nil {
			return r, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status='revoked' WHERE guest_id=$1 AND id<>$2 AND status='pending'`, r.GuestID, id); e != nil {
			return r, e
		}
		if e = carryLinkScoreReviews(ctx, tx, r.GuestID, r.TargetUserID); e != nil {
			return r, e
		}
	} else if action == "decline" {
		if _, e = tx.Exec(ctx, `UPDATE personal_score_requests SET status='withdrawn' WHERE link_request_id=$1 AND requester_id=$2 AND hold_scope='link' AND status IN('open','responded')`, id, viewer); e != nil {
			return r, e
		}
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status=$2 WHERE id=$1`, id, target); e != nil {
		return r, e
	}
	r.Status = target
	r, e = linkProjection(ctx, tx, viewer, r)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
func linkBlockPeers(ctx context.Context, db playReader, owner, guest, target string) error {
	blocked, e := playBlocked(ctx, db, owner, target)
	if e != nil {
		return e
	}
	if blocked {
		return pr.Missing
	}
	rows, e := db.Query(ctx, `SELECT DISTINCT g.linked_user_id::text FROM personal_record_guests own JOIN personal_record_guests peer ON peer.record_id=own.record_id JOIN personal_guests g ON g.id=peer.guest_id WHERE own.guest_id=$1 AND g.linked_user_id IS NOT NULL AND g.linked_user_id<>$2`, guest, target)
	if e != nil {
		return e
	}
	peers := []string{}
	for rows.Next() {
		var p string
		if e = rows.Scan(&p); e != nil {
			rows.Close()
			return e
		}
		peers = append(peers, p)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return e
	}
	for _, p := range peers {
		blocked, e = playBlocked(ctx, db, p, target)
		if e != nil {
			return e
		}
		if blocked {
			return pr.Missing
		}
	}
	return nil
}

// Carry the recipient's unresolved review regardless of which mutually-consented
// identity route completes, including code reissue after a nickname request.
func carryLinkScoreReviews(ctx context.Context, tx pgx.Tx, guest, target string) error {
	_, e := tx.Exec(ctx, `UPDATE personal_score_requests s SET hold_scope='record' FROM personal_link_requests l WHERE s.link_request_id=l.id AND l.guest_id=$1 AND l.target_id=$2 AND s.requester_id=$2 AND s.status IN('open','responded') AND s.record_id IN(SELECT record_id FROM personal_record_guests WHERE guest_id=$1)`, guest, target)
	return e
}
