package store

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/capture"
)

const BucketOriginalVideos = "original-videos"

var ErrCaptureConflict = errors.New("capture or session metadata conflicts with existing recording")

type CaptureRecord struct {
	CaptureID      string          `json:"capture_id"`
	SessionID      string          `json:"session_id"`
	Status         string          `json:"status"`
	Metadata       json.RawMessage `json:"metadata"`
	StoredAt       time.Time       `json:"stored_at"`
	MetadataSHA256 string          `json:"-"`
	Bucket         string          `json:"-"`
	ObjectKey      string          `json:"-"`
}

type CaptureInput struct {
	OwnerID        string
	Manifest       *capture.Manifest
	Metadata       json.RawMessage
	MetadataSHA256 string
	Bucket         string
	ObjectKey      string
}

// CreateCapture publishes a recording only after its immutable source object exists.
// Session locks serialize activity checks. A unique owner/capture key handles concurrent
// submissions across different sessions without permitting either request to overwrite bytes.
func (s *Store) CreateCapture(ctx context.Context, in CaptureInput) (*CaptureRecord, bool, error) {
	tx, err := s.Pool.Begin(ctx)
	if err != nil {
		return nil, false, err
	}
	defer tx.Rollback(ctx)
	m := in.Manifest
	_, err = tx.Exec(ctx, `INSERT INTO capture_sessions(user_id,session_id,sport,movement)
        VALUES($1::uuid,$2::uuid,$3,$4) ON CONFLICT(user_id,session_id) DO NOTHING`, in.OwnerID, m.SessionID, m.Activity.Sport, m.Activity.Movement)
	if err != nil {
		return nil, false, err
	}
	var sport, movement string
	err = tx.QueryRow(ctx, `SELECT sport,movement FROM capture_sessions WHERE user_id=$1::uuid AND session_id=$2::uuid FOR UPDATE`, in.OwnerID, m.SessionID).Scan(&sport, &movement)
	if err != nil {
		return nil, false, err
	}
	if sport != m.Activity.Sport || movement != m.Activity.Movement {
		return nil, false, ErrCaptureConflict
	}
	tag, err := tx.Exec(ctx, `INSERT INTO video_captures(user_id,capture_id,session_id,metadata,metadata_sha256,video_sha256,video_bytes,bucket,object_key)
        VALUES($1::uuid,$2::uuid,$3::uuid,$4::jsonb,$5,$6,$7,$8,$9)
        ON CONFLICT(user_id,capture_id) DO NOTHING`, in.OwnerID, m.CaptureID, m.SessionID, string(in.Metadata), in.MetadataSHA256, m.Video.SHA256, m.Video.SizeBytes, in.Bucket, in.ObjectKey)
	if err != nil {
		return nil, false, err
	}
	row := tx.QueryRow(ctx, captureSelect+` WHERE user_id=$1::uuid AND capture_id=$2::uuid`, in.OwnerID, m.CaptureID)
	rec, err := scanCapture(row)
	if err != nil {
		return nil, false, err
	}
	if rec.MetadataSHA256 != in.MetadataSHA256 {
		return nil, false, ErrCaptureConflict
	}
	if err := tx.Commit(ctx); err != nil {
		return nil, false, err
	}
	return rec, tag.RowsAffected() == 1, nil
}

const captureSelect = `SELECT capture_id::text,session_id::text,metadata,metadata_sha256,bucket,object_key,stored_at FROM video_captures`

func scanCapture(row pgx.Row) (*CaptureRecord, error) {
	rec := &CaptureRecord{Status: "stored"}
	if err := row.Scan(&rec.CaptureID, &rec.SessionID, &rec.Metadata, &rec.MetadataSHA256, &rec.Bucket, &rec.ObjectKey, &rec.StoredAt); err != nil {
		return nil, err
	}
	return rec, nil
}

func (s *Store) GetCapture(ctx context.Context, ownerID, captureID string) (*CaptureRecord, error) {
	rec, err := scanCapture(s.Pool.QueryRow(ctx, captureSelect+` WHERE user_id=$1::uuid AND capture_id=$2::uuid`, ownerID, captureID))
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	return rec, err
}

// ListCaptures bounds response size; callers can filter by a shared session UUID.
func (s *Store) ListCaptures(ctx context.Context, ownerID, sessionID string) ([]CaptureRecord, error) {
	rows, err := s.Pool.Query(ctx, captureSelect+` WHERE user_id=$1::uuid AND ($2='' OR session_id=NULLIF($2,'')::uuid) ORDER BY stored_at DESC,capture_id LIMIT 201`, ownerID, sessionID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []CaptureRecord{}
	for rows.Next() {
		rec, err := scanCapture(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, *rec)
	}
	return out, rows.Err()
}
