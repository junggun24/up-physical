package main

import (
	"context"
	"errors"
	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/community"
	"github.com/upphysical/backend/internal/store"
	"os"
	"strings"
	"testing"
	"time"
)

func TestCommunityDeletionSerializesChildWriters(t *testing.T) {
	dsn := os.Getenv("COMMUNITY_TEST_DSN")
	if dsn == "" {
		t.Skip("isolated COMMUNITY_TEST_DSN not configured")
	}
	if !strings.Contains(dsn, "host=/private/tmp/up-physical-456-pg.") || !strings.Contains(dsn, "dbname=community_test") {
		t.Fatal("isolated community_test database required")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	name := "community_atomic_delete_" + strings.ReplaceAll(uuid.NewString(), "-", "")
	st, err := store.New(ctx, dsn+" application_name="+name)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	owner, existing, userComment, userBookmark := uuid.NewString(), uuid.NewString(), uuid.NewString(), uuid.NewString()
	users := []string{owner, existing, userComment, userBookmark}
	post := uuid.NewString()
	for _, id := range users {
		if _, err := st.Pool.Exec(ctx, `INSERT INTO users(id,external_id)VALUES($1,$2)`, id, "race:"+id); err != nil {
			t.Fatal(err)
		}
	}
	defer func() {
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM community_posts WHERE id=$1`, post)
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM users WHERE id=ANY($1::uuid[])`, users)
	}()
	if _, err := st.CreateCommunityPost(ctx, owner, post, community.PostInput{Title: "합성 동시 삭제", Body: "테스트 전용", Category: "practice"}); err != nil {
		t.Fatal(err)
	}
	if err := st.SetCommunityBookmark(ctx, existing, post, true); err != nil {
		t.Fatal(err)
	}
	locker, err := st.Pool.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer locker.Rollback(context.Background())
	if _, err := locker.Exec(ctx, `SELECT post_id FROM community_bookmarks WHERE owner_id=$1 AND post_id=$2 FOR UPDATE`, existing, post); err != nil {
		t.Fatal(err)
	}
	deleted := make(chan error, 1)
	go func() { deleted <- st.DeleteCommunityPost(ctx, owner, post) }()
	deadline := time.Now().Add(3 * time.Second)
	waiting := false
	for time.Now().Before(deadline) {
		if err := st.Pool.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE application_name=$1 AND wait_event_type='Lock' AND query LIKE 'DELETE FROM community_bookmarks WHERE post_id=%')`, name).Scan(&waiting); err != nil {
			t.Fatal(err)
		}
		if waiting {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if !waiting {
		t.Fatal("actual production deletion did not reach bookmark barrier")
	}
	commentDone, bookmarkDone := make(chan error, 1), make(chan error, 1)
	go func() {
		_, err := st.CreateCommunityComment(ctx, userComment, post, uuid.NewString(), community.CommentInput{Body: "삭제 후 남으면 안 되는 원문"})
		commentDone <- err
	}()
	go func() { bookmarkDone <- st.SetCommunityBookmark(ctx, userBookmark, post, true) }()
	// Finish either when the old bug writes both children, or when fixed writers
	// are demonstrably waiting on the parent's row lock. No synthetic store.
	var commentErr, bookmarkErr error
	commentFinished, bookmarkFinished := false, false
	parentWaiters := 0
	deadline = time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if !commentFinished {
			select {
			case commentErr = <-commentDone:
				commentFinished = true
			default:
			}
		}
		if !bookmarkFinished {
			select {
			case bookmarkErr = <-bookmarkDone:
				bookmarkFinished = true
			default:
			}
		}
		if err := st.Pool.QueryRow(ctx, `SELECT count(*) FROM pg_stat_activity WHERE application_name=$1 AND wait_event_type='Lock' AND query LIKE '%FROM community_posts p%FOR UPDATE%'`, name).Scan(&parentWaiters); err != nil {
			t.Fatal(err)
		}
		if parentWaiters == 2 || (commentFinished && bookmarkFinished) {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if err := locker.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if err := <-deleted; err != nil {
		t.Fatal(err)
	}
	if !commentFinished {
		commentErr = <-commentDone
	}
	if !bookmarkFinished {
		bookmarkErr = <-bookmarkDone
	}
	var comments, bookmarks int
	if err := st.Pool.QueryRow(ctx, `SELECT count(*) FROM community_comments WHERE post_id=$1 AND deleted_at IS NULL`, post).Scan(&comments); err != nil {
		t.Fatal(err)
	}
	if err := st.Pool.QueryRow(ctx, `SELECT count(*) FROM community_bookmarks WHERE post_id=$1`, post).Scan(&bookmarks); err != nil {
		t.Fatal(err)
	}
	if comments != 0 || bookmarks != 0 || !errors.Is(commentErr, community.Missing) || !errors.Is(bookmarkErr, community.Missing) {
		t.Fatalf("delete did not serialize child writers: activeComments=%d bookmarks=%d comment=%v bookmark=%v parentWaiters=%d", comments, bookmarks, commentErr, bookmarkErr, parentWaiters)
	}
	t.Log("actual PostgreSQL parent lock serialized both writers; deleted child text/bookmarks=0")
}
