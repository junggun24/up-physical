package main

import (
	"context"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

type personalBoundaryRepo struct {
	personalRecordsRepo
	calls int
}

func (f *personalBoundaryRepo) PutPersonalRecord(context.Context, string, string, pr.Input) (pr.Record, error) {
	f.calls++
	return pr.Record{}, pr.Invalid
}
func TestPersonalAPIRejectsDuplicateUnknownNullAndInvalidUTF8BeforeStore(t *testing.T) {
	f := &personalBoundaryRepo{}
	mux := http.NewServeMux()
	(&personalRecordsAPI{repo: f, authenticate: func(context.Context, *http.Request) (string, bool) {
		return "f6d03bba-7cf8-46dd-bc23-5c19c8a2d88c", true
	}}).routes(mux)
	for _, body := range []string{`{"base_revision":0,"base_revision":1}`, `{"unknown":1}`, `{"mode":null}`, string([]byte{'{', '"', 'x', '"', ':', '"', 0xff, '"', '}'}), `{} {}`, strings.Repeat("x", 16385)} {
		r := httptest.NewRequest("PUT", "/v1/records/2c621dfe-e45f-4b0d-9a6f-9b580b6d7c93", strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != 400 && w.Code != 413 {
			t.Fatal("strict body mismatch", w.Code)
		}
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("missing no-store")
		}
	}
	if f.calls != 0 {
		t.Fatal("invalid body reached store")
	}
}

func TestPersonalAPIMissingScoreValueCannotBecomeImplicitZero(t *testing.T) {
	f := &personalBoundaryRepo{}
	mux := http.NewServeMux()
	(&personalRecordsAPI{repo: f, authenticate: func(context.Context, *http.Request) (string, bool) {
		return "f6d03bba-7cf8-46dd-bc23-5c19c8a2d88c", true
	}}).routes(mux)
	body := `{"base_revision":0,"mode":"singles","played_at":"2026-11-18T00:00:00Z","region":"","court":"","note":"","participants":[{"team":"a","user_id":"f6d03bba-7cf8-46dd-bc23-5c19c8a2d88c","guest_id":""},{"team":"b","user_id":"","guest_id":"2c621dfe-e45f-4b0d-9a6f-9b580b6d7c93"}],"sets":[{"b":6}]}`
	r := httptest.NewRequest("PUT", "/v1/records/2c621dfe-e45f-4b0d-9a6f-9b580b6d7c93", strings.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	if w.Code != 400 || f.calls != 0 {
		t.Fatal("omitted game score reached store", w.Code, f.calls)
	}
}
