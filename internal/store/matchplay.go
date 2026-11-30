package store

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/matchplay"
	"reflect"
)

type playReader interface {
	QueryRow(context.Context, string, ...any) pgx.Row
	Query(context.Context, string, ...any) (pgx.Rows, error)
}

const playPublicVisible = `NOT EXISTS(SELECT 1 FROM community_blocks b WHERE (b.owner_id=$1 AND b.user_id=m.host_id) OR (b.owner_id=m.host_id AND b.user_id=$1))
 AND NOT EXISTS(SELECT 1 FROM play_members member JOIN community_blocks b ON ((b.owner_id=$1 AND b.user_id=member.user_id) OR (b.owner_id=member.user_id AND b.user_id=$1)) WHERE member.meeting_id=m.id AND member.state='accepted')`

// Blocking prevents new contact, but must not remove a participant's own agreed
// record or ability to reject a pending score. No email/contact data is returned.
const playVisible = `(EXISTS(SELECT 1 FROM play_members own WHERE own.meeting_id=m.id AND own.user_id=$1 AND own.accepted_at IS NOT NULL) OR (` + playPublicVisible + `))`
const playColumns = `m.id::text,m.host_id::text,m.region,m.mode,m.title,m.court,m.starts_at,m.created_at,m.status,
 (SELECT count(*) FROM play_members p WHERE p.meeting_id=m.id AND p.state='accepted'),
 COALESCE((SELECT state FROM play_members p WHERE p.meeting_id=m.id AND p.user_id=$1),''),
 EXISTS(SELECT 1 FROM play_members p WHERE p.meeting_id=m.id AND p.user_id=$1 AND p.accepted_at IS NOT NULL)`

func scanPlayMeeting(row pgx.Row, viewer string) (matchplay.Meeting, error) {
	var m matchplay.Meeting
	e := row.Scan(&m.ID, &m.HostID, &m.Region, &m.Mode, &m.Title, &m.Court, &m.StartsAt, &m.CreatedAt, &m.Status, &m.Accepted, &m.OwnState, &m.WasParticipant)
	if errors.Is(e, pgx.ErrNoRows) {
		return m, matchplay.Missing
	}
	m.Own = m.HostID == viewer
	m.Capacity = matchplay.Capacity(m.Mode)
	return m, e
}
func loadPlayMeeting(ctx context.Context, db playReader, viewer, id string, lock bool) (matchplay.Meeting, error) {
	query := `SELECT ` + playColumns + ` FROM play_meetings m WHERE m.id=$2 AND ` + playVisible
	if lock {
		query += ` FOR UPDATE OF m`
	}
	return scanPlayMeeting(db.QueryRow(ctx, query, viewer, id), viewer)
}
func playFrozen(ctx context.Context, db playReader, id string) (bool, error) {
	var frozen bool
	e := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM play_results WHERE meeting_id=$1 AND status IN ('pending','confirmed'))`, id).Scan(&frozen)
	return frozen, e
}
func playMember(ctx context.Context, db playReader, meeting, user string) (string, error) {
	var state string
	e := db.QueryRow(ctx, `SELECT state FROM play_members WHERE meeting_id=$1 AND user_id=$2`, meeting, user).Scan(&state)
	if errors.Is(e, pgx.ErrNoRows) {
		return "", nil
	}
	return state, e
}
func playBlocked(ctx context.Context, db playReader, a, b string) (bool, error) {
	var blocked bool
	e := db.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM community_blocks WHERE (owner_id=$1 AND user_id=$2) OR(owner_id=$2 AND user_id=$1))`, a, b).Scan(&blocked)
	return blocked, e
}

func (s *Store) PlayMeeting(ctx context.Context, viewer, id string) (matchplay.Meeting, error) {
	return playMeetingDetails(ctx, s.Pool, viewer, id)
}
func playMeetingDetails(ctx context.Context, db playReader, viewer, id string) (matchplay.Meeting, error) {
	m, e := loadPlayMeeting(ctx, db, viewer, id, false)
	if e != nil {
		return m, e
	}
	rows, e := db.Query(ctx, `SELECT p.user_id::text,p.display_name,p.state FROM play_members p WHERE meeting_id=$2 AND(p.state='accepted' OR p.user_id=$1 OR $3) ORDER BY p.created_at,p.user_id`, viewer, id, m.Own)
	if e != nil {
		return m, e
	}
	m.Members = []matchplay.Member{}
	for rows.Next() {
		var p matchplay.Member
		if e = rows.Scan(&p.UserID, &p.DisplayName, &p.State); e != nil {
			rows.Close()
			return m, e
		}
		m.Members = append(m.Members, p)
	}
	e = rows.Err()
	rows.Close()
	if e != nil {
		return m, e
	}
	var resultID string
	e = db.QueryRow(ctx, `SELECT id::text FROM play_results WHERE meeting_id=$1 ORDER BY created_at DESC,id DESC LIMIT 1`, id).Scan(&resultID)
	if errors.Is(e, pgx.ErrNoRows) {
		return m, nil
	}
	if e != nil {
		return m, e
	}
	// Result teams and confirmations are participant-only. Public recruitment never reveals score proposals.
	if !m.WasParticipant {
		return m, nil
	}
	result, e := loadPlayResult(ctx, db, resultID)
	if e == nil && (containsPlayUser(result.TeamA, viewer) || containsPlayUser(result.TeamB, viewer)) {
		var held int
		var mine bool
		if lookupErr := db.QueryRow(ctx, `SELECT count(*)::int,COALESCE(bool_or(user_id=$2::uuid),false) FROM play_review_holds WHERE meeting_id=$1 AND active`, id, viewer).Scan(&held, &mine); lookupErr != nil {
			return m, lookupErr
		}
		result.OnHold = held > 0 && result.Status == "pending"
		result.MyHoldActive = mine
		m.Result = &result
		var recordID string
		lookup := db.QueryRow(ctx, `SELECT id::text FROM personal_records WHERE legacy_meeting_id=$1`, id).Scan(&recordID)
		if lookup == nil {
			m.SourceRecordID = recordID
			record, detailErr := personalDetails(ctx, db, viewer, recordID)
			if detailErr != nil {
				return m, detailErr
			}
			if record.Confirmed != nil {
				m.OfficialCorrection = &matchplay.OfficialCorrection{Version: record.Confirmed.Version, Sets: record.Confirmed.Sets, Delta: record.Confirmed.Delta, Pending: record.Proposal != nil && record.Proposal.Status == "pending"}
			}
		} else if !errors.Is(lookup, pgx.ErrNoRows) {
			return m, lookup
		}
	}
	return m, e
}

func containsPlayUser(team []string, user string) bool {
	for _, id := range team {
		if id == user {
			return true
		}
	}
	return false
}

func (s *Store) CreatePlayMeeting(ctx context.Context, owner, id string, in matchplay.MeetingInput) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	var found string
	e = tx.QueryRow(ctx, `INSERT INTO play_meetings AS m(id,host_id,region,mode,title,court,starts_at) VALUES($1,$2,$3,$4,$5,$6,$7)
 ON CONFLICT(id) DO UPDATE SET id=EXCLUDED.id WHERE m.host_id=EXCLUDED.host_id AND m.region=EXCLUDED.region AND m.mode=EXCLUDED.mode AND m.title=EXCLUDED.title AND m.court=EXCLUDED.court AND m.starts_at=EXCLUDED.starts_at RETURNING id::text`, id, owner, in.Region, in.Mode, in.Title, in.Court, in.StartsAt).Scan(&found)
	if errors.Is(e, pgx.ErrNoRows) {
		return matchplay.Meeting{}, matchplay.Conflict
	}
	if e != nil {
		return matchplay.Meeting{}, e
	}
	_, e = tx.Exec(ctx, `INSERT INTO play_members(meeting_id,user_id,display_name,state,accepted_at) VALUES($1,$2,$3,'accepted',now()) ON CONFLICT DO NOTHING`, id, owner, matchplay.Name(in.DisplayName, owner))
	if e != nil {
		return matchplay.Meeting{}, e
	}
	m, e := playMeetingDetails(ctx, tx, owner, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) ListPlayMeetings(ctx context.Context, viewer string, q matchplay.Query) (matchplay.MeetingPage, error) {
	var cursor any
	if q.BeforeID != "" {
		cursor = q.BeforeID
	}
	rows, e := s.Pool.Query(ctx, `SELECT `+playColumns+` FROM play_meetings m WHERE (($4 AND `+playVisible+`) OR (NOT $4 AND `+playPublicVisible+`)) AND m.region=$2 AND m.mode=$3
 AND ((NOT $4 AND m.status='open') OR ($4 AND EXISTS(SELECT 1 FROM play_members p WHERE p.meeting_id=m.id AND p.user_id=$1)))
 AND (NOT $5 OR(m.created_at,m.id)<($6::timestamptz,$7::uuid)) ORDER BY m.created_at DESC,m.id DESC LIMIT $8`, viewer, q.Region, q.Mode, q.Mine, q.BeforeID != "", q.BeforeTime, cursor, q.Limit+1)
	if e != nil {
		return matchplay.MeetingPage{}, e
	}
	defer rows.Close()
	page := matchplay.MeetingPage{Meetings: []matchplay.Meeting{}}
	for rows.Next() {
		m, e := scanPlayMeeting(rows, viewer)
		if e != nil {
			return page, e
		}
		page.Meetings = append(page.Meetings, m)
	}
	if len(page.Meetings) > q.Limit {
		page.Meetings = page.Meetings[:q.Limit]
		last := page.Meetings[len(page.Meetings)-1]
		page.NextCursor = matchplay.EncodeCursor(last.CreatedAt, last.ID)
	}
	return page, rows.Err()
}

func (s *Store) ApplyPlayMeeting(ctx context.Context, viewer, id string, in matchplay.JoinInput) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	own, e := playMember(ctx, tx, id, viewer)
	if e != nil {
		return m, e
	}
	if own == "pending" || own == "accepted" {
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	var publiclyVisible bool
	e = tx.QueryRow(ctx, `SELECT `+playPublicVisible+` FROM play_meetings m WHERE id=$2`, viewer, id).Scan(&publiclyVisible)
	if e != nil {
		return m, e
	}
	if !publiclyVisible {
		return m, matchplay.Missing
	}
	frozen, e := playFrozen(ctx, tx, id)
	if e != nil {
		return m, e
	}
	if m.Status != "open" || frozen || m.Accepted >= m.Capacity {
		return m, matchplay.Conflict
	}
	var requests int
	e = tx.QueryRow(ctx, `SELECT count(*) FROM play_members WHERE meeting_id=$1`, id).Scan(&requests)
	if e != nil {
		return m, e
	}
	if requests >= 100 && own == "" {
		return m, matchplay.Conflict
	}
	_, e = tx.Exec(ctx, `INSERT INTO play_members AS p(meeting_id,user_id,display_name,state) VALUES($1,$2,$3,'pending') ON CONFLICT(meeting_id,user_id) DO UPDATE SET display_name=EXCLUDED.display_name,state='pending'`, id, viewer, matchplay.Name(in.DisplayName, viewer))
	if e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) DecidePlayMember(ctx context.Context, viewer, id, user string, accept bool) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if m.HostID != viewer || user == viewer {
		return m, matchplay.Missing
	}
	blocked, e := playBlocked(ctx, tx, viewer, user)
	if e != nil {
		return m, e
	}
	if blocked && accept {
		return m, matchplay.Missing
	}
	state, e := playMember(ctx, tx, id, user)
	if e != nil {
		return m, e
	}
	want := "rejected"
	if accept {
		want = "accepted"
	}
	if state == want {
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	if accept {
		var blockedParty bool
		e = tx.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM play_members existing JOIN community_blocks b ON ((b.owner_id=$2 AND b.user_id=existing.user_id) OR(b.owner_id=existing.user_id AND b.user_id=$2)) WHERE existing.meeting_id=$1 AND existing.state='accepted')`, id, user).Scan(&blockedParty)
		if e != nil {
			return m, e
		}
		if blockedParty {
			return m, matchplay.Missing
		}
	}
	frozen, e := playFrozen(ctx, tx, id)
	if e != nil {
		return m, e
	}
	if frozen || m.Status != "open" || state == "" || state == "left" || accept && (state != "pending" || m.Accepted >= m.Capacity) {
		return m, matchplay.Conflict
	}
	_, e = tx.Exec(ctx, `UPDATE play_members SET state=$3,accepted_at=CASE WHEN $3='accepted' THEN COALESCE(accepted_at,now()) ELSE accepted_at END WHERE meeting_id=$1 AND user_id=$2`, id, user, want)
	if e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) LeavePlayMeeting(ctx context.Context, viewer, id string) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if viewer == m.HostID {
		return m, matchplay.Conflict
	}
	frozen, e := playFrozen(ctx, tx, id)
	if e != nil {
		return m, e
	}
	if frozen {
		return m, matchplay.Conflict
	}
	_, e = tx.Exec(ctx, `UPDATE play_members SET state='left' WHERE meeting_id=$1 AND user_id=$2`, id, viewer)
	if e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) ClosePlayMeeting(ctx context.Context, viewer, id string, cancel bool) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if viewer != m.HostID {
		return m, matchplay.Missing
	}
	want := "closed"
	if cancel {
		want = "cancelled"
	}
	if m.Status == want {
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	frozen, e := playFrozen(ctx, tx, id)
	if e != nil {
		return m, e
	}
	if frozen || m.Status == "cancelled" {
		return m, matchplay.Conflict
	}
	_, e = tx.Exec(ctx, `UPDATE play_meetings SET status=$2 WHERE id=$1`, id, want)
	if e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func loadPlayResult(ctx context.Context, db playReader, id string) (matchplay.Result, error) {
	var r matchplay.Result
	var raw []byte
	e := db.QueryRow(ctx, `SELECT id::text,meeting_id::text,submitted_by::text,team_a::text[],team_b::text[],sets,delta,status,created_at,policy_version,required_votes FROM play_results WHERE id=$1`, id).Scan(&r.ID, &r.MeetingID, &r.SubmittedBy, &r.TeamA, &r.TeamB, &raw, &r.Delta, &r.Status, &r.CreatedAt, &r.PolicyVersion, &r.RequiredVotes)
	if errors.Is(e, pgx.ErrNoRows) {
		return r, matchplay.Missing
	}
	if e != nil {
		return r, e
	}
	if e = json.Unmarshal(raw, &r.Sets); e != nil {
		return r, e
	}
	rows, e := db.Query(ctx, `SELECT user_id::text FROM play_confirmations WHERE result_id=$1 AND approved ORDER BY user_id`, id)
	if e != nil {
		return r, e
	}
	defer rows.Close()
	r.ConfirmedBy = []string{}
	for rows.Next() {
		var user string
		if e = rows.Scan(&user); e != nil {
			return r, e
		}
		r.ConfirmedBy = append(r.ConfirmedBy, user)
		r.ApprovalCount++
	}
	return r, rows.Err()
}
func playAccepted(ctx context.Context, db playReader, id string) ([]matchplay.Member, error) {
	rows, e := db.Query(ctx, `SELECT user_id::text,display_name,state FROM play_members WHERE meeting_id=$1 AND state='accepted' ORDER BY user_id`, id)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	out := []matchplay.Member{}
	for rows.Next() {
		var m matchplay.Member
		if e = rows.Scan(&m.UserID, &m.DisplayName, &m.State); e != nil {
			return nil, e
		}
		out = append(out, m)
	}
	return out, rows.Err()
}
func (s *Store) ProposePlayResult(ctx context.Context, viewer, id, resultID string, in matchplay.ResultInput) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if m.OwnState != "accepted" {
		return m, matchplay.Missing
	}
	if m.Status == "cancelled" {
		return m, matchplay.Conflict
	}
	existing, e := loadPlayResult(ctx, tx, resultID)
	if e == nil {
		if existing.MeetingID != id || existing.SubmittedBy != viewer || !reflect.DeepEqual(existing.ResultInput, in) {
			return m, matchplay.Conflict
		}
		if existing.Status != "confirmed" {
			if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, append(append([]string{}, existing.TeamA...), existing.TeamB...)); e != nil {
				return m, matchplay.Invalid
			}
		}
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	if !errors.Is(e, matchplay.Missing) {
		return m, e
	}
	var publiclyVisible bool
	e = tx.QueryRow(ctx, `SELECT `+playPublicVisible+` FROM play_meetings m WHERE id=$2`, viewer, id).Scan(&publiclyVisible)
	if e != nil {
		return m, e
	}
	if !publiclyVisible {
		return m, matchplay.Missing
	}
	frozen, e := playFrozen(ctx, tx, id)
	if e != nil {
		return m, e
	}
	if frozen {
		return m, matchplay.Conflict
	}
	members, e := playAccepted(ctx, tx, id)
	if e != nil {
		return m, e
	}
	ids := []string{}
	for _, member := range members {
		ids = append(ids, member.UserID)
	}
	if e = in.Validate(m.Mode, ids); e != nil {
		return m, e
	}
	if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, ids); e != nil {
		return m, matchplay.Invalid
	}
	raw, e := json.Marshal(in.Sets)
	if e != nil {
		return m, e
	}
	_, e = tx.Exec(ctx, `INSERT INTO play_results(id,meeting_id,submitted_by,mode,team_a,team_b,sets,delta,policy_version,required_votes) VALUES($1,$2,$3,$4,$5::uuid[],$6::uuid[],$7,$8,2,$9)`, resultID, id, viewer, m.Mode, in.TeamA, in.TeamB, raw, in.Delta(), personalRequiredVotes(m.Mode, 2))
	if e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) ConfirmPlayResult(ctx context.Context, viewer, id, resultID string, approve bool) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if m.OwnState != "accepted" {
		return m, matchplay.Missing
	}
	r, e := loadPlayResult(ctx, tx, resultID)
	if e != nil {
		return m, e
	}
	if r.MeetingID != id {
		return m, matchplay.Missing
	}
	members, e := playAccepted(ctx, tx, id)
	if e != nil {
		return m, e
	}
	ids := []string{}
	for _, p := range members {
		ids = append(ids, p.UserID)
	}
	if e = r.ResultInput.Validate(m.Mode, ids); e != nil {
		return m, e
	}
	if r.Status == "confirmed" && approve {
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	if r.Status == "rejected" && !approve {
		m, e = playMeetingDetails(ctx, tx, viewer, id)
		if e != nil {
			return m, e
		}
		return m, tx.Commit(ctx)
	}
	if r.Status != "pending" {
		return m, matchplay.Conflict
	}
	if approve {
		if e = personalKakaoUsers(ctx, tx, s.OfficialKakaoAppID, ids); e != nil {
			return m, matchplay.Invalid
		}
	}
	if approve {
		var held int
		var mine bool
		if e = tx.QueryRow(ctx, `SELECT count(*)::int,COALESCE(bool_or(user_id=$2::uuid),false) FROM play_review_holds WHERE meeting_id=$1 AND active`, id, viewer).Scan(&held, &mine); e != nil {
			return m, e
		}
		if held > 0 && !mine {
			return m, matchplay.Conflict
		}
		if mine {
			if _, e = tx.Exec(ctx, `UPDATE play_review_holds SET active=false WHERE meeting_id=$1 AND user_id=$2`, id, viewer); e != nil {
				return m, e
			}
		}
	}
	var previous bool
	e = tx.QueryRow(ctx, `SELECT approved FROM play_confirmations WHERE result_id=$1 AND user_id=$2`, resultID, viewer).Scan(&previous)
	if e == nil && previous != approve && approve {
		return m, matchplay.Conflict
	}
	if e != nil && !errors.Is(e, pgx.ErrNoRows) {
		return m, e
	}
	_, e = tx.Exec(ctx, `INSERT INTO play_confirmations(result_id,user_id,approved) VALUES($1,$2,$3) ON CONFLICT(result_id,user_id) DO UPDATE SET approved=EXCLUDED.approved`, resultID, viewer, approve)
	if e != nil {
		return m, e
	}
	if !approve {
		if _, e = tx.Exec(ctx, `INSERT INTO play_review_holds(meeting_id,user_id,active) VALUES($1,$2,true) ON CONFLICT(meeting_id,user_id) DO UPDATE SET active=true`, id, viewer); e != nil {
			return m, e
		}
		_, e = tx.Exec(ctx, `UPDATE play_results SET status='rejected' WHERE id=$1`, resultID)
		if e != nil {
			return m, e
		}
	} else {
		var count int
		e = tx.QueryRow(ctx, `SELECT count(*) FROM play_confirmations WHERE result_id=$1 AND approved`, resultID).Scan(&count)
		if e != nil {
			return m, e
		}
		var held int
		if e = tx.QueryRow(ctx, `SELECT count(*)::int FROM play_review_holds WHERE meeting_id=$1 AND active`, id).Scan(&held); e != nil {
			return m, e
		}
		if count >= r.RequiredVotes && held == 0 {
			for _, p := range members {
				_, e = tx.Exec(ctx, `INSERT INTO play_ranking_ledger(result_id,meeting_id,user_id,display_name,region,mode,delta) VALUES($1,$2,$3,$4,$5,$6,$7)`, resultID, id, p.UserID, p.DisplayName, m.Region, m.Mode, r.Points(p.UserID))
				if e != nil {
					return m, e
				}
			}
			_, e = tx.Exec(ctx, `UPDATE play_results SET status='confirmed' WHERE id=$1`, resultID)
			if e != nil {
				return m, e
			}
			_, e = tx.Exec(ctx, `UPDATE play_meetings SET status='closed' WHERE id=$1`, id)
			if e != nil {
				return m, e
			}
		}
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}

func (s *Store) PlayRankings(ctx context.Context, viewer, region, mode string) ([]matchplay.Ranking, error) {
	rows, e := s.Pool.Query(ctx, `WITH entries AS(
 SELECT result_id AS entry_id,user_id,display_name,region,mode,delta,1 AS match_delta,created_at FROM play_ranking_ledger
 UNION ALL SELECT record_id,user_id,display_name,region,mode,delta,match_delta,created_at FROM personal_score_events),
 scores AS(SELECT user_id,sum(delta)::int AS points,sum(match_delta)::int AS matches FROM entries WHERE region=$2 AND mode=$3 GROUP BY user_id),
 ranked AS(SELECT *,dense_rank() OVER(ORDER BY points DESC)::int AS rank FROM scores),
 names AS(SELECT DISTINCT ON(user_id) user_id,display_name FROM entries WHERE region=$2 AND mode=$3 ORDER BY user_id,created_at DESC,entry_id DESC)
 SELECT r.user_id::text,n.display_name,r.points,r.matches,r.rank FROM ranked r JOIN names n USING(user_id)
 WHERE NOT EXISTS(SELECT 1 FROM community_blocks b WHERE(b.owner_id=$1 AND b.user_id=r.user_id) OR(b.owner_id=r.user_id AND b.user_id=$1)) ORDER BY r.points DESC,r.user_id LIMIT 100`, viewer, region, mode)
	if e != nil {
		return nil, e
	}
	defer rows.Close()
	out := []matchplay.Ranking{}
	for rows.Next() {
		var r matchplay.Ranking
		if e = rows.Scan(&r.UserID, &r.DisplayName, &r.Points, &r.Matches, &r.Rank); e != nil {
			return nil, e
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

func personalRequiredVotes(mode string, policy int) int {
	if mode == "doubles" {
		if policy >= 2 {
			return 3
		}
		return 4
	}
	return 2
}

func (s *Store) WithdrawPlayReviewHold(ctx context.Context, viewer, id string) (matchplay.Meeting, error) {
	tx, e := s.Pool.Begin(ctx)
	if e != nil {
		return matchplay.Meeting{}, e
	}
	defer tx.Rollback(ctx)
	m, e := loadPlayMeeting(ctx, tx, viewer, id, true)
	if e != nil {
		return m, e
	}
	if !m.WasParticipant {
		return m, matchplay.Missing
	}
	if _, e = tx.Exec(ctx, `UPDATE play_review_holds SET active=false WHERE meeting_id=$1 AND user_id=$2`, id, viewer); e != nil {
		return m, e
	}
	m, e = playMeetingDetails(ctx, tx, viewer, id)
	if e != nil {
		return m, e
	}
	return m, tx.Commit(ctx)
}
