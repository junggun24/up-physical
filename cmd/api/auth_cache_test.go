package main

import (
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAccountResponsesAreNeverCacheable(t *testing.T) {
	s := &server{jwtSecret: "local-test-key"}
	for _, handler := range []func(*httptest.ResponseRecorder){
		func(w *httptest.ResponseRecorder) {
			s.handleLogin(w, httptest.NewRequest("POST", "/v1/auth/login", strings.NewReader("{}")))
		},
		func(w *httptest.ResponseRecorder) {
			s.handleSignup(w, httptest.NewRequest("POST", "/v1/auth/signup", strings.NewReader("{}")))
		},
		func(w *httptest.ResponseRecorder) {
			issueToken(w, "local-test-key", "24b85375-71f5-4e5e-a3bc-a124da6345fd", "private@example.invalid")
		},
	} {
		w := httptest.NewRecorder()
		handler(w)
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("account response can be cached", w.Code)
		}
	}
}
