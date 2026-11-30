package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"github.com/upphysical/backend/internal/matchplay"
	pr "github.com/upphysical/backend/internal/personalrecords"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

type personalRecordsRepo interface {
	PersonalRecord(context.Context, string, string) (pr.Record, error)
	ListPersonalRecordsPage(context.Context, string, pr.Query) (pr.Page, error)
	PutPersonalRecord(context.Context, string, string, pr.Input) (pr.Record, error)
	HidePersonalRecord(context.Context, string, string) (bool, error)
	PutPersonalOverlay(context.Context, string, string, pr.OverlayInput) (pr.Record, error)
	PersonalHistory(context.Context, string, string) ([]pr.Proposal, error)
	PersonalGuests(context.Context, string) ([]pr.Guest, error)
	PutPersonalGuest(context.Context, string, string, string) (pr.Guest, error)
	CreatePersonalInvite(context.Context, string, string) (pr.Invite, error)
	RequestPersonalClaim(context.Context, string, pr.ClaimInput) (pr.Claim, error)
	DecidePersonalClaim(context.Context, string, string, string, pr.ClaimApproval, bool) (pr.Guest, error)
	ProposePersonalResult(context.Context, string, string, pr.ProposalInput) (pr.Record, error)
	VotePersonalResult(context.Context, string, string, string, string) (pr.Record, error)
	ImportLegacyPersonalRecord(context.Context, string, string) (pr.Record, error)
}
type personalRecordsAPI struct {
	repo         personalRecordsRepo
	authenticate func(context.Context, *http.Request) (string, bool)
}
type personalHandler func(http.ResponseWriter, *http.Request, string) error

func (a *personalRecordsAPI) routes(mux *http.ServeMux) {
	for path, h := range map[string]personalHandler{
		"GET /v1/records": a.list, "GET /v1/records/{record}": a.get, "PUT /v1/records/{record}": a.put, "DELETE /v1/records/{record}": a.hide,
		"PUT /v1/records/{record}/personal": a.overlay, "GET /v1/records/{record}/history": a.history,
		"GET /v1/records/guests": a.guests, "PUT /v1/records/guests/{guest}/profile": a.guest, "POST /v1/records/guests/{guest}/invite": a.invite,
		"POST /v1/records/claims": a.claim, "PUT /v1/records/guests/{guest}/claims/{claim}/approve": a.decide, "PUT /v1/records/guests/{guest}/claims/{claim}/reject": a.decide,
		"POST /v1/records/{record}/proposals": a.propose, "PUT /v1/records/{record}/proposals/{proposal}/confirm": a.vote, "PUT /v1/records/{record}/proposals/{proposal}/reject": a.vote, "PUT /v1/records/{record}/proposals/{proposal}/cancel": a.vote,
		"POST /v1/records/legacy/{meeting}/import": a.legacy,
	} {
		mux.HandleFunc(path, a.authorize(h))
	}
}
func (a *personalRecordsAPI) authorize(h personalHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		user, ok := a.authenticate(r.Context(), r)
		if !ok || !capture.ValidID(user) {
			writeProblem(w, 401, "unauthorized", "로그인이 필요합니다")
			return
		}
		for _, key := range []string{"record", "guest", "claim", "proposal", "meeting"} {
			if v := r.PathValue(key); v != "" && !capture.ValidID(v) {
				writeProblem(w, 400, "invalid_record", "식별자를 확인해 주세요")
				return
			}
		}
		if r.URL.RawQuery != "" && !(r.Method == "GET" && r.URL.Path == "/v1/records") {
			writeProblem(w, 400, "invalid_record", "지원하지 않는 조회 조건입니다")
			return
		}
		e := h(w, r, user)
		if e == nil {
			return
		}
		var size *http.MaxBytesError
		switch {
		case errors.Is(e, unsupportedMotionContent):
			writeProblem(w, 415, "json_only", "JSON만 사용할 수 있습니다")
		case errors.As(e, &size):
			writeProblem(w, 413, "record_too_large", "요청이 너무 큽니다")
		case errors.Is(e, pr.Ineligible):
			writeProblem(w, 400, "kakao_participants_required", "공식 랭킹은 연결된 카카오 참가자 전원이 필요합니다")
		case errors.Is(e, matchplay.Invalid):
			writeProblem(w, 400, "invalid_record", "기록 형식과 점수를 확인해 주세요")
		case errors.Is(e, matchplay.Missing):
			writeProblem(w, 404, "record_unavailable", "기록 또는 연결 요청을 찾을 수 없습니다")
		case errors.Is(e, matchplay.Conflict):
			writeProblem(w, 409, "record_conflict", "기록·연결 범위·확인 버전이 바뀌었습니다. 새로고침해 주세요")
		default:
			writeProblem(w, 500, "record_storage", "기록을 처리하지 못했습니다")
		}
	}
}

// Enforce required top-level fields as well as the shared recursive duplicate,
// null, UTF8 and unknown-field checks. Raw bodies and errors are never logged.
func personalBody(w http.ResponseWriter, r *http.Request, out any, keys ...string) error {
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, matchplay.MaxBodyBytes))
	if e != nil {
		return e
	}
	copy := r.Clone(r.Context())
	copy.Body = io.NopCloser(bytes.NewReader(raw))
	copy.ContentLength = int64(len(raw))
	if e = playBody(w, copy, out); e != nil {
		return e
	}
	var values map[string]json.RawMessage
	if json.Unmarshal(raw, &values) != nil {
		return pr.Invalid
	}
	if len(values) != len(keys) {
		return pr.Invalid
	}
	for _, k := range keys {
		if _, ok := values[k]; !ok {
			return pr.Invalid
		}
	}
	// A missing game must not silently turn into a zero through Go zero values.
	if rawSets, ok := values["sets"]; ok {
		var sets []map[string]json.RawMessage
		if json.Unmarshal(rawSets, &sets) != nil {
			return pr.Invalid
		}
		for _, set := range sets {
			if len(set) != 2 || set["a"] == nil || set["b"] == nil {
				return pr.Invalid
			}
		}
	}
	return nil
}
func personalReply(w http.ResponseWriter, key string, value any) {
	writeJSON(w, 200, map[string]any{key: value})
}
func (a *personalRecordsAPI) list(w http.ResponseWriter, r *http.Request, u string) error {
	q := pr.Query{Limit: 30}
	if len(r.URL.RawQuery) > 512 {
		return pr.Invalid
	}
	values, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil {
		return pr.Invalid
	}
	for key, list := range values {
		if len(list) != 1 || list[0] == "" {
			return pr.Invalid
		}
		switch key {
		case "limit":
			q.Limit, e = strconv.Atoi(list[0])
			if e != nil || q.Limit < 1 || q.Limit > 100 {
				return pr.Invalid
			}
		case "cursor":
			q.BeforeTime, q.BeforeID, e = matchplay.DecodeCursor(list[0])
			if e != nil {
				return pr.Invalid
			}
		default:
			return pr.Invalid
		}
	}
	raw, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(raw) > 0 {
		return pr.Invalid
	}
	v, e := a.repo.ListPersonalRecordsPage(r.Context(), u, q)
	if e == nil {
		writeJSON(w, 200, v)
	}
	return e
}
func (a *personalRecordsAPI) get(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	v, e := a.repo.PersonalRecord(r.Context(), u, r.PathValue("record"))
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *personalRecordsAPI) put(w http.ResponseWriter, r *http.Request, u string) error {
	var in pr.Input
	if e := personalBody(w, r, &in, "base_revision", "mode", "played_at", "region", "court", "note", "participants", "sets"); e != nil {
		return e
	}
	if e := in.Validate(u); e != nil {
		return e
	}
	v, e := a.repo.PutPersonalRecord(r.Context(), u, r.PathValue("record"), in)
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *personalRecordsAPI) hide(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	_, e := a.repo.HidePersonalRecord(r.Context(), u, r.PathValue("record"))
	if e == nil {
		w.WriteHeader(204)
	}
	return e
}
func (a *personalRecordsAPI) overlay(w http.ResponseWriter, r *http.Request, u string) error {
	var in pr.OverlayInput
	if e := personalBody(w, r, &in, "base_revision", "sets", "note"); e != nil {
		return e
	}
	v, e := a.repo.PutPersonalOverlay(r.Context(), u, r.PathValue("record"), in)
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *personalRecordsAPI) history(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	v, e := a.repo.PersonalHistory(r.Context(), u, r.PathValue("record"))
	if e == nil {
		personalReply(w, "proposals", v)
	}
	return e
}
func (a *personalRecordsAPI) guests(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	v, e := a.repo.PersonalGuests(r.Context(), u)
	if e == nil {
		personalReply(w, "guests", v)
	}
	return e
}
func (a *personalRecordsAPI) guest(w http.ResponseWriter, r *http.Request, u string) error {
	var in struct {
		Alias string `json:"alias"`
	}
	if e := personalBody(w, r, &in, "alias"); e != nil {
		return e
	}
	v, e := a.repo.PutPersonalGuest(r.Context(), u, r.PathValue("guest"), in.Alias)
	if e == nil {
		personalReply(w, "guest", v)
	}
	return e
}
func (a *personalRecordsAPI) invite(w http.ResponseWriter, r *http.Request, u string) error {
	var empty struct{}
	if e := personalBody(w, r, &empty); e != nil {
		return e
	}
	v, e := a.repo.CreatePersonalInvite(r.Context(), u, r.PathValue("guest"))
	if e == nil {
		writeJSON(w, 200, v)
	}
	return e
}
func (a *personalRecordsAPI) claim(w http.ResponseWriter, r *http.Request, u string) error {
	var in pr.ClaimInput
	if e := personalBody(w, r, &in, "code", "display_name"); e != nil {
		return e
	}
	v, e := a.repo.RequestPersonalClaim(r.Context(), u, in)
	if e == nil {
		personalReply(w, "claim", v)
	}
	return e
}
func (a *personalRecordsAPI) decide(w http.ResponseWriter, r *http.Request, u string) error {
	var in pr.ClaimApproval
	approve := strings.HasSuffix(r.URL.Path, "/approve")
	if approve {
		if e := personalBody(w, r, &in, "expected_record_count", "expected_scope_digest"); e != nil {
			return e
		}
	} else {
		var empty struct{}
		if e := personalBody(w, r, &empty); e != nil {
			return e
		}
	}
	v, e := a.repo.DecidePersonalClaim(r.Context(), u, r.PathValue("guest"), r.PathValue("claim"), in, approve)
	if e == nil {
		personalReply(w, "guest", v)
	}
	return e
}
func (a *personalRecordsAPI) propose(w http.ResponseWriter, r *http.Request, u string) error {
	var in pr.ProposalInput
	if e := personalBody(w, r, &in, "base_revision", "base_confirmed_version", "sets"); e != nil {
		return e
	}
	v, e := a.repo.ProposePersonalResult(r.Context(), u, r.PathValue("record"), in)
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *personalRecordsAPI) vote(w http.ResponseWriter, r *http.Request, u string) error {
	var empty struct{}
	if e := personalBody(w, r, &empty); e != nil {
		return e
	}
	path := strings.Split(r.URL.Path, "/")
	v, e := a.repo.VotePersonalResult(r.Context(), u, r.PathValue("record"), r.PathValue("proposal"), path[len(path)-1])
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *personalRecordsAPI) legacy(w http.ResponseWriter, r *http.Request, u string) error {
	var empty struct{}
	if e := personalBody(w, r, &empty); e != nil {
		return e
	}
	v, e := a.repo.ImportLegacyPersonalRecord(r.Context(), u, r.PathValue("meeting"))
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
