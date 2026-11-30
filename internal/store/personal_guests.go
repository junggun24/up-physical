package store

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"strconv"
	"time"
)

func personalText(v string, max int) bool { return matchplay.Text(v, 0, max) }
func personalScope(ctx context.Context, db playReader, id string) (int, string, error) {
	var n int
	var raw []byte
	e := db.QueryRow(ctx, `SELECT count(*)::int,COALESCE(jsonb_agg(jsonb_build_array(r.id::text,r.revision) ORDER BY r.id),'[]'::jsonb) FROM personal_record_guests rg JOIN personal_records r ON r.id=rg.record_id WHERE rg.guest_id=$1`, id).Scan(&n, &raw)
	if e != nil {
		return 0, "", e
	}
	h := sha256.Sum256(raw)
	return n, hex.EncodeToString(h[:]), nil
}
func (s *Store) personalGuest(ctx context.Context, db playReader, owner, id string) (pr.Guest, error) {
	var g pr.Guest
	var linked *string
	e := db.QueryRow(ctx, `SELECT id::text,alias,linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2`, id, owner).Scan(&g.ID, &g.Alias, &linked)
	if errors.Is(e, pgx.ErrNoRows) {
		return g, pr.Missing
	}
	if e != nil {
		return g, e
	}
	if linked != nil {
		g.LinkedUserID = *linked
	}
	g.RecordCount, g.ScopeDigest, e = personalScope(ctx, db, id)
	if e != nil {
		return g, e
	}
	g.Claims = []pr.Claim{}
	rows, e := db.Query(ctx, `SELECT c.id::text,c.claimant_id::text,c.display_name,c.status,u.external_id FROM personal_claims c JOIN users u ON u.id=c.claimant_id WHERE c.guest_id=$1 ORDER BY c.created_at DESC LIMIT 20`, id)
	if e != nil {
		return g, e
	}
	defer rows.Close()
	for rows.Next() {
		var c pr.Claim
		var external string
		if e = rows.Scan(&c.ID, &c.ClaimantUserID, &c.ClaimantDisplayName, &c.Status, &external); e != nil {
			return g, e
		}
		c.RecordCount = g.RecordCount
		c.ClaimantKakaoEligible = personalKakaoExternal(external, s.OfficialKakaoAppID)
		g.Claims = append(g.Claims, c)
	}
	return g, rows.Err()
}
func personalKakaoExternal(external string, app int64) bool {
	if app <= 0 {
		return false
	}
	prefix := "kakao:" + strconv.FormatInt(app, 10) + ":"
	if len(external) <= len(prefix) || external[:len(prefix)] != prefix {
		return false
	}
	id, e := strconv.ParseInt(external[len(prefix):], 10, 64)
	return e == nil && id > 0 && strconv.FormatInt(id, 10) == external[len(prefix):]
}
func personalKakaoUsers(ctx context.Context, db playReader, app int64, users []string) error {
	if app <= 0 {
		return pr.Ineligible
	}
	for _, u := range users {
		var external string
		e := db.QueryRow(ctx, `SELECT external_id FROM users WHERE id=$1`, u).Scan(&external)
		if e != nil {
			return pr.Ineligible
		}
		if !personalKakaoExternal(external, app) {
			return pr.Ineligible
		}
	}
	return nil
}
func (s *Store) PersonalGuests(ctx context.Context, owner string) ([]pr.Guest, error) {
	rows, e := s.Pool.Query(ctx, `SELECT id::text FROM personal_guests WHERE owner_id=$1 ORDER BY created_at DESC LIMIT 200`, owner)
	if e != nil {
		return nil, e
	}
	ids := []string{}
	for rows.Next() {
		var id string
		if e = rows.Scan(&id); e != nil {
			rows.Close()
			return nil, e
		}
		ids = append(ids, id)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return nil, e
	}
	out := []pr.Guest{}
	for _, id := range ids {
		g, e := s.personalGuest(ctx, s.Pool, owner, id)
		if e != nil {
			return nil, e
		}
		out = append(out, g)
	}
	return out, nil
}
func (s *Store) PutPersonalGuest(ctx context.Context, owner, id, alias string) (pr.Guest, error) {
	if !personalText(alias, 40) {
		return pr.Guest{}, pr.Invalid
	}
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Guest{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, owner); e != nil {
		return pr.Guest{}, e
	}
	var existingOwner string
	e = tx.QueryRow(ctx, `SELECT owner_id::text FROM personal_guests WHERE id=$1 FOR UPDATE`, id).Scan(&existingOwner)
	if e != nil && !errors.Is(e, pgx.ErrNoRows) {
		return pr.Guest{}, e
	}
	if e == nil && existingOwner != owner {
		return pr.Guest{}, pr.Missing
	}
	if errors.Is(e, pgx.ErrNoRows) {
		var count int
		if e = tx.QueryRow(ctx, `SELECT count(*) FROM personal_guests WHERE owner_id=$1`, owner).Scan(&count); e != nil {
			return pr.Guest{}, e
		}
		if count >= 200 {
			return pr.Guest{}, pr.Conflict
		}
	}
	_, e = tx.Exec(ctx, `INSERT INTO personal_guests(id,owner_id,alias) VALUES($1,$2,$3) ON CONFLICT(id) DO UPDATE SET alias=EXCLUDED.alias`, id, owner, alias)
	if e != nil {
		return pr.Guest{}, e
	}
	g, e := s.personalGuest(ctx, tx, owner, id)
	if e != nil {
		return g, e
	}
	return g, tx.Commit(ctx)
}
func (s *Store) CreatePersonalInvite(ctx context.Context, owner, id string) (pr.Invite, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Invite{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, owner); e != nil {
		return pr.Invite{}, e
	}
	var linked *string
	e = tx.QueryRow(ctx, `SELECT linked_user_id::text FROM personal_guests WHERE id=$1 AND owner_id=$2 FOR UPDATE`, id, owner).Scan(&linked)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Invite{}, pr.Missing
	}
	if e != nil {
		return pr.Invite{}, e
	}
	if linked != nil {
		return pr.Invite{}, pr.Conflict
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status='revoked' WHERE guest_id=$1 AND status='pending'`, id); e != nil {
		return pr.Invite{}, e
	}
	raw := make([]byte, 32)
	if _, e = rand.Read(raw); e != nil {
		return pr.Invite{}, e
	}
	code := base64.RawURLEncoding.EncodeToString(raw)
	hash := sha256.Sum256([]byte(code))
	expires := time.Now().UTC().Add(7 * 24 * time.Hour)
	if _, e = tx.Exec(ctx, `UPDATE personal_guests SET invite_hash=$2,invite_expires_at=$3,invite_generation=invite_generation+1 WHERE id=$1`, id, hex.EncodeToString(hash[:]), expires); e != nil {
		return pr.Invite{}, e
	}
	if _, e = tx.Exec(ctx, `UPDATE personal_claims SET status='revoked' WHERE guest_id=$1 AND status='pending'`, id); e != nil {
		return pr.Invite{}, e
	}
	count, _, e := personalScope(ctx, tx, id)
	if e != nil {
		return pr.Invite{}, e
	}
	return pr.Invite{Code: code, ExpiresAt: expires, RecordCount: count}, tx.Commit(ctx)
}
func (s *Store) RequestPersonalClaim(ctx context.Context, viewer string, in pr.ClaimInput) (pr.Claim, error) {
	raw, e := base64.RawURLEncoding.Strict().DecodeString(in.Code)
	if e != nil || len(raw) != 32 || len(in.Code) != 43 || !personalText(in.DisplayName, 40) {
		return pr.Claim{}, pr.Invalid
	}
	hash := sha256.Sum256([]byte(in.Code))
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Claim{}, e
	}
	defer tx.Rollback(ctx)
	var gid, owner string
	var linked *string
	var gen int
	var expiry time.Time
	e = tx.QueryRow(ctx, `SELECT id::text,owner_id::text,linked_user_id::text,invite_generation,invite_expires_at FROM personal_guests WHERE invite_hash=$1 FOR UPDATE`, hex.EncodeToString(hash[:])).Scan(&gid, &owner, &linked, &gen, &expiry)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Claim{}, pr.Missing
	}
	if e != nil {
		return pr.Claim{}, e
	}
	if linked != nil || !expiry.After(time.Now()) {
		return pr.Claim{}, pr.Conflict
	}
	if owner == viewer {
		return pr.Claim{}, pr.Invalid
	}
	blocked, e := playBlocked(ctx, tx, owner, viewer)
	if e != nil {
		return pr.Claim{}, e
	}
	if blocked {
		return pr.Claim{}, pr.Missing
	}
	name := matchplay.Name(in.DisplayName, viewer)
	var c pr.Claim
	c.RecordCount, _, e = personalScope(ctx, tx, gid)
	if e != nil {
		return c, e
	}
	var claimant, previousName string
	e = tx.QueryRow(ctx, `SELECT id::text,claimant_id::text,display_name,status FROM personal_claims WHERE guest_id=$1 AND generation=$2 AND status='pending'`, gid, gen).Scan(&c.ID, &claimant, &previousName, &c.Status)
	if e == nil {
		if claimant != viewer || previousName != name {
			return c, pr.Conflict
		}
		return c, tx.Commit(ctx)
	}
	if !errors.Is(e, pgx.ErrNoRows) {
		return c, e
	}
	c.ID = uuid.NewString()
	c.Status = "pending"
	_, e = tx.Exec(ctx, `INSERT INTO personal_claims(id,guest_id,claimant_id,display_name,generation,status) VALUES($1,$2,$3,$4,$5,'pending')`, c.ID, gid, viewer, name, gen)
	if e != nil {
		return c, e
	}
	return c, tx.Commit(ctx)
}
func (s *Store) DecidePersonalClaim(ctx context.Context, owner, gid, cid string, in pr.ClaimApproval, approve bool) (pr.Guest, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return pr.Guest{}, e
	}
	defer tx.Rollback(ctx)
	if e = personalOwnerLock(ctx, tx, owner); e != nil {
		return pr.Guest{}, e
	}
	var linked *string
	var gen int
	var expiry *time.Time
	e = tx.QueryRow(ctx, `SELECT linked_user_id::text,invite_generation,invite_expires_at FROM personal_guests WHERE id=$1 AND owner_id=$2 FOR UPDATE`, gid, owner).Scan(&linked, &gen, &expiry)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Guest{}, pr.Missing
	}
	if e != nil {
		return pr.Guest{}, e
	}
	var claimant, status, approvedDigest string
	var cgen, approvedCount int
	e = tx.QueryRow(ctx, `SELECT claimant_id::text,status,generation,approved_scope_digest,approved_record_count FROM personal_claims WHERE id=$1 AND guest_id=$2 FOR UPDATE`, cid, gid).Scan(&claimant, &status, &cgen, &approvedDigest, &approvedCount)
	if errors.Is(e, pgx.ErrNoRows) {
		return pr.Guest{}, pr.Missing
	}
	if e != nil {
		return pr.Guest{}, e
	}
	if status == "approved" && approve && linked != nil && *linked == claimant {
		if in.ExpectedRecordCount != approvedCount || in.ExpectedScopeDigest != approvedDigest {
			return pr.Guest{}, pr.Conflict
		}
		g, e := s.personalGuest(ctx, tx, owner, gid)
		if e != nil {
			return g, e
		}
		return g, tx.Commit(ctx)
	}
	if status == "rejected" && !approve {
		g, e := s.personalGuest(ctx, tx, owner, gid)
		if e != nil {
			return g, e
		}
		return g, tx.Commit(ctx)
	}
	if status != "pending" || cgen != gen || linked != nil || expiry == nil || !expiry.After(time.Now()) {
		return pr.Guest{}, pr.Conflict
	}
	if approve {
		count, digest, e := personalScope(ctx, tx, gid)
		if e != nil {
			return pr.Guest{}, e
		}
		if in.ExpectedRecordCount != count || in.ExpectedScopeDigest != digest {
			return pr.Guest{}, pr.Conflict
		}
		blocked, e := playBlocked(ctx, tx, owner, claimant)
		if e != nil {
			return pr.Guest{}, e
		}
		if blocked {
			return pr.Guest{}, pr.Missing
		}
		// Existing linked participants in affected records may not be newly connected
		// across a block. Existing confirmed records never contain unlinked guests.
		rows, e := tx.Query(ctx, `SELECT DISTINCT g.linked_user_id::text FROM personal_record_guests refs JOIN personal_record_guests peers ON peers.record_id=refs.record_id JOIN personal_guests g ON g.id=peers.guest_id WHERE refs.guest_id=$1 AND g.linked_user_id IS NOT NULL AND g.linked_user_id<>$2`, gid, claimant)
		if e != nil {
			return pr.Guest{}, e
		}
		peers := []string{}
		for rows.Next() {
			var p string
			if e = rows.Scan(&p); e != nil {
				rows.Close()
				return pr.Guest{}, e
			}
			peers = append(peers, p)
		}
		e = rows.Err()
		rows.Close()
		if e != nil {
			return pr.Guest{}, e
		}
		for _, p := range peers {
			blocked, e = playBlocked(ctx, tx, p, claimant)
			if e != nil {
				return pr.Guest{}, e
			}
			if blocked {
				return pr.Guest{}, pr.Missing
			}
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_link_requests SET status='revoked' WHERE guest_id=$1 AND status='pending'`, gid); e != nil {
			return pr.Guest{}, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_guests SET linked_user_id=$2,invite_hash=NULL,invite_expires_at=NULL WHERE id=$1`, gid, claimant); e != nil {
			return pr.Guest{}, e
		}
		if e = carryLinkScoreReviews(ctx, tx, gid, claimant); e != nil {
			return pr.Guest{}, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_claims SET status='approved',approved_scope_digest=$2,approved_record_count=$3 WHERE id=$1`, cid, digest, count); e != nil {
			return pr.Guest{}, e
		}
		if _, e = tx.Exec(ctx, `UPDATE personal_proposals SET status='superseded' WHERE status='pending' AND record_id IN(SELECT record_id FROM personal_record_guests WHERE guest_id=$1)`, gid); e != nil {
			return pr.Guest{}, e
		}
	} else {
		if _, e = tx.Exec(ctx, `UPDATE personal_claims SET status='rejected' WHERE id=$1`, cid); e != nil {
			return pr.Guest{}, e
		}
	}
	g, e := s.personalGuest(ctx, tx, owner, gid)
	if e != nil {
		return g, e
	}
	return g, tx.Commit(ctx)
}
