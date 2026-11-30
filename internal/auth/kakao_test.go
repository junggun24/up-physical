package auth

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

type kakaoRoundTrip func(*http.Request) (*http.Response, error)

func (f kakaoRoundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
func kakaoReply(status int, body string) *http.Response {
	return &http.Response{StatusCode: status, Header: http.Header{"Content-Type": []string{"application/json;charset=UTF-8"}}, Body: io.NopCloser(strings.NewReader(body)), ContentLength: int64(len(body))}
}

func TestKakaoFixedEndpointAndAudience(t *testing.T) {
	calls := 0
	client := &http.Client{Transport: kakaoRoundTrip(func(r *http.Request) (*http.Response, error) {
		calls++
		if r.Method != "GET" || r.URL.String() != "https://kapi.kakao.com/v1/user/access_token_info" || r.Header.Get("Authorization") != "Bearer synthetic-opaque-token" {
			t.Fatal("unexpected provider request")
		}
		return kakaoReply(200, `{"id":123456789,"app_id":42,"expires_in":120}`), nil
	})}
	got, e := NewKakaoVerifier(42, client).Verify(context.Background(), "synthetic-opaque-token")
	if e != nil || got.UserID != 123456789 || got.AppID != 42 || got.ExpiresIn != 120 || calls != 1 {
		t.Fatal(got, e, calls)
	}
}
func TestKakaoConfigAndTokenInputFailClosedBeforeNetwork(t *testing.T) {
	for _, s := range []string{"", "0", "-1", "01", "+1", " 1", "1 ", "1.0", "9223372036854775808", "not-configured"} {
		if _, ok := ParseKakaoAppID(s); ok {
			t.Fatalf("bad configuration accepted%q", s)
		}
	}
	if id, ok := ParseKakaoAppID("42"); !ok || id != 42 {
		t.Fatal(id, ok)
	}
	client := &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) { t.Fatal("unexpected network"); return nil, nil })}
	if _, e := NewKakaoVerifier(0, client).Verify(context.Background(), "token"); !errors.Is(e, ErrKakaoNotConfigured) {
		t.Fatal(e)
	}
	for _, s := range []string{"", " token", "token ", "a\r\nInjected:x", "a\tb", "한글", strings.Repeat("a", 4097)} {
		if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), s); !errors.Is(e, ErrKakaoInvalidToken) {
			t.Fatalf("bad token accepted:%v", e)
		}
	}
}
func TestKakaoMalformedExpiredOrDifferentAppIsRejected(t *testing.T) {
	for _, body := range []string{`{"id":1,"app_id":43,"expires_in":10}`, `{"id":1,"app_id":42,"expires_in":0}`, `{"id":0,"app_id":42,"expires_in":1}`, `{"id":"1","app_id":42,"expires_in":1}`, `{"id":1.0,"app_id":42,"expires_in":1}`, `{"id":1,"app_id":42}`, `{"id":1,"id":2,"app_id":42,"expires_in":1}`, `{"id":1,"app_id":42,"expires_in":1} {}`, `{"id":9223372036854775808,"app_id":42,"expires_in":1}`} {
		client := &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) { return kakaoReply(200, body), nil })}
		if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); e == nil {
			t.Fatal("invalid provider response accepted", body)
		}
	}
}
func TestKakaoRedirectTimeoutAndOversizeAreBoundedWithoutRawErrors(t *testing.T) {
	calls := 0
	client := &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) {
		calls++
		r := kakaoReply(302, "redirect")
		r.Header.Set("Location", "https://different.invalid/steal")
		return r, nil
	})}
	if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); !errors.Is(e, ErrKakaoUnavailable) || calls != 1 {
		t.Fatal("redirect followed or accepted", calls, e)
	}
	client = &http.Client{Timeout: 10 * time.Millisecond, Transport: kakaoRoundTrip(func(r *http.Request) (*http.Response, error) { <-r.Context().Done(); return nil, r.Context().Err() })}
	if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); !errors.Is(e, ErrKakaoUnavailable) {
		t.Fatal(e)
	}
	client = &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) {
		return kakaoReply(200, strings.Repeat("x", 16*1024+1)), nil
	})}
	if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); !errors.Is(e, ErrKakaoUnavailable) {
		t.Fatal(e)
	}
	client = &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) { return nil, fmt.Errorf("sensitive-provider-secret") })}
	if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); e == nil || strings.Contains(e.Error(), "sensitive-provider-secret") {
		t.Fatal("raw error escaped")
	}
}
func TestKakaoTransientErrorIsDifferentFromInvalidToken(t *testing.T) {
	for _, test := range []struct {
		status int
		body   string
		want   error
	}{{401, `{"code":-401,"msg":"private provider detail"}`, ErrKakaoInvalidToken}, {400, `{"code":-1}`, ErrKakaoUnavailable}, {400, `{"code":-2}`, ErrKakaoInvalidToken}, {429, `{}`, ErrKakaoUnavailable}, {500, `{}`, ErrKakaoUnavailable}} {
		client := &http.Client{Transport: kakaoRoundTrip(func(*http.Request) (*http.Response, error) { return kakaoReply(test.status, test.body), nil })}
		if _, e := NewKakaoVerifier(42, client).Verify(context.Background(), "token"); !errors.Is(e, test.want) {
			t.Fatal(test.status, e)
		}
	}
}
