package main

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/auth"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

type kakaoVerifierFunc func(context.Context, string) (auth.KakaoIdentity, error)

func (f kakaoVerifierFunc) Verify(ctx context.Context, value string) (auth.KakaoIdentity, error) {
	return f(ctx, value)
}

type kakaoRepoFake struct {
	calls     int
	app, user int64
	id        string
	err       error
}

func (r *kakaoRepoFake) FindOrCreateKakaoUser(_ context.Context, app, user int64) (string, error) {
	r.calls++
	r.app = app
	r.user = user
	return r.id, r.err
}
func newKakaoMux(api *kakaoAPI) *http.ServeMux {
	mux := http.NewServeMux()
	api.routes(mux)
	return mux
}
func TestKakaoRequestBoundaryNeverVerifiesOrWritesInvalidBody(t *testing.T) {
	verifyCalls := 0
	repo := &kakaoRepoFake{}
	mux := newKakaoMux(&kakaoAPI{repo: repo, appID: 42, jwtSecret: "unit-test-secret", verifier: kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) {
		verifyCalls++
		return auth.KakaoIdentity{}, nil
	})})
	for _, test := range []struct {
		body, ct string
		want     int
	}{
		{`{"access_token":"token","email":"must-not-merge@example.invalid"}`, "application/json", 400},
		{`{"access_token":"one","access_token":"two"}`, "application/json", 400},
		{`{"access_token":null}`, "application/json", 400}, {`{"access_token":1}`, "application/json", 400},
		{`{"access_token":""}`, "application/json", 400}, {`{"access_token":"bad\r\ntoken"}`, "application/json", 400},
		{`{"access_token":"token"} {}`, "application/json", 400}, {`[]`, "application/json", 400},
		{`{"access_token":"` + strings.Repeat("a", 4097) + `"}`, "application/json", 400},
		{strings.Repeat("x", 16*1024+1), "application/json", 413},
		{string([]byte{'{', '"', 'a', 0xff, '"', ':', '1', '}'}), "application/json", 400},
		{`access_token=token`, "application/x-www-form-urlencoded", 415},
	} {
		r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(test.body))
		r.Header.Set("Content-Type", test.ct)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != test.want {
			t.Fatalf("boundary HTTP%d want%d", w.Code, test.want)
		}
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("missing no-store")
		}
	}
	if verifyCalls != 0 || repo.calls != 0 {
		t.Fatal("invalid body reached verifier/store", verifyCalls, repo.calls)
	}
}
func TestKakaoUnavailableInvalidOrWrongAppNeverCreatesUserOrJWT(t *testing.T) {
	for _, test := range []struct {
		identity auth.KakaoIdentity
		err      error
		want     int
	}{
		{auth.KakaoIdentity{}, auth.ErrKakaoInvalidToken, 401}, {auth.KakaoIdentity{}, auth.ErrKakaoUnavailable, 502},
		{auth.KakaoIdentity{UserID: 1, AppID: 43, ExpiresIn: 10}, nil, 401}, {auth.KakaoIdentity{UserID: 1, AppID: 42, ExpiresIn: 0}, nil, 401},
		{auth.KakaoIdentity{}, errors.New("sensitive-provider-token"), 502},
	} {
		repo := &kakaoRepoFake{}
		mux := newKakaoMux(&kakaoAPI{repo: repo, appID: 42, jwtSecret: "unit-secret", verifier: kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) { return test.identity, test.err })})
		r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(`{"access_token":"sensitive-provider-token"}`))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != test.want || repo.calls != 0 || strings.Contains(w.Body.String(), `"token"`) || strings.Contains(w.Body.String(), "sensitive-provider-token") {
			t.Fatal("verification error status/store/redaction mismatch", w.Code, repo.calls)
		}
	}
}
func TestKakaoDisabledAndStorageFailureDoNotIssueToken(t *testing.T) {
	calls := 0
	repo := &kakaoRepoFake{err: errors.New("private-database-detail")}
	verify := kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) {
		calls++
		return auth.KakaoIdentity{UserID: 12, AppID: 42, ExpiresIn: 120}, nil
	})
	for _, app := range []int64{0, -1} {
		mux := newKakaoMux(&kakaoAPI{repo: repo, appID: app, jwtSecret: "unit-secret", verifier: verify})
		r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(`{"access_token":"token"}`))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != 503 || calls != 0 || repo.calls != 0 {
			t.Fatal(w.Code, calls, repo.calls)
		}
	}
	mux := newKakaoMux(&kakaoAPI{repo: repo, appID: 42, jwtSecret: "unit-secret", verifier: verify})
	r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(`{"access_token":"token"}`))
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	if w.Code != 500 || repo.calls != 1 || strings.Contains(w.Body.String(), "private-database-detail") || strings.Contains(w.Body.String(), `"token"`) {
		t.Fatal("storage error status/redaction mismatch", w.Code)
	}
}

func TestKakaoVerifiedIdentityIssuesOnlyOwnSession(t *testing.T) {
	const id = "f6d03bba-7cf8-46dd-bc23-5c19c8a2d88c"
	repo := &kakaoRepoFake{id: id}
	mux := newKakaoMux(&kakaoAPI{repo: repo, appID: 42, jwtSecret: "synthetic-own-secret", verifier: kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) {
		return auth.KakaoIdentity{UserID: 12, AppID: 42, ExpiresIn: 120}, nil
	})})
	r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(`{"access_token":"synthetic-provider-token"}`))
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, r)
	var reply map[string]string
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &reply) != nil || len(reply) != 2 || reply["user_id"] != id || repo.app != 42 || repo.user != 12 || repo.calls != 1 {
		t.Fatal("verified identity/session contract mismatch", w.Code, repo.calls)
	}
	claims, err := auth.Verify(reply["token"], "synthetic-own-secret")
	if err != nil || claims.Sub != id || claims.Email != "" || reply["token"] == "synthetic-provider-token" || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("own JWT contract mismatch; token redacted")
	}
}

func TestKakaoQueryOrEncodedBodyNeverReachesVerifier(t *testing.T) {
	calls := 0
	repo := &kakaoRepoFake{}
	mux := newKakaoMux(&kakaoAPI{repo: repo, appID: 42, jwtSecret: "synthetic-secret", verifier: kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) {
		calls++
		return auth.KakaoIdentity{}, nil
	})})
	for _, test := range []struct {
		path, encoding string
		want           int
	}{{"/v1/auth/kakao?access_token=synthetic", "", 400}, {"/v1/auth/kakao", "gzip", 415}} {
		r := httptest.NewRequest("POST", test.path, strings.NewReader(`{"access_token":"synthetic"}`))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Content-Encoding", test.encoding)
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != test.want || calls != 0 || repo.calls != 0 {
			t.Fatal("invalid request reached authentication", w.Code, calls, repo.calls)
		}
	}
}
