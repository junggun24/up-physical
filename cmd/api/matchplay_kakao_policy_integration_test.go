package main

import (
	"context"
	"testing"

	"github.com/google/uuid"
	"github.com/upphysical/backend/internal/matchplay"
)

// All identities and JWTs here are explicitly synthetic inside the isolated
// matchplay_test database. No provider account is verified or seeded in device_qa.
func setPlayFixtureIdentity(t *testing.T, h *playHarness, index int, external string) {
	t.Helper()
	if _, err := h.st.Pool.Exec(context.Background(), `UPDATE users SET external_id=$1 WHERE id=$2`, external, h.users[index]); err != nil {
		t.Fatal("cannot change isolated identity fixture")
	}
}

func TestPlayPostgresNewRankingRejectsNonConfiguredKakaoIdentity(t *testing.T) {
	for _, tc := range []struct {
		name, external string
		index          int
	}{
		{"local_owner", "local:synthetic-owner@example.invalid", 0},
		{"local_opponent", "local:synthetic-opponent@example.invalid", 1},
		{"different_app", "kakao:1655677:123456", 1},
		{"malformed_provider_id", "kakao:1655676:not-numeric", 1},
		{"provider_id_zero", "kakao:1655676:0", 1},
		{"untrusted_prefix", "match-test:synthetic-not-verified", 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := newPlayHarness(t)
			id := h.meeting("singles")
			h.join(id, 1)
			h.accept(id, 1)
			setPlayFixtureIdentity(t, h, tc.index, tc.external)
			rid := uuid.NewString()
			in := matchplay.ResultInput{TeamA: h.users[:1], TeamB: h.users[1:2], Sets: []matchplay.SetScore{{A: 6, B: 2}}}
			h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 400)
			if count, _ := h.ledger(id); count != 0 {
				t.Fatal("ineligible identity created ranking entries")
			}
			var count int
			if err := h.st.Pool.QueryRow(context.Background(), `SELECT count(*) FROM play_results WHERE id=$1`, rid).Scan(&count); err != nil || count != 0 {
				t.Fatal("rejected proposal was still stored")
			}
		})
	}
}

func TestPlayPostgresFinalApprovalRechecksEveryKakaoIdentity(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("doubles")
	for i := 1; i < 4; i++ {
		h.join(id, i)
		h.accept(id, i)
	}
	rid, _ := h.propose(id, "doubles", []matchplay.SetScore{{A: 6, B: 2}})
	for _, user := range h.users[:2] {
		h.request(user, "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil, 200)
	}
	// A previously eligible participant becoming ineligible before the last vote
	// must prevent ALL players' new points, including the still-eligible voters.
	setPlayFixtureIdentity(t, h, 3, "local:synthetic-after-proposal@example.invalid")
	h.request(h.users[2], "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil, 400)
	if count, _ := h.ledger(id); count != 0 {
		t.Fatal("final approval bypassed current all-player eligibility")
	}
}

func TestPlayPostgresMissingKakaoConfigurationCannotCreateNewRanking(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	h.st.OfficialKakaoAppID = 0
	rid := uuid.NewString()
	in := matchplay.ResultInput{TeamA: h.users[:1], TeamB: h.users[1:2], Sets: []matchplay.SetScore{{A: 6, B: 2}}}
	h.request(h.users[0], "PUT", "/meetings/"+id+"/results/"+rid, in, 400)
	if count, _ := h.ledger(id); count != 0 {
		t.Fatal("missing configuration created official points")
	}
}

func TestPlayPostgresConfirmedHistoricalRetryNeverRechecksOrRepostsPoints(t *testing.T) {
	h := newPlayHarness(t)
	id := h.meeting("singles")
	h.join(id, 1)
	h.accept(id, 1)
	rid, _ := h.propose(id, "singles", []matchplay.SetScore{{A: 6, B: 2}})
	for _, user := range h.users[:2] {
		h.request(user, "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil, 200)
	}
	setPlayFixtureIdentity(t, h, 1, "local:synthetic-historical@example.invalid")
	h.request(h.users[1], "PUT", "/meetings/"+id+"/results/"+rid+"/confirm", nil, 200)
	if count, sum := h.ledger(id); count != 2 || sum != 0 {
		t.Fatal("historical retry removed or duplicated points", count, sum)
	}
}
