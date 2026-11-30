package main

import (
	"context"
	"encoding/json"
	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/store"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestAccountPostgresSignupLogin(t *testing.T) {
	dsn := os.Getenv("COMMUNITY_TEST_DSN")
	if dsn == "" {
		t.Skip("isolated COMMUNITY_TEST_DSN not configured")
	}
	if !strings.Contains(dsn, "host=/private/tmp/up-physical-456-pg.") || !strings.Contains(dsn, "dbname=community_test") {
		t.Fatal("isolated community_test database required")
	}
	st, err := store.New(context.Background(), dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	email := "local-test-" + uuid.NewString() + "@example.invalid"
	defer func() {
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM users WHERE external_id=$1`, "local:"+email)
	}()
	s := &server{st: st, jwtSecret: "account-isolated-test-key"}
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/auth/signup", s.handleSignup)
	mux.HandleFunc("POST /v1/auth/login", s.handleLogin)
	request := func(path, password string, want int) map[string]string {
		t.Helper()
		raw, _ := json.Marshal(authReq{Email: email, Password: password})
		r := httptest.NewRequest("POST", "/v1/auth/"+path, strings.NewReader(string(raw)))
		r.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, r)
		if w.Code != want {
			t.Fatalf("%s status%d", path, w.Code)
		}
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("cacheable account response")
		}
		if strings.Contains(w.Body.String(), password) {
			t.Fatal("password leaked")
		}
		var reply map[string]string
		if want == 200 {
			if err := json.Unmarshal(w.Body.Bytes(), &reply); err != nil {
				t.Fatal(err)
			}
		}
		return reply
	}
	signed := request("signup", "test-passphrase-123", 200)
	logged := request("login", "test-passphrase-123", 200)
	if signed["user_id"] == "" || signed["user_id"] != logged["user_id"] {
		t.Fatal("account identity changed")
	}
	claims, err := auth.Verify(logged["token"], s.jwtSecret)
	if err != nil || claims.Sub != signed["user_id"] {
		t.Fatal("invalid issued token", err)
	}
	request("login", "incorrect-password", 401)
	request("signup", "test-passphrase-123", 409)
}
