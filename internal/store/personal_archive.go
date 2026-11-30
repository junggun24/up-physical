package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/jackc/pgx/v5"
	pr "github.com/upphysical/backend/internal/personalrecords"
)

func personalPrivateFields(ctx context.Context, db playReader, viewer string, r *pr.Record) error {
	if e := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM personal_record_hidden WHERE record_id=$1 AND user_id=$2)`, r.ID, viewer).Scan(&r.Hidden); e != nil {
		return e
	}
	var o pr.Overlay
	var sets []byte
	e := db.QueryRow(ctx, `SELECT revision,sets,note FROM personal_record_overlays WHERE record_id=$1 AND user_id=$2`, r.ID, viewer).Scan(&o.Revision, &sets, &o.Note)
	if errors.Is(e, pgx.ErrNoRows) {
		return nil
	}
	if e != nil {
		return e
	}
	if json.Unmarshal(sets, &o.Sets) != nil {
		return pr.Conflict
	}
	r.PersonalOverlay = &o
	return nil
}
func personalArchiveLoad(ctx context.Context, db playReader, viewer, id string) (pr.Record, error) {
	var r pr.Record
	var raw []byte
	e := db.QueryRow(ctx, `SELECT snapshot FROM personal_record_archives WHERE record_id=$1 AND user_id=$2`, id, viewer).Scan(&raw)
	if errors.Is(e, pgx.ErrNoRows) {
		return r, pr.Missing
	}
	if e != nil {
		return r, e
	}
	if json.Unmarshal(raw, &r) != nil {
		return r, pr.Conflict
	}
	r.Archived = true
	return r, nil
}
func personalResolved(ctx context.Context, db playReader, owner string, participants []pr.Participant) (map[string]bool, error) {
	out := map[string]bool{}
	for _, p := range participants {
		if p.UserID != "" {
			out[p.UserID] = true
		}
		if p.GuestID != "" {
			var linked *string
			if e := db.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2`, p.GuestID, owner).Scan(&linked); e != nil {
				return nil, e
			}
			if linked != nil {
				out[*linked] = true
			}
		}
	}
	return out, nil
}

// Only approved guests removed by an unconfirmed canonical edit receive a
// sanitized last-visible snapshot. This does not retain current participation,
// expose later proposals/teams, or grant official voting rights.
func personalArchiveRemoved(ctx context.Context, tx pgx.Tx, old pr.Record, next pr.Input) error {
	nextUsers, e := personalResolved(ctx, tx, old.OwnerID, next.Participants)
	if e != nil {
		return e
	}
	oldUsers, e := personalResolved(ctx, tx, old.OwnerID, old.Participants)
	if e != nil {
		return e
	}
	for viewer := range oldUsers {
		if viewer == old.OwnerID || nextUsers[viewer] {
			continue
		}
		projection := pr.Record{ID: old.ID, Revision: old.Revision, Archived: true, Input: pr.Input{Mode: old.Mode, PlayedAt: old.PlayedAt, Region: old.Region, Court: old.Court, Note: "", Sets: old.Sets, Participants: []pr.Participant{}}}
		for _, p := range old.Participants {
			clean := pr.Participant{Team: p.Team}
			if p.UserID == viewer {
				clean.UserID = viewer
			}
			if p.GuestID != "" {
				var linked *string
				if e = tx.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1`, p.GuestID).Scan(&linked); e != nil {
					return e
				}
				if linked != nil && *linked == viewer {
					clean.UserID = viewer
				}
			}
			projection.Participants = append(projection.Participants, clean)
		}
		raw, e := json.Marshal(projection)
		if e != nil {
			return e
		}
		if _, e = tx.Exec(ctx, `INSERT INTO personal_record_archives(record_id,user_id,snapshot) VALUES($1,$2,$3) ON CONFLICT(record_id,user_id) DO UPDATE SET snapshot=EXCLUDED.snapshot`, old.ID, viewer, raw); e != nil {
			return e
		}
	}
	return nil
}
