package main

import (
	"context"
	"encoding/json"
	"fmt"
	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/store"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

// Explicit opt-in, isolated temporary PostgreSQL only. Never use DATABASE_URL.
func TestCommunityPostgresIsolationAndDeletion(t *testing.T) {
	dsn := os.Getenv("COMMUNITY_TEST_DSN")
	if dsn == "" {
		t.Skip("COMMUNITY_TEST_DSN not configured; real PostgreSQL check not run")
	}
	if !strings.Contains(dsn, "host=/private/tmp/up-physical-456-pg.") || !strings.Contains(dsn, "dbname=community_test") {
		t.Fatal("isolated community_test database required")
	}
	st, err := store.New(context.Background(), dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	owner, other := uuid.NewString(), uuid.NewString()
	for _, id := range []string{owner, other} {
		if _, err := st.Pool.Exec(context.Background(), `INSERT INTO users(id,external_id) VALUES($1,$2)`, id, "test:"+id); err != nil {
			t.Fatal(err)
		}
	}
	defer func() {
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM community_reports WHERE reporter_id=ANY($1::uuid[])`, []string{owner, other})
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM community_blocks WHERE owner_id=ANY($1::uuid[])`, []string{owner, other})
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM community_posts WHERE author_id=ANY($1::uuid[])`, []string{owner, other})
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM users WHERE id=ANY($1::uuid[])`, []string{owner, other})
	}()
	server := &server{jwtSecret: "community-local-test-not-production"}
	mux := http.NewServeMux()
	(&communityAPI{repo: st, authenticate: server.resolveUserID}).routes(mux)
	tokens := map[string]string{}
	for _, id := range []string{owner, other} {
		tokens[id], err = auth.Sign(id, "private@example.invalid", server.jwtSecret, time.Hour)
		if err != nil {
			t.Fatal(err)
		}
	}
	request := func(as, method, path, body string, want int) string {
		t.Helper()
		r := httptest.NewRequest(method, "/v1/community"+path, strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+tokens[as])
		if body != "" {
			r.Header.Set("Content-Type", "application/json")
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s%s: got%d want%d body=%s", method, path, w.Code, want, w.Body.String())
		}
		if strings.Contains(w.Body.String(), "private@example.invalid") || strings.Contains(w.Body.String(), server.jwtSecret) {
			t.Fatal("private authentication data leaked")
		}
		return w.Body.String()
	}
	post, comment := uuid.NewString(), uuid.NewString()
	path := "/posts/" + post
	payload := `{"title":"포핸드 연습","body":"오늘 연습한 이야기","category":"practice","display_name":"연습회원"}`
	first := request(owner, "PUT", path, payload, 200)
	again := request(owner, "PUT", path, payload, 200)
	if first != again {
		t.Fatal("idempotent reply changed")
	}
	request(other, "PUT", path, payload, 409)
	request(owner, "PUT", path, strings.Replace(payload, "오늘 연습한 이야기", "다른 내용", 1), 409)
	request(other, "DELETE", path, "", 404)
	request(other, "GET", path, "", 200)
	request(other, "PUT", path+"/bookmark", "", 204)
	var mine, theirs map[string]any
	_ = json.Unmarshal([]byte(request(owner, "GET", path, "", 200)), &mine)
	_ = json.Unmarshal([]byte(request(other, "GET", path, "", 200)), &theirs)
	if mine["bookmarked"] != false || theirs["bookmarked"] != true {
		t.Fatal("bookmark is not private")
	}
	request(other, "POST", path+"/reports", `{"reason":"spam","detail":"확인 요청"}`, 202)
	request(owner, "PUT", path+"/comments/"+comment, `{"body":"본인 댓글"}`, 200)
	otherComment := uuid.NewString()
	request(other, "PUT", path+"/comments/"+otherComment, `{"body":"다른 회원 댓글"}`, 200)
	request(owner, "PUT", "/blocks/"+other, "", 204)
	request(other, "GET", path, "", 404)
	request(other, "PUT", path+"/comments/"+uuid.NewString(), `{"body":"차단 우회"}`, 404)
	request(other, "PUT", path+"/bookmark", "", 404)
	request(other, "POST", path+"/reports", `{"reason":"spam"}`, 404)
	hidden := request(owner, "GET", path+"/comments", "", 200)
	if strings.Contains(hidden, otherComment) {
		t.Fatal("blocked comment still visible")
	}
	request(other, "DELETE", "/blocks/"+owner, "", 204)
	request(other, "GET", path, "", 404)
	request(owner, "DELETE", "/blocks/"+other, "", 204)
	request(other, "GET", path, "", 200)
	// Same-timestamp cursor pagination must not repeat or drop visible posts.
	for i := 0; i < 35; i++ {
		_, err := st.Pool.Exec(context.Background(), `INSERT INTO community_posts(id,author_id,display_name,category,title,body,created_at) VALUES($1,$2,'테스트회원','question','페이지 검사','내용','2026-01-01T00:00:00Z')`, uuid.NewString(), owner)
		if err != nil {
			t.Fatal(err)
		}
	}
	var pageOne, pageTwo struct {
		Posts []struct {
			ID string `json:"id"`
		} `json:"posts"`
		Next string `json:"next_cursor"`
	}
	if err := json.Unmarshal([]byte(request(other, "GET", "/posts?category=question&limit=30", "", 200)), &pageOne); err != nil {
		t.Fatal(err)
	}
	if len(pageOne.Posts) != 30 || pageOne.Next == "" {
		t.Fatal("missing page boundary", len(pageOne.Posts))
	}
	if err := json.Unmarshal([]byte(request(other, "GET", "/posts?category=question&limit=30&cursor="+pageOne.Next, "", 200)), &pageTwo); err != nil {
		t.Fatal(err)
	}
	seen := map[string]bool{}
	for _, p := range append(pageOne.Posts, pageTwo.Posts...) {
		if seen[p.ID] {
			t.Fatal("duplicate cursor row")
		}
		seen[p.ID] = true
	}
	if len(seen) != 35 || pageTwo.Next != "" {
		t.Fatal("cursor omitted rows", len(seen))
	}
	request(owner, "DELETE", path+"/comments/"+comment, "", 204)
	request(owner, "PUT", path+"/comments/"+comment, `{"body":"본인 댓글"}`, 409)
	request(owner, "DELETE", path, "", 204)
	request(other, "GET", path, "", 404)
	request(other, "GET", path+"/comments", "", 404)
	request(owner, "PUT", path, payload, 409)
	request(owner, "PUT", path, strings.Replace(payload, "오늘 연습한 이야기", "다른 내용", 1), 409)
	page := request(other, "GET", "/posts?bookmarked=true", "", 200)
	if strings.Contains(page, post) {
		t.Fatal("deleted bookmark still visible")
	}
	var remaining int
	if err := st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM community_posts WHERE id=$1 AND (body LIKE '%연습한%' OR title LIKE '%포핸드%')`, post).Scan(&remaining); err != nil || remaining != 0 {
		t.Fatal("deleted content retained", remaining, err)
	}
	t.Log(fmt.Sprintf("real PostgreSQL: owners=%d, post/comment idempotence+collision+private bookmark+reverse block+delete tombstones passed", len(tokens)))
}
