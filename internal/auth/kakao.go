package auth

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net/http"
	"strconv"
	"time"
	"unicode/utf8"
)

var ErrKakaoNotConfigured = errors.New("Kakao login is not configured")
var ErrKakaoInvalidToken = errors.New("Kakao access token is not valid for this app")
var ErrKakaoUnavailable = errors.New("Kakao verification is temporarily unavailable")

const KakaoTokenInfoURL = "https://kapi.kakao.com/v1/user/access_token_info"
const KakaoMaxTokenBytes = 4096
const KakaoMaxBodyBytes = 16 * 1024

type KakaoIdentity struct {
	UserID    int64
	AppID     int64
	ExpiresIn int64
}

func (i KakaoIdentity) ValidForApp(expected int64) bool {
	return expected > 0 && i.AppID == expected && i.UserID > 0 && i.ExpiresIn > 0
}

func ParseKakaoAppID(raw string) (int64, bool) {
	id, e := strconv.ParseInt(raw, 10, 64)
	if e != nil || id <= 0 || strconv.FormatInt(id, 10) != raw {
		return 0, false
	}
	return id, true
}
func ValidKakaoAccessToken(value string) bool {
	if len(value) < 1 || len(value) > KakaoMaxTokenBytes {
		return false
	}
	for i := range value {
		if value[i] < 0x21 || value[i] > 0x7e {
			return false
		}
	}
	return true
}

// A transport can be supplied in tests, but the endpoint, redirect policy and
// maximum deadline cannot be overridden by request data or environment values.
type KakaoVerifier struct {
	appID  int64
	client *http.Client
}

func NewKakaoVerifier(appID int64, client *http.Client) *KakaoVerifier {
	if client == nil {
		client = &http.Client{Transport: http.DefaultTransport}
	}
	configured := *client
	if configured.Timeout <= 0 || configured.Timeout > 5*time.Second {
		configured.Timeout = 5 * time.Second
	}
	configured.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	return &KakaoVerifier{appID: appID, client: &configured}
}
func (v *KakaoVerifier) Verify(ctx context.Context, token string) (KakaoIdentity, error) {
	empty := KakaoIdentity{}
	if v.appID <= 0 {
		return empty, ErrKakaoNotConfigured
	}
	if !ValidKakaoAccessToken(token) {
		return empty, ErrKakaoInvalidToken
	}
	if ctx.Err() != nil {
		return empty, ErrKakaoUnavailable
	}
	request, e := http.NewRequestWithContext(ctx, http.MethodGet, KakaoTokenInfoURL, nil)
	if e != nil {
		return empty, ErrKakaoUnavailable
	}
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Accept", "application/json")
	response, e := v.client.Do(request)
	if e != nil {
		return empty, ErrKakaoUnavailable
	}
	if response.Body == nil {
		return empty, ErrKakaoUnavailable
	}
	defer response.Body.Close()
	if response.ContentLength > KakaoMaxBodyBytes {
		return empty, ErrKakaoUnavailable
	}
	raw, e := io.ReadAll(io.LimitReader(response.Body, KakaoMaxBodyBytes+1))
	if e != nil || len(raw) > KakaoMaxBodyBytes {
		return empty, ErrKakaoUnavailable
	}
	if response.StatusCode == http.StatusUnauthorized || response.StatusCode == http.StatusForbidden {
		return empty, ErrKakaoInvalidToken
	}
	if response.StatusCode != http.StatusOK {
		// Kakao documents HTTP400/code-1 as transient. Do not turn it into logout.
		if response.StatusCode == http.StatusBadRequest {
			if values, ok := kakaoObject(raw); ok {
				var code int64
				if json.Unmarshal(values["code"], &code) == nil && (code == -2 || code == -401) {
					return empty, ErrKakaoInvalidToken
				}
			}
		}
		return empty, ErrKakaoUnavailable
	}
	contentType, _, e := mime.ParseMediaType(response.Header.Get("Content-Type"))
	if e != nil || contentType != "application/json" {
		return empty, ErrKakaoUnavailable
	}
	values, ok := kakaoObject(raw)
	if !ok {
		return empty, ErrKakaoUnavailable
	}
	var identity KakaoIdentity
	for key, target := range map[string]*int64{"id": &identity.UserID, "app_id": &identity.AppID, "expires_in": &identity.ExpiresIn} {
		value, exists := values[key]
		if !exists || bytes.Equal(bytes.TrimSpace(value), []byte("null")) || json.Unmarshal(value, target) != nil {
			return empty, ErrKakaoUnavailable
		}
	}
	if !identity.ValidForApp(v.appID) {
		return empty, ErrKakaoInvalidToken
	}
	return identity, nil
}

// Unknown provider fields are forward-compatible, but duplicate identity fields,
// non-object documents, malformed UTF8 and trailing documents are never accepted.
func kakaoObject(raw []byte) (map[string]json.RawMessage, bool) {
	if !utf8.Valid(raw) {
		return nil, false
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	token, e := decoder.Token()
	if e != nil || token != json.Delim('{') {
		return nil, false
	}
	values := map[string]json.RawMessage{}
	for decoder.More() {
		token, e = decoder.Token()
		if e != nil {
			return nil, false
		}
		name, ok := token.(string)
		if !ok {
			return nil, false
		}
		if _, exists := values[name]; exists {
			return nil, false
		}
		var value json.RawMessage
		if decoder.Decode(&value) != nil {
			return nil, false
		}
		values[name] = value
	}
	token, e = decoder.Token()
	if e != nil || token != json.Delim('}') {
		return nil, false
	}
	if _, e = decoder.Token(); e != io.EOF {
		return nil, false
	}
	return values, true
}
