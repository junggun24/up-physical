package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestCommunityRejectsUntrustedOrNonTextBeforeStorage(t *testing.T) {
	mux := http.NewServeMux()
	(&communityAPI{authenticate: func(context.Context, *http.Request) (string, bool) {
		return "24b85375-71f5-4e5e-a3bc-a124da6345fd", true
	}}).routes(mux)
	for _, test := range []struct {
		body, ct string
		want     int
	}{
		{`{"title":"test","body":"text","category":"practice","author_id":"other"}`, "application/json", 400},
		{`{"title":"test","body":"text","category":"practice","video":"a.mp4"}`, "application/json", 400},
		{`{"title":"one","title":"two","body":"text","category":"practice"}`, "application/json", 400},
		{`{"title":"one","body":"text","category":"practice","display_name":null}`, "application/json", 400},
		{`{"title":"test","body":"text","category":"practice"} {}`, "application/json", 400},
		{"file", "video/mp4", 415},
		{strings.Repeat("x", 40*1024), "application/json", 413},
	} {
		r := httptest.NewRequest("PUT", "/v1/community/posts/24b85375-71f5-4e5e-a3bc-a124da6345fe", strings.NewReader(test.body))
		r.Header.Set("Content-Type", test.ct)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != test.want {
			t.Fatalf("%s: %d want%d", test.body[:min(40, len(test.body))], w.Code, test.want)
		}
	}
}

func TestCommunityRejectsInvalidQueryBeforeStorage(t *testing.T) {
	mux := http.NewServeMux()
	(&communityAPI{authenticate: func(context.Context, *http.Request) (string, bool) {
		return "24b85375-71f5-4e5e-a3bc-a124da6345fd", true
	}}).routes(mux)
	for _, query := range []string{"limit=0", "limit=51", "limit=01", "limit=1&limit=2", "cursor=", "cursor=bad", "bookmarked=false", "author_id=other", "category=other", "limit=%ZZ", "limit=1;cursor=bad"} {
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, httptest.NewRequest("GET", "/v1/community/posts?"+query, nil))
		if w.Code != 400 {
			t.Fatalf("query%s code%d", query, w.Code)
		}
	}
}

func TestCommunityRequiresRealBearer(t *testing.T) {
	mux := http.NewServeMux()
	s := &server{jwtSecret: "test-only"}
	(&communityAPI{authenticate: s.resolveUserID}).routes(mux)
	r := httptest.NewRequest("GET", "/v1/community/posts", nil)
	r.Header.Set("X-User-Id", "app-dev-1")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatal(w.Code)
	}
}
