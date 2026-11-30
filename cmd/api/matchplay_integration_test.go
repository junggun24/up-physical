package main

import (
	"context"
	"encoding/json"
	"fmt"
	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/upphysical/backend/internal/auth"
	"github.com/upphysical/backend/internal/matchplay"
	"github.com/upphysical/backend/internal/store"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

type playHarness struct {
	t      *testing.T
	st     *store.Store
	mux    *http.ServeMux
	users  []string
	tokens map[string]string
}

// Trusted synthetic provider identities exist only inside matchplay_test. These
// fixtures exercise the server's ranking eligibility policy, not Kakao itself.
const playFixtureKakaoAppID int64 = 1655676

func newPlayHarness(t *testing.T) *playHarness {
	t.Helper()
	dsn := os.Getenv("MATCHPLAY_TEST_DSN")
	if dsn == "" {
		t.Skip("MATCHPLAY_TEST_DSN not configured; real PostgreSQL test not run")
	}
	config, parseErr := pgxpool.ParseConfig(dsn)
	if parseErr != nil || !strings.HasPrefix(config.ConnConfig.Host, "/private/tmp/up-physical-456-pg.") || (config.ConnConfig.Database != "matchplay_test" && config.ConnConfig.Database != "nickname_owner_validation_test") {
		t.Fatal("exact approved isolated fixture database required")
	}

	st, e := store.New(context.Background(), dsn)
	if e != nil {
		t.Fatal(e)
	}
	st.OfficialKakaoAppID = playFixtureKakaoAppID
	h := &playHarness{t: t, st: st, mux: http.NewServeMux(), tokens: map[string]string{}}
	s := &server{jwtSecret: "matchplay-local-test-only"}
	(&matchplayAPI{repo: st, authenticate: s.resolveUserID}).routes(h.mux)
	providerBase := time.Now().UnixNano()
	for i := 0; i < 6; i++ {
		id := uuid.NewString()
		h.users = append(h.users, id)
		external := "kakao:" + strconv.FormatInt(playFixtureKakaoAppID, 10) + ":" + strconv.FormatInt(providerBase+int64(i), 10)
		_, e = st.Pool.Exec(context.Background(), `INSERT INTO users(id,external_id) VALUES($1,$2)`, id, external)
		if e != nil {
			t.Fatal(e)
		}
		h.tokens[id], e = auth.Sign(id, "private@example.invalid", s.jwtSecret, time.Hour)
		if e != nil {
			t.Fatal(e)
		}
	}
	t.Cleanup(func() {
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM play_review_holds WHERE user_id=ANY($1::uuid[])`, h.users)
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM play_ranking_ledger WHERE user_id=ANY($1::uuid[])`, h.users)
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM play_meetings WHERE host_id=ANY($1::uuid[])`, h.users)
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM community_blocks WHERE owner_id=ANY($1::uuid[]) OR user_id=ANY($1::uuid[])`, h.users)
		_, _ = st.Pool.Exec(context.Background(), `DELETE FROM users WHERE id=ANY($1::uuid[])`, h.users)
		st.Close()
	})
	return h
}
func (h *playHarness) call(user, method, path string, body any) (int, string) {
	var raw string
	if body != nil {
		b, _ := json.Marshal(body)
		raw = string(b)
	}
	r := httptest.NewRequest(method, "/v1/play"+path, strings.NewReader(raw))
	r.Header.Set("Authorization", "Bearer "+h.tokens[user])
	if body != nil {
		r.Header.Set("Content-Type", "application/json")
	}
	w := httptest.NewRecorder()
	h.mux.ServeHTTP(w, r)
	return w.Code, w.Body.String()
}
func (h *playHarness) request(user, method, path string, body any, want int) string {
	h.t.Helper()
	code, raw := h.call(user, method, path, body)
	if code != want {
		h.t.Fatalf("%s %s got%d want%d: %s", method, path, code, want, raw)
	}
	if strings.Contains(raw, "private@example.invalid") || strings.Contains(raw, "matchplay-local-test-only") {
		h.t.Fatal("private authentication data leaked")
	}
	return raw
}
func (h *playHarness) meeting(mode string) string {
	h.t.Helper()
	id := uuid.NewString()
	h.request(h.users[0], "PUT", "/meetings/"+id, matchplay.MeetingInput{Region: "seoul", Mode: mode, Title: "테니스 연습", Court: "공개할 코트", StartsAt: time.Now().Add(-time.Hour).UTC(), DisplayName: "호스트"}, 200)
	return id
}
func (h *playHarness) join(id string, index int) {
	h.t.Helper()
	h.request(h.users[index], "PUT", "/meetings/"+id+"/applications", matchplay.JoinInput{DisplayName: fmt.Sprintf("선수%d", index)}, 200)
}
func (h *playHarness) accept(id string, index int) {
	h.t.Helper()
	h.request(h.users[0], "PUT", "/meetings/"+id+"/members/"+h.users[index]+"/accept", nil, 200)
}
func (h *playHarness) propose(id, mode string, sets []matchplay.SetScore) (string, matchplay.ResultInput) {
	h.t.Helper()
	n := matchplay.Capacity(mode) / 2
	in := matchplay.ResultInput{TeamA: h.users[:n], TeamB: h.users[n : 2*n], Sets: sets}
	rid := uuid.NewString()
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 200)
	return rid, in
}
func (h *playHarness) ledger(meeting string) (count, sum int) {
	h.t.Helper()
	e := h.st.Pool.QueryRow(context.Background(), `SELECT count(*)::int,COALESCE(sum(delta),0)::int FROM play_ranking_ledger WHERE meeting_id=$1`, meeting).Scan(&count, &sum)
	if e != nil {
		h.t.Fatal(e)
	}
	return
}

func TestPlayPostgresConcurrentLastSeatAndExactlyOnceResults(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.join(id, 2)
	codes := make(chan int, 2)
	var wg sync.WaitGroup
	for _, index := range []int{1, 2} {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			code, _ := h.call(h.users[0], "PUT", "/meetings/"+id+"/members/"+h.users[i]+"/accept", nil)
			codes <- code
		}(index)
	}
	wg.Wait()
	close(codes)
	got := map[int]int{}
	for code := range codes {
		got[code]++
	}
	if got[200] != 1 || got[409] != 1 {
		t.Fatal("last seat was not atomic", got)
	}
	raw := h.request(h.users[0], "GET", "/meetings/"+id, nil, 200)
	var response struct {
		Meeting matchplay.Meeting `json:"meeting"`
	}
	if e := json.Unmarshal([]byte(raw), &response); e != nil {
		t.Fatal(e)
	}
	accepted := ""
	for _, p := range response.Meeting.Members {
		if p.State == "accepted" && p.UserID != h.users[0] {
			accepted = p.UserID
		}
	}
	if response.Meeting.Accepted != 2 || accepted == "" {
		t.Fatal("roster/capacity")
	}
	rid := uuid.NewString()
	in := matchplay.ResultInput{TeamA: []string{h.users[0]}, TeamB: []string{accepted}, Sets: []matchplay.SetScore{{A: 6, B: 2}, {A: 4, B: 6}}}
	h.request(h.users[5], "PUT", "/meetings/"+id+"/results/"+rid, in, 404)
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 200)
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 200)
	h.request(h.users[0], "DELETE", "/meetings/"+id+"/members/"+accepted, nil, 409)
	h.request(accepted, "DELETE", "/meetings/"+id+"/applications", nil, 409)
	if count, _ := h.ledger(id); count != 0 {
		t.Fatal("unconfirmed score was posted")
	}
	for _, user := range []string{h.users[0], accepted, h.users[0], accepted} {
		wg.Add(1)
		go func(u string) {
			defer wg.Done()
			code, body := h.call(u, "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil)
			if code != 200 {
				t.Errorf("confirm%d %s", code, body)
			}
		}(user)
	}
	wg.Wait()
	if count, sum := h.ledger(id); count != 2 || sum != 0 {
		t.Fatal("exactly once/zero sum failed", count, sum)
	}
	var delta int
	if e := h.st.Pool.QueryRow(context.Background(), `SELECT delta FROM play_ranking_ledger WHERE meeting_id=$1 AND user_id=$2`, id, h.users[0]).Scan(&delta); e != nil || delta != 2 {
		t.Fatal("all-set game difference not posted", delta, e)
	}
	h.request(h.users[0], "DELETE", "/meetings/"+id, nil, 409)
	rank := h.request(h.users[0], "GET", "/rankings?region=seoul&mode=singles", nil, 200)
	if !strings.Contains(rank, `"points":2`) {
		t.Fatal(rank)
	}
	if e := h.st.SetCommunityBlock(context.Background(), h.users[0], accepted, true); e != nil {
		t.Fatal(e)
	}
	hidden := h.request(h.users[0], "GET", "/rankings?region=seoul&mode=singles", nil, 200)
	if strings.Contains(hidden, accepted) {
		t.Fatal("blocked ranking row visible")
	}
	if count, sum := h.ledger(id); count != 2 || sum != 0 {
		t.Fatal("block changed historical points")
	}
}

func TestPlayPostgresExistingParticipantsCanRejectAfterBlock(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	rid, _ := h.propose(id, "singles", []matchplay.SetScore{{A: 6, B: 2}})
	if e := h.st.SetCommunityBlock(context.Background(), h.users[0], h.users[1], true); e != nil {
		t.Fatal(e)
	}
	h.request(h.users[0], "GET", "/meetings/"+id, nil, 200)
	h.request(h.users[1], "GET", "/meetings/"+id, nil, 200)
	mine := h.request(h.users[1], "GET", "/meetings?region=seoul&mode=singles&mine=true", nil, 200)
	if !strings.Contains(mine, id) {
		t.Fatal("accepted history lost after block")
	}
	h.request(h.users[1], "PUT", "/meetings/"+id+"/results/"+rid+"/reject", nil, 200)
	h.request(h.users[1], "PUT", "/meetings/"+id+"/results/"+rid+"/reject", nil, 200)
	if count, _ := h.ledger(id); count != 0 {
		t.Fatal("rejected blocked result changed ranking")
	}
	h.request(h.users[1], "DELETE", "/meetings/"+id+"/applications", nil, 200)
	h.request(h.users[1], "PUT", "/meetings/"+id+"/applications", matchplay.JoinInput{}, 404)
}

func TestPlayPostgresApprovalCanBeRejectedBeforeFinalConfirmation(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	rid, _ := h.propose(id, "singles", []matchplay.SetScore{{A: 6, B: 2}})
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil, 200)
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid+"/reject", nil, 200)
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid+"/reject", nil, 200)
	if count, _ := h.ledger(id); count != 0 {
		t.Fatal("rejected points posted")
	}
	h.propose(id, "singles", []matchplay.SetScore{{A: 7, B: 5}})
}

func TestPlayPostgresDoublesBlocksAcrossOtherParticipantsAndEveryPlayerGetsTeamDelta(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("doubles")
	for _, i := range []int{1, 2, 3} {
		h.join(id, i)
	}
	h.accept(id, 1)
	if e := h.st.SetCommunityBlock(context.Background(), h.users[1], h.users[2], true); e != nil {
		t.Fatal(e)
	}
	h.request(h.users[0], "PUT", "/meetings/"+id+"/members/"+h.users[2]+"/accept", nil, 404)
	if e := h.st.SetCommunityBlock(context.Background(), h.users[1], h.users[2], false); e != nil {
		t.Fatal(e)
	}
	h.accept(id, 2)
	h.accept(id, 3)
	rid, _ := h.propose(id, "doubles", []matchplay.SetScore{{A: 6, B: 2}})
	var wg sync.WaitGroup
	for _, user := range h.users[:4] {
		wg.Add(1)
		go func(u string) {
			defer wg.Done()
			code, raw := h.call(u, "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil)
			if code != 200 {
				t.Errorf("%d %s", code, raw)
			}
		}(user)
	}
	wg.Wait()
	if count, sum := h.ledger(id); count != 4 || sum != 0 {
		t.Fatal("doubles ledger", count, sum)
	}
	for i, user := range h.users[:4] {
		var points int
		e := h.st.Pool.QueryRow(context.Background(), `SELECT delta FROM play_ranking_ledger WHERE meeting_id=$1 AND user_id=$2`, id, user).Scan(&points)
		want := 4
		if i >= 2 {
			want = -4
		}
		if e != nil || points != want {
			t.Fatal("doubles per-player delta", points, want, e)
		}
	}
}

func TestPlayPostgresFormerParticipantCannotReadLaterPrivateResult(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	h.request(h.users[1], "DELETE", "/meetings/"+id+"/applications", nil, 200)
	h.join(id, 2)
	h.accept(id, 2)
	rid := uuid.NewString()
	in := matchplay.ResultInput{TeamA: []string{h.users[0]}, TeamB: []string{h.users[2]}, Sets: []matchplay.SetScore{{A: 6, B: 2}}}
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 200)
	var former, current struct {
		Meeting matchplay.Meeting `json:"meeting"`
	}
	if e := json.Unmarshal([]byte(h.request(h.users[1], "GET", "/meetings/"+id, nil, 200)), &former); e != nil {
		t.Fatal(e)
	}
	if former.Meeting.Result != nil {
		t.Fatal("former participant saw unrelated later private score")
	}
	if e := json.Unmarshal([]byte(h.request(h.users[2], "GET", "/meetings/"+id, nil, 200)), &current); e != nil {
		t.Fatal(e)
	}
	if current.Meeting.Result == nil || current.Meeting.Result.ID != rid {
		t.Fatal("actual participant lost their result")
	}
}
