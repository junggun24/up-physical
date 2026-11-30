package store

import (
	"context"
	"errors"
	"github.com/jackc/pgx/v5"
	pr "github.com/upphysical/backend/internal/personalrecords"
)

func personalHoldState(ctx context.Context, db playReader, id, viewer string) (int, bool, error) {
	var n int
	var mine bool
	e := db.QueryRow(ctx, `WITH h AS(SELECT user_id FROM personal_review_holds WHERE record_id=$1 AND active UNION SELECT requester_id FROM personal_score_requests WHERE record_id=$1 AND hold_scope='record' AND status IN('open','responded')) SELECT count(*)::int,COALESCE(bool_or(user_id=$2::uuid),false) FROM h`, id, viewer).Scan(&n, &mine)
	return n, mine, e
}
func personalStartHold(ctx context.Context, tx pgx.Tx, id, user string) error {
	if _, e := tx.Exec(ctx, `INSERT INTO personal_review_holds(record_id,user_id,active) VALUES($1,$2,true) ON CONFLICT(record_id,user_id) DO UPDATE SET active=true`, id, user); e != nil {
		return e
	}
	_, e := tx.Exec(ctx, `UPDATE personal_proposals SET status='superseded' WHERE record_id=$1 AND status='pending'`, id)
	return e
}
func personalClearOwnHold(ctx context.Context, tx pgx.Tx, id, user, status string) error {
	if _, e := tx.Exec(ctx, `UPDATE personal_review_holds SET active=false WHERE record_id=$1 AND user_id=$2`, id, user); e != nil {
		return e
	}
	_, e := tx.Exec(ctx, `UPDATE personal_score_requests SET status=$3 WHERE record_id=$1 AND requester_id=$2 AND hold_scope='record' AND status IN('open','responded')`, id, user, status)
	return e
}
func (s *Store) WithdrawPersonalReviewHold(ctx context.Context, viewer, id string) (pr.Record, error) {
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
	if e = personalClearOwnHold(ctx, tx, id, viewer, "withdrawn"); e != nil {
		return r, e
	}
	r, e = personalDetails(ctx, tx, viewer, id)
	if e != nil {
		return r, e
	}
	return r, tx.Commit(ctx)
}
