package main

import (
	"context"
	"github.com/upphysical/backend/internal/matchplay"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPlayRejectsNestedDuplicatesNullVideoAndUnknownFields(t *testing.T) {
	for _, body := range []string{
		`{"team_a":[],"team_b":[],"sets":[{"a":6,"a":7,"b":2}]}`,
		`{"team_a":[],"team_b":[],"sets":null}`,
		`{"team_a":[],"team_b":[],"sets":[],"video":"file.mp4"}`,
		`{"team_a":[],"team_b":[],"sets":[],"owner_id":"user"}`,
		`{"team_a":[],"team_b":[],"sets":[]} {}`,
		`[]`,
	} {
		r := httptest.NewRequest("PUT", "/", strings.NewReader(body))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		var in matchplay.ResultInput
		if playBody(w, r, &in) == nil {
			t.Fatalf("untrusted body accepted:%s", body)
		}
	}
}
func TestPlayRejectsInvalidQueryAndUnauthenticatedBeforeStorage(t *testing.T) {
	mux := http.NewServeMux()
	(&matchplayAPI{authenticate: func(context.Context, *http.Request) (string, bool) {
		return "00000000-0000-0000-0000-000000000001", true
	}}).routes(mux)
	for _, q := range []string{"", "region=bad&mode=singles", "region=seoul&mode=three", "region=seoul&mode=singles&limit=100", "region=seoul&mode=singles&limit=01", "region=seoul&mode=singles&region=busan", "region=seoul&mode=singles&cursor=bad", "region=seoul&mode=singles&video=x"} {
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, httptest.NewRequest("GET", "/v1/play/meetings?"+q, nil))
		if w.Code != 400 {
			t.Fatalf("%q code%d", q, w.Code)
		}
	}
	denied := http.NewServeMux()
	(&matchplayAPI{authenticate: func(context.Context, *http.Request) (string, bool) { return "", false }}).routes(denied)
	w := httptest.NewRecorder()
	denied.ServeHTTP(w, httptest.NewRequest("GET", "/v1/play/meetings?region=seoul&mode=singles", nil))
	if w.Code != 401 {
		t.Fatal(w.Code)
	}
}
func TestPlayBodyLimitsContentTypeAndEncoding(t *testing.T) {
	for _, test := range []struct{ body, typ, encoding string }{{"file", "video/mp4", ""}, {`{}`, "application/json", "gzip"}, {strings.Repeat("x", 20*1024), "application/json", ""}, {string([]byte{'{', '"', 0xff, '"', ':', '1', '}'}), "application/json", ""}} {
		r := httptest.NewRequest("PUT", "/", strings.NewReader(test.body))
		r.Header.Set("Content-Type", test.typ)
		r.Header.Set("Content-Encoding", test.encoding)
		if playBody(httptest.NewRecorder(), r, &matchplay.ResultInput{}) == nil {
			t.Fatal("bad request accepted")
		}
	}
}
