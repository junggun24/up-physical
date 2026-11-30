package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/capture"
	"io"
	"mime"
	"net/http"
	"unicode/utf8"
)

type kakaoUserRepo interface {
	FindOrCreateKakaoUser(context.Context, int64, int64) (string, error)
}
type kakaoTokenVerifier interface {
	Verify(context.Context, string) (auth.KakaoIdentity, error)
}
type kakaoAPI struct {
	repo      kakaoUserRepo
	verifier  kakaoTokenVerifier
	appID     int64
	jwtSecret string
}

func (a *kakaoAPI) routes(mux *http.ServeMux) { mux.HandleFunc("POST /v1/auth/kakao", a.login) }
func (a *kakaoAPI) login(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if a.appID <= 0 || a.jwtSecret == "" || a.verifier == nil || a.repo == nil {
		writeProblem(w, 503, "kakao_not_configured", "카카오 로그인 설정이 준비되지 않았습니다")
		return
	}
	token, status := readKakaoInput(w, r)
	if status != 0 {
		switch status {
		case 413:
			writeProblem(w, 413, "kakao_input_too_large", "로그인 요청이 너무 큽니다")
		case 415:
			writeProblem(w, 415, "kakao_json_only", "JSON 로그인 요청만 사용할 수 있습니다")
		default:
			writeProblem(w, 400, "invalid_kakao_input", "카카오 로그인 요청 형식을 확인해 주세요")
		}
		return
	}
	identity, e := a.verifier.Verify(r.Context(), token)
	if e != nil {
		switch {
		case errors.Is(e, auth.ErrKakaoInvalidToken):
			writeProblem(w, 401, "invalid_kakao_token", "카카오 로그인 정보를 다시 확인해 주세요")
		case errors.Is(e, auth.ErrKakaoNotConfigured):
			writeProblem(w, 503, "kakao_not_configured", "카카오 로그인 설정이 준비되지 않았습니다")
		default:
			writeProblem(w, 502, "kakao_unavailable", "카카오 로그인을 잠시 후 다시 시도해 주세요")
		}
		return
	}
	// Recheck the verifier's result at the account boundary, including injected
	// verifier implementations. Client-supplied identity/email is never used.
	if !identity.ValidForApp(a.appID) {
		writeProblem(w, 401, "invalid_kakao_token", "카카오 로그인 정보를 다시 확인해 주세요")
		return
	}
	if r.Context().Err() != nil {
		writeProblem(w, 502, "kakao_cancelled", "로그인 요청이 취소됐습니다")
		return
	}
	user, e := a.repo.FindOrCreateKakaoUser(r.Context(), identity.AppID, identity.UserID)
	if e != nil || !capture.ValidID(user) {
		writeProblem(w, 500, "kakao_account_unavailable", "로그인 계정을 준비하지 못했습니다")
		return
	}
	if r.Context().Err() != nil {
		writeProblem(w, 502, "kakao_cancelled", "로그인 요청이 취소됐습니다")
		return
	}
	issueToken(w, a.jwtSecret, user, "")
}

// Decode exactly one non-null string field without reflecting token contents in
// parse errors. A token in a query, form, arbitrary identity or email is invalid.
func readKakaoInput(w http.ResponseWriter, r *http.Request) (string, int) {
	if r.URL.RawQuery != "" {
		return "", 400
	}
	typ, _, e := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if e != nil || typ != "application/json" || r.Header.Get("Content-Encoding") != "" {
		return "", 415
	}
	if r.ContentLength > auth.KakaoMaxBodyBytes {
		return "", 413
	}
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, auth.KakaoMaxBodyBytes))
	if e != nil {
		var oversized *http.MaxBytesError
		if errors.As(e, &oversized) {
			return "", 413
		}
		return "", 400
	}
	if !utf8.Valid(raw) {
		return "", 400
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	first, e := decoder.Token()
	if e != nil || first != json.Delim('{') {
		return "", 400
	}
	seen := false
	var token *string
	for decoder.More() {
		key, e := decoder.Token()
		if e != nil || key != "access_token" || seen {
			return "", 400
		}
		seen = true
		if decoder.Decode(&token) != nil || token == nil {
			return "", 400
		}
	}
	last, e := decoder.Token()
	if e != nil || last != json.Delim('}') {
		return "", 400
	}
	if _, e = decoder.Token(); e != io.EOF || !seen || token == nil || !auth.ValidKakaoAccessToken(*token) {
		return "", 400
	}
	return *token, 0
}
