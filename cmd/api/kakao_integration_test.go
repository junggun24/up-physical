package main

import (
	"context"
	"encoding/json"
	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/store"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

// Actual PostgreSQL concurrency with a synthetic verifier, never a real Kakao
// account/token. Only the dedicated sibling kakao_auth_test database is allowed.
func TestKakaoPostgresConcurrentFirstLoginAndNoLocalMerge(t *testing.T) {
	dsn := os.Getenv("KAKAO_TEST_DSN")
	if dsn == "" {
		t.Skip("KAKAO_TEST_DSN not configured; real PostgreSQL check not run")
	}
	if !strings.Contains(dsn, "host=/private/tmp/up-physical-456-pg.") || !strings.Contains(dsn, "dbname=kakao_auth_test") {
		t.Fatal("isolated kakao_auth_test database required")
	}
	ctx := context.Background()
	st, e := store.New(ctx, dsn)
	if e != nil {
		t.Fatal("cannot open dedicated Kakao test database")
	}
	defer st.Close()
	appID := int64(4242)
	providerUser := time.Now().UnixNano()
	localEmail := "kakao-local-" + uuid.NewString() + "@example.invalid"
	passwordHash, e := auth.HashPassword("synthetic-local-test-password")
	if e != nil {
		t.Fatal("test password setup")
	}
	local, e := st.CreateLocalUser(ctx, localEmail, passwordHash)
	if e != nil {
		t.Fatal("local account setup")
	}
	externalIDs := []string{kakaoExternalTestID(appID, providerUser), kakaoExternalTestID(appID+1, providerUser), kakaoExternalTestID(appID, providerUser+1)}
	defer func() {
		_, _ = st.Pool.Exec(ctx, `DELETE FROM users WHERE external_id=ANY($1::text[]) OR id=$2`, externalIDs, local)
	}()
	verifier := kakaoVerifierFunc(func(context.Context, string) (auth.KakaoIdentity, error) {
		return auth.KakaoIdentity{UserID: providerUser, AppID: appID, ExpiresIn: 120}, nil
	})
	mux := newKakaoMux(&kakaoAPI{repo: st, verifier: verifier, appID: appID, jwtSecret: "synthetic-kakao-test-JWT-key"})
	type outcome struct {
		id string
		ok bool
	}
	output := make(chan outcome, 24)
	var wg sync.WaitGroup
	for i := 0; i < 24; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			r := httptest.NewRequest("POST", "/v1/auth/kakao", strings.NewReader(`{"access_token":"synthetic-kakao-opaque-token"}`))
			r.Header.Set("Content-Type", "application/json")
			w := httptest.NewRecorder()
			mux.ServeHTTP(w, r)
			var reply struct {
				Token  string `json:"token"`
				UserID string `json:"user_id"`
			}
			if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &reply) != nil {
				output <- outcome{}
				return
			}
			claims, e := auth.Verify(reply.Token, "synthetic-kakao-test-JWT-key")
			output <- outcome{id: reply.UserID, ok: e == nil && claims.Sub == reply.UserID && claims.Email == "" && w.Header().Get("Cache-Control") == "no-store"}
		}()
	}
	wg.Wait()
	close(output)
	identity := ""
	for result := range output {
		if !result.ok {
			t.Fatal("concurrent login/JWT failed without logging token")
		}
		if identity == "" {
			identity = result.id
		}
		if identity != result.id {
			t.Fatal("first login created multiple identities")
		}
	}
	if identity == local {
		t.Fatal("Kakao identity merged with local account")
	}
	var rows int
	e = st.Pool.QueryRow(ctx, `SELECT count(*) FROM users WHERE external_id=$1 AND email IS NULL AND password_hash IS NULL`, externalIDs[0]).Scan(&rows)
	if e != nil || rows != 1 {
		t.Fatal("social identity row is not unique or stores local credentials")
	}
	localID, hash, e := st.GetLocalUserByEmail(ctx, localEmail)
	if e != nil || localID != local || hash != passwordHash {
		t.Fatal("local account changed")
	}
	differentApp, e := st.FindOrCreateKakaoUser(ctx, appID+1, providerUser)
	if e != nil || differentApp == identity || differentApp == local {
		t.Fatal("app scope identity collision")
	}
	differentUser, e := st.FindOrCreateKakaoUser(ctx, appID, providerUser+1)
	if e != nil || differentUser == identity || differentUser == differentApp || differentUser == local {
		t.Fatal("provider user scope identity collision")
	}
}
func kakaoExternalTestID(app, user int64) string {
	return "kakao:" + strconv.FormatInt(app, 10) + ":" + strconv.FormatInt(user, 10)
}
