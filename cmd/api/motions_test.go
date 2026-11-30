package main

import (
	"context"
	"github.com/upphysical/backend/internal/motion"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestMotionMediaRejectedBeforeStorage(t *testing.T) {
	const id = "24b85375-71f5-4e5e-a3bc-a124da6345fd"
	mux := http.NewServeMux()
	(&motionAPI{authenticate: func(context.Context, *http.Request) (string, bool) { return id, true }}).routes(mux)
	for _, test := range []struct {
		ct, body      string
		contentLength int64
		want          int
	}{{"multipart/form-data; boundary=abc", "", -1, 415}, {"video/mp4", "", -1, 415}, {"application/json", `{"video":"payload"}`, 0, 400}, {"application/json", "", motion.MaxIndexBytes + 1, 413}} {
		req := httptest.NewRequest("PUT", "/v1/motions/"+id+"/index", strings.NewReader(test.body))
		req.Header.Set("Content-Type", test.ct)
		if test.contentLength != 0 {
			req.ContentLength = test.contentLength
			req.Body = unreadable{}
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		if w.Code != test.want {
			t.Fatalf("%s status %d", test.ct, w.Code)
		}
	}
}
func TestMotionRequiresBearerEvenForDebugIdentity(t *testing.T) {
	mux := http.NewServeMux()
	s := &server{jwtSecret: "test-only"}
	(&motionAPI{authenticate: s.resolveUserID}).routes(mux)
	r := httptest.NewRequest("GET", "/v1/motions", nil)
	r.Header.Set("X-User-Id", "app-dev-1")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	if w.Code != 401 {
		t.Fatal(w.Code)
	}
}
