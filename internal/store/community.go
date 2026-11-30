package store

import (
	"context"
	"errors"
	"github.com/jackc/pgx/v5"
	"github.com/upphysical/backend/internal/community"
)

// Every read and interaction applies BOTH directions of the block relation.
const visiblePost = `p.deleted_at IS NULL AND NOT EXISTS(SELECT 1 FROM community_blocks b WHERE (b.owner_id=$1 AND b.user_id=p.author_id) OR (b.owner_id=p.author_id AND b.user_id=$1))`
const visibleComment = `c.deleted_at IS NULL AND NOT EXISTS(SELECT 1 FROM community_blocks b WHERE (b.owner_id=$1 AND b.user_id=c.author_id) OR (b.owner_id=c.author_id AND b.user_id=$1))`
const postColumns = `p.id::text,p.author_id::text,p.display_name,p.category,p.title,p.body,p.created_at,p.author_id=$1,EXISTS(SELECT 1 FROM community_bookmarks bm WHERE bm.owner_id=$1 AND bm.post_id=p.id)`
const commentColumns = `c.id::text,c.post_id::text,c.author_id::text,c.display_name,c.body,c.created_at,c.author_id=$1`

func scanCommunityPost(row pgx.Row) (community.Post, error) {
	var p community.Post
	err := row.Scan(&p.ID, &p.AuthorID, &p.DisplayName, &p.Category, &p.Title, &p.Body, &p.CreatedAt, &p.Own, &p.Bookmarked)
	if errors.Is(err, pgx.ErrNoRows) {
		err = community.Missing
	}
	return p, err
}
func scanCommunityComment(row pgx.Row) (community.Comment, error) {
	var c community.Comment
	err := row.Scan(&c.ID, &c.PostID, &c.AuthorID, &c.DisplayName, &c.Body, &c.CreatedAt, &c.Own)
	if errors.Is(err, pgx.ErrNoRows) {
		err = community.Missing
	}
	return c, err
}

func (s *Store) CommunityPost(ctx context.Context, viewer, id string) (community.Post, error) {
	return scanCommunityPost(s.Pool.QueryRow(ctx, `SELECT `+postColumns+` FROM community_posts p WHERE p.id=$2 AND `+visiblePost, viewer, id))
}
func (s *Store) CreateCommunityPost(ctx context.Context, owner, id string, in community.PostInput) (community.Post, error) {
	name := community.DisplayName(in.DisplayName, owner)
	p, err := scanCommunityPost(s.Pool.QueryRow(ctx, `INSERT INTO community_posts AS p(id,author_id,display_name,category,title,body) VALUES($2,$1,$3,$4,$5,$6)
 ON CONFLICT(id) DO UPDATE SET id=EXCLUDED.id WHERE p.author_id=$1 AND p.display_name=EXCLUDED.display_name AND p.category=EXCLUDED.category AND p.title=EXCLUDED.title AND p.body=EXCLUDED.body AND p.deleted_at IS NULL
 RETURNING p.id::text,p.author_id::text,p.display_name,p.category,p.title,p.body,p.created_at,true,false`, owner, id, name, in.Category, in.Title, in.Body))
	if errors.Is(err, community.Missing) {
		err = community.Conflict
	}
	return p, err
}
func (s *Store) ListCommunityPosts(ctx context.Context, viewer string, q community.Query) (community.PostPage, error) {
	rows, err := s.Pool.Query(ctx, `SELECT `+postColumns+` FROM community_posts p WHERE `+visiblePost+`
 AND ($2='' OR p.category=$2) AND (NOT $3 OR EXISTS(SELECT 1 FROM community_bookmarks bm WHERE bm.owner_id=$1 AND bm.post_id=p.id))
 AND (NOT $4 OR (p.created_at,p.id)<($5::timestamptz,$6::uuid)) ORDER BY p.created_at DESC,p.id DESC LIMIT $7`, viewer, q.Category, q.Bookmarked, q.BeforeID != "", q.BeforeTime, nullableCommunityID(q.BeforeID), q.Limit+1)
	if err != nil {
		return community.PostPage{}, err
	}
	defer rows.Close()
	page := community.PostPage{Posts: []community.Post{}}
	for rows.Next() {
		p, err := scanCommunityPost(rows)
		if err != nil {
			return page, err
		}
		page.Posts = append(page.Posts, p)
	}
	if len(page.Posts) > q.Limit {
		page.Posts = page.Posts[:q.Limit]
		p := page.Posts[len(page.Posts)-1]
		page.NextCursor = community.EncodeCursor(p.CreatedAt, p.ID)
	}
	return page, rows.Err()
}
func nullableCommunityID(id string) any {
	if id == "" {
		return nil
	}
	return id
}
func (s *Store) DeleteCommunityPost(ctx context.Context, owner, id string) error {
	tx, err := s.Pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	// Keep only the identifier/author tombstone so delayed PUT retries cannot
	// resurrect deleted text. Remove user-authored content and private bookmarks.
	tag, err := tx.Exec(ctx, `UPDATE community_posts SET deleted_at=COALESCE(deleted_at,now()),display_name='삭제된 회원',title='삭제된 게시물',body='삭제됨' WHERE id=$2 AND author_id=$1`, owner, id)
	if err != nil {
		return err
	}
	if tag.RowsAffected() == 0 {
		return community.Missing
	}
	if _, err = tx.Exec(ctx, `UPDATE community_comments SET deleted_at=COALESCE(deleted_at,now()),display_name='삭제된 회원',body='삭제됨' WHERE post_id=$1`, id); err != nil {
		return err
	}
	if _, err = tx.Exec(ctx, `DELETE FROM community_bookmarks WHERE post_id=$1`, id); err != nil {
		return err
	}
	return tx.Commit(ctx)
}
func (s *Store) CreateCommunityComment(ctx context.Context, owner, post, id string, in community.CommentInput) (community.Comment, error) {
	tx, err := s.Pool.Begin(ctx)
	if err != nil {
		return community.Comment{}, err
	}
	defer tx.Rollback(ctx)
	if err := lockCommunityParent(ctx, tx, owner, post); err != nil {
		return community.Comment{}, err
	}
	c, err := scanCommunityComment(tx.QueryRow(ctx, `INSERT INTO community_comments AS c(id,post_id,author_id,display_name,body)
 SELECT $3,p.id,$1,$4,$5 FROM community_posts p WHERE p.id=$2 AND `+visiblePost+`
 ON CONFLICT(id) DO UPDATE SET id=EXCLUDED.id WHERE c.author_id=$1 AND c.post_id=EXCLUDED.post_id AND c.display_name=EXCLUDED.display_name AND c.body=EXCLUDED.body AND c.deleted_at IS NULL
 RETURNING c.id::text,c.post_id::text,c.author_id::text,c.display_name,c.body,c.created_at,true`, owner, post, id, community.DisplayName(in.DisplayName, owner), in.Body))
	if errors.Is(err, community.Missing) {
		err = community.Conflict
	}
	if err == nil {
		err = tx.Commit(ctx)
	}
	return c, err
}

// Child writes lock the same parent that deletion updates. Otherwise an INSERT
// can observe the old parent while DELETE has already scrubbed child rows, and
// its foreign-key KEY SHARE lock does not conflict with a non-key parent UPDATE.
func lockCommunityParent(ctx context.Context, tx pgx.Tx, owner, post string) error {
	var id string
	err := tx.QueryRow(ctx, `SELECT p.id FROM community_posts p WHERE p.id=$2 AND `+visiblePost+` FOR UPDATE`, owner, post).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return community.Missing
	}
	return err
}
func (s *Store) ListCommunityComments(ctx context.Context, viewer, post string, q community.Query) (community.CommentPage, error) {
	if _, err := s.CommunityPost(ctx, viewer, post); err != nil {
		return community.CommentPage{}, err
	}
	rows, err := s.Pool.Query(ctx, `SELECT `+commentColumns+` FROM community_comments c JOIN community_posts p ON p.id=c.post_id WHERE c.post_id=$2 AND `+visiblePost+` AND `+visibleComment+`
 AND (NOT $3 OR (c.created_at,c.id)<($4::timestamptz,$5::uuid)) ORDER BY c.created_at DESC,c.id DESC LIMIT $6`, viewer, post, q.BeforeID != "", q.BeforeTime, nullableCommunityID(q.BeforeID), q.Limit+1)
	if err != nil {
		return community.CommentPage{}, err
	}
	defer rows.Close()
	page := community.CommentPage{Comments: []community.Comment{}}
	for rows.Next() {
		c, err := scanCommunityComment(rows)
		if err != nil {
			return page, err
		}
		page.Comments = append(page.Comments, c)
	}
	if len(page.Comments) > q.Limit {
		page.Comments = page.Comments[:q.Limit]
		c := page.Comments[len(page.Comments)-1]
		page.NextCursor = community.EncodeCursor(c.CreatedAt, c.ID)
	}
	return page, rows.Err()
}
func (s *Store) DeleteCommunityComment(ctx context.Context, owner, post, id string) error {
	tag, err := s.Pool.Exec(ctx, `UPDATE community_comments SET deleted_at=COALESCE(deleted_at,now()),display_name='삭제된 회원',body='삭제됨' WHERE author_id=$1 AND post_id=$2 AND id=$3`, owner, post, id)
	if err == nil && tag.RowsAffected() == 0 {
		return community.Missing
	}
	return err
}
func (s *Store) SetCommunityBookmark(ctx context.Context, owner, post string, on bool) error {
	if !on {
		_, err := s.Pool.Exec(ctx, `DELETE FROM community_bookmarks WHERE owner_id=$1 AND post_id=$2`, owner, post)
		return err
	}
	tx, err := s.Pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback(ctx)
	if err := lockCommunityParent(ctx, tx, owner, post); err != nil {
		return err
	}
	tag, err := tx.Exec(ctx, `INSERT INTO community_bookmarks(owner_id,post_id) SELECT $1,p.id FROM community_posts p WHERE p.id=$2 AND `+visiblePost+` ON CONFLICT(owner_id,post_id) DO UPDATE SET post_id=EXCLUDED.post_id`, owner, post)
	if err == nil && tag.RowsAffected() == 0 {
		return community.Missing
	}
	if err == nil {
		err = tx.Commit(ctx)
	}
	return err
}
func (s *Store) ReportCommunity(ctx context.Context, owner, kind, id string, in community.ReportInput) error {
	query := `SELECT 1 FROM community_posts p WHERE p.id=$2 AND ` + visiblePost
	if kind == "comment" {
		query = `SELECT 1 FROM community_comments c JOIN community_posts p ON p.id=c.post_id WHERE c.id=$2 AND ` + visiblePost + ` AND ` + visibleComment
	}
	// Reports are private receipts, never evidence that moderation already happened.
	tag, err := s.Pool.Exec(ctx, `INSERT INTO community_reports(reporter_id,target_id,target_kind,reason,detail)
 SELECT $1,$2,$3,$4,$5 WHERE EXISTS(`+query+`)
 ON CONFLICT(reporter_id,target_kind,target_id) DO UPDATE SET reporter_id=EXCLUDED.reporter_id`, owner, id, kind, in.Reason, in.Detail)
	if err == nil && tag.RowsAffected() == 0 {
		return community.Missing
	}
	return err
}
func (s *Store) SetCommunityBlock(ctx context.Context, owner, user string, on bool) error {
	if owner == user {
		return community.Invalid
	}
	if !on {
		_, err := s.Pool.Exec(ctx, `DELETE FROM community_blocks WHERE owner_id=$1 AND user_id=$2`, owner, user)
		return err
	}
	tag, err := s.Pool.Exec(ctx, `INSERT INTO community_blocks(owner_id,user_id) SELECT $1,id FROM users WHERE id=$2 ON CONFLICT(owner_id,user_id) DO UPDATE SET user_id=EXCLUDED.user_id`, owner, user)
	if err == nil && tag.RowsAffected() == 0 {
		return community.Missing
	}
	return err
}
func (s *Store) ListCommunityBlocks(ctx context.Context, owner string) ([]community.Block, error) {
	rows, err := s.Pool.Query(ctx, `SELECT user_id::text,created_at FROM community_blocks WHERE owner_id=$1 ORDER BY created_at DESC,user_id LIMIT 1000`, owner)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []community.Block{}
	for rows.Next() {
		var b community.Block
		if err := rows.Scan(&b.UserID, &b.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, rows.Err()
}
