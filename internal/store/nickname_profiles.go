package store

import (
	"context"
	"errors"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	pr "github.com/upphysical/backend/internal/personalrecords"
)

func publicNickname(ctx context.Context, db playReader, user string) (string, error) {
	var name string
	e := db.QueryRow(ctx, `SELECT nickname FROM user_public_nicknames WHERE user_id=$1`, user).Scan(&name)
	if errors.Is(e, pgx.ErrNoRows) {
		return "", nil
	}
	return name, e
}
func (s *Store) NicknameProfile(ctx context.Context, user string) (pr.PublicProfile, error) {
	var p pr.PublicProfile
	e := s.Pool.QueryRow(ctx, `SELECT nickname,searchable FROM user_public_nicknames WHERE user_id=$1`, user).Scan(&p.Nickname, &p.Searchable)
	if errors.Is(e, pgx.ErrNoRows) {
		return p, nil
	}
	return p, e
}
func (s *Store) SetNicknameProfile(ctx context.Context, user string, in pr.PublicProfile) (pr.PublicProfile, error) {
	if in.Nickname == "" && !in.Searchable {
		_, e := s.Pool.Exec(ctx, `DELETE FROM user_public_nicknames WHERE user_id=$1`, user)
		return pr.PublicProfile{}, e
	}
	display, key, e := pr.NormalizeNickname(in.Nickname)
	if e != nil {
		return pr.PublicProfile{}, e
	}
	_, e = s.Pool.Exec(ctx, `INSERT INTO user_public_nicknames(user_id,nickname,normalized,searchable) VALUES($1,$2,$3,$4) ON CONFLICT(user_id) DO UPDATE SET nickname=EXCLUDED.nickname,normalized=EXCLUDED.normalized,searchable=EXCLUDED.searchable,updated_at=now()`, user, display, key, in.Searchable)
	var pe *pgconn.PgError
	if errors.As(e, &pe) && pe.Code == "23505" {
		return pr.PublicProfile{}, pr.Conflict
	}
	return pr.PublicProfile{Nickname: display, Searchable: in.Searchable}, e
}
func (s *Store) SearchNicknames(ctx context.Context, user, query string) (pr.SearchResult, error) {
	out := pr.SearchResult{Members: []pr.PublicMember{}}
	_, key, e := pr.NormalizeNickname(query)
	if e != nil {
		return out, e
	}
	rows, e := s.Pool.Query(ctx, `SELECT user_id::text,nickname FROM user_public_nicknames WHERE searchable AND user_id<>$1 AND left(normalized,char_length($2))=$2 ORDER BY normalized,user_id LIMIT 11`, user, key)
	if e != nil {
		return out, e
	}
	defer rows.Close()
	for rows.Next() {
		var m pr.PublicMember
		if e = rows.Scan(&m.UserID, &m.Nickname); e != nil {
			return out, e
		}
		out.Members = append(out.Members, m)
	}
	if e = rows.Err(); e != nil {
		return out, e
	}
	if len(out.Members) > 10 {
		out.Limited = true
		out.Members = out.Members[:10]
	}
	return out, nil
}
