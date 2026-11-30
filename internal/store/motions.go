package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/jackc/pgx/v5"
)

var ErrMotionConflict = errors.New("motion conflict")
var ErrMotionMissing = errors.New("motion missing")

type MotionSummary struct {
	CaptureID  string `json:"capture_id"`
	DurationUS int64  `json:"duration_us"`
}

func (s *Store) PutMotionIndex(ctx context.Context, owner, id string, data json.RawMessage, count int, duration int64) error {
	tag, err := s.Pool.Exec(ctx, `INSERT INTO avatar_motions (owner_id,capture_id,pose_index,expected_chunks,duration_us) VALUES ($1,$2,$3,$4,$5)
 ON CONFLICT(owner_id,capture_id) DO UPDATE SET capture_id=EXCLUDED.capture_id WHERE avatar_motions.pose_index=EXCLUDED.pose_index`, owner, id, data, count, duration)
	if err == nil && tag.RowsAffected() == 0 {
		return ErrMotionConflict
	}
	return err
}
func (s *Store) MotionIndex(ctx context.Context, owner, id string, ready bool) (json.RawMessage, error) {
	var raw json.RawMessage
	err := s.Pool.QueryRow(ctx, `SELECT pose_index FROM avatar_motions WHERE owner_id=$1 AND capture_id=$2 AND (NOT $3 OR ready)`, owner, id, ready).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrMotionMissing
	}
	return raw, err
}
func (s *Store) PutMotionChunk(ctx context.Context, owner, id string, n int, data json.RawMessage, detected bool) error {
	tag, err := s.Pool.Exec(ctx, `INSERT INTO avatar_motion_chunks (owner_id,capture_id,ordinal,pose_chunk,observed) VALUES ($1,$2,$3,$4,$5)
 ON CONFLICT(owner_id,capture_id,ordinal) DO UPDATE SET ordinal=EXCLUDED.ordinal WHERE avatar_motion_chunks.pose_chunk=EXCLUDED.pose_chunk`, owner, id, n, data, detected)
	if err == nil && tag.RowsAffected() == 0 {
		return ErrMotionConflict
	}
	return err
}
func (s *Store) CompleteMotion(ctx context.Context, owner, id string) error {
	// Validated ordinals are unique and within the immutable index. Publication is a single atomic update.
	tag, err := s.Pool.Exec(ctx, `UPDATE avatar_motions m SET ready=true WHERE owner_id=$1 AND capture_id=$2 AND (ready OR
 (SELECT count(*)=m.expected_chunks AND bool_or(c.observed) FROM avatar_motion_chunks c WHERE c.owner_id=m.owner_id AND c.capture_id=m.capture_id))`, owner, id)
	if err != nil || tag.RowsAffected() > 0 {
		return err
	}
	var exists bool
	err = s.Pool.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM avatar_motions WHERE owner_id=$1 AND capture_id=$2)`, owner, id).Scan(&exists)
	if err != nil {
		return err
	}
	if !exists {
		return ErrMotionMissing
	}
	return ErrMotionConflict
}
func (s *Store) MotionChunk(ctx context.Context, owner, id string, n int) (json.RawMessage, error) {
	var raw json.RawMessage
	err := s.Pool.QueryRow(ctx, `SELECT c.pose_chunk FROM avatar_motion_chunks c JOIN avatar_motions m USING(owner_id,capture_id) WHERE owner_id=$1 AND capture_id=$2 AND ordinal=$3 AND m.ready`, owner, id, n).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrMotionMissing
	}
	return raw, err
}
func (s *Store) ListMotions(ctx context.Context, owner string) ([]MotionSummary, error) {
	rows, err := s.Pool.Query(ctx, `SELECT capture_id::text,duration_us FROM avatar_motions WHERE owner_id=$1 AND ready ORDER BY created_at DESC,capture_id LIMIT 100`, owner)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	items := []MotionSummary{}
	for rows.Next() {
		var item MotionSummary
		if err := rows.Scan(&item.CaptureID, &item.DurationUS); err != nil {
			return nil, err
		}
		items = append(items, item)
	}
	return items, rows.Err()
}
