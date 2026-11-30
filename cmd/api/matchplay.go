package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"github.com/upphysical/backend/internal/matchplay"
	"io"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

type matchplayRepo interface {
	CreatePlayMeeting(context.Context, string, string, matchplay.MeetingInput) (matchplay.Meeting, error)
	PlayMeeting(context.Context, string, string) (matchplay.Meeting, error)
	ListPlayMeetings(context.Context, string, matchplay.Query) (matchplay.MeetingPage, error)
	ApplyPlayMeeting(context.Context, string, string, matchplay.JoinInput) (matchplay.Meeting, error)
	DecidePlayMember(context.Context, string, string, string, bool) (matchplay.Meeting, error)
	LeavePlayMeeting(context.Context, string, string) (matchplay.Meeting, error)
	ClosePlayMeeting(context.Context, string, string, bool) (matchplay.Meeting, error)
	ProposePlayResult(context.Context, string, string, string, matchplay.ResultInput) (matchplay.Meeting, error)
	ConfirmPlayResult(context.Context, string, string, string, bool) (matchplay.Meeting, error)
	PlayRankings(context.Context, string, string, string) ([]matchplay.Ranking, error)
}
type matchplayAPI struct {
	repo         matchplayRepo
	authenticate func(context.Context, *http.Request) (string, bool)
}
type playHandler func(http.ResponseWriter, *http.Request, string) error

func (a *matchplayAPI) routes(mux *http.ServeMux) {
	for path, h := range map[string]playHandler{
		"GET /v1/play/meetings": a.list, "PUT /v1/play/meetings/{meeting}": a.create, "GET /v1/play/meetings/{meeting}": a.get,
		"PUT /v1/play/meetings/{meeting}/applications": a.apply, "DELETE /v1/play/meetings/{meeting}/applications": a.leave,
		"PUT /v1/play/meetings/{meeting}/members/{user}/accept": a.decide, "DELETE /v1/play/meetings/{meeting}/members/{user}": a.decide,
		"PUT /v1/play/meetings/{meeting}/close": a.close, "DELETE /v1/play/meetings/{meeting}": a.close,
		"PUT /v1/play/meetings/{meeting}/results/{result}":         a.propose,
		"PUT /v1/play/meetings/{meeting}/results/{result}/confirm": a.confirm, "PUT /v1/play/meetings/{meeting}/results/{result}/reject": a.confirm,
		"GET /v1/play/rankings": a.ranking,
	} {
		mux.HandleFunc(path, a.authorize(h))
	}
}
func (a *matchplayAPI) authorize(h playHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		user, ok := a.authenticate(r.Context(), r)
		if !ok || !capture.ValidID(user) {
			writeProblem(w, 401, "unauthorized", "로그인이 필요합니다")
			return
		}
		for _, key := range []string{"meeting", "user", "result"} {
			if id := r.PathValue(key); id != "" && !capture.ValidID(id) {
				writeProblem(w, 400, "invalid_match", "식별자를 확인해 주세요")
				return
			}
		}
		err := h(w, r, user)
		if err == nil {
			return
		}
		var size *http.MaxBytesError
		switch {
		case errors.Is(err, unsupportedMotionContent):
			writeProblem(w, 415, "json_only", "경기 정보 JSON만 보낼 수 있습니다")
		case errors.As(err, &size):
			writeProblem(w, 413, "match_too_large", "경기 정보가 너무 큽니다")
		case errors.Is(err, matchplay.Invalid):
			writeProblem(w, 400, "invalid_match", "지역·경기 형식·완료 세트·참가자를 확인해 주세요")
		case errors.Is(err, matchplay.Missing):
			writeProblem(w, 404, "match_not_found", "모집 글이나 참가자를 찾을 수 없습니다")
		case errors.Is(err, matchplay.Conflict):
			writeProblem(w, 409, "match_conflict", "정원이나 경기 상태가 바뀌었습니다. 새로고침 후 확인해 주세요")
		default:
			writeProblem(w, 500, "match_storage", "경기 정보를 처리하지 못했습니다")
		}
	}
}
func playJSONValue(dec *json.Decoder, depth int) error {
	if depth > 8 {
		return matchplay.Invalid
	}
	token, err := dec.Token()
	if err != nil || token == nil {
		return matchplay.Invalid
	}
	switch token {
	case json.Delim('{'):
		seen := map[string]bool{}
		for dec.More() {
			key, e := dec.Token()
			if e != nil {
				return matchplay.Invalid
			}
			name, ok := key.(string)
			if !ok || seen[name] {
				return matchplay.Invalid
			}
			seen[name] = true
			if e = playJSONValue(dec, depth+1); e != nil {
				return e
			}
		}
		end, e := dec.Token()
		if e != nil || end != json.Delim('}') {
			return matchplay.Invalid
		}
	case json.Delim('['):
		count := 0
		for dec.More() {
			count++
			if count > 100 {
				return matchplay.Invalid
			}
			if e := playJSONValue(dec, depth+1); e != nil {
				return e
			}
		}
		end, e := dec.Token()
		if e != nil || end != json.Delim(']') {
			return matchplay.Invalid
		}
	case json.Delim('}'), json.Delim(']'):
		return matchplay.Invalid
	}
	return nil
}
func playBody(w http.ResponseWriter, r *http.Request, out any) error {
	typ, _, e := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if e != nil || typ != "application/json" || r.Header.Get("Content-Encoding") != "" {
		return unsupportedMotionContent
	}
	if r.ContentLength > matchplay.MaxBodyBytes {
		return &http.MaxBytesError{Limit: matchplay.MaxBodyBytes}
	}
	raw, e := io.ReadAll(http.MaxBytesReader(w, r.Body, matchplay.MaxBodyBytes))
	if e != nil {
		return e
	}
	raw = bytes.TrimSpace(raw)
	if !utf8.Valid(raw) || len(raw) == 0 || raw[0] != '{' {
		return matchplay.Invalid
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if e = playJSONValue(dec, 0); e != nil {
		return e
	}
	if _, e = dec.Token(); e != io.EOF {
		return matchplay.Invalid
	}
	dec = json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if dec.Decode(out) != nil {
		return matchplay.Invalid
	}
	return nil
}
func playEmpty(r *http.Request) error {
	raw, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(raw) > 0 || r.URL.RawQuery != "" {
		return matchplay.Invalid
	}
	return nil
}
func playQuery(r *http.Request, ranking bool) (matchplay.Query, error) {
	q := matchplay.Query{Limit: matchplay.PageSize}
	if len(r.URL.RawQuery) > 512 {
		return q, matchplay.Invalid
	}
	values, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil {
		return q, matchplay.Invalid
	}
	for key, list := range values {
		if len(list) != 1 || list[0] == "" {
			return q, matchplay.Invalid
		}
		v := list[0]
		switch key {
		case "region":
			q.Region = v
		case "mode":
			q.Mode = v
		case "mine":
			if ranking || v != "true" {
				return q, matchplay.Invalid
			}
			q.Mine = true
		case "cursor":
			if ranking {
				return q, matchplay.Invalid
			}
			q.BeforeTime, q.BeforeID, e = matchplay.DecodeCursor(v)
			if e != nil {
				return q, e
			}
		case "limit":
			if ranking {
				return q, matchplay.Invalid
			}
			n, err := strconv.Atoi(v)
			if err != nil || n < 1 || n > 50 || strconv.Itoa(n) != v {
				return q, matchplay.Invalid
			}
			q.Limit = n
		default:
			return q, matchplay.Invalid
		}
	}
	if _, ok := matchplay.Regions[q.Region]; !ok || matchplay.Capacity(q.Mode) == 0 {
		return q, matchplay.Invalid
	}
	return q, nil
}
func playReply(w http.ResponseWriter, m matchplay.Meeting, e error) error {
	if e != nil {
		return e
	}
	writeJSON(w, 200, map[string]any{"meeting": m})
	return nil
}
func (a *matchplayAPI) create(w http.ResponseWriter, r *http.Request, user string) error {
	if r.URL.RawQuery != "" {
		return matchplay.Invalid
	}
	var in matchplay.MeetingInput
	if e := playBody(w, r, &in); e != nil {
		return e
	}
	if e := in.Validate(time.Now()); e != nil {
		return e
	}
	m, e := a.repo.CreatePlayMeeting(r.Context(), user, r.PathValue("meeting"), in)
	return playReply(w, m, e)
}
func (a *matchplayAPI) get(w http.ResponseWriter, r *http.Request, user string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	m, e := a.repo.PlayMeeting(r.Context(), user, r.PathValue("meeting"))
	return playReply(w, m, e)
}
func (a *matchplayAPI) list(w http.ResponseWriter, r *http.Request, user string) error {
	q, e := playQuery(r, false)
	if e != nil {
		return e
	}
	body, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(body) > 0 {
		return matchplay.Invalid
	}
	page, e := a.repo.ListPlayMeetings(r.Context(), user, q)
	if e != nil {
		return e
	}
	writeJSON(w, 200, page)
	return nil
}
func (a *matchplayAPI) apply(w http.ResponseWriter, r *http.Request, user string) error {
	if r.URL.RawQuery != "" {
		return matchplay.Invalid
	}
	var in matchplay.JoinInput
	if e := playBody(w, r, &in); e != nil {
		return e
	}
	if !matchplay.Text(in.DisplayName, 0, 40) {
		return matchplay.Invalid
	}
	m, e := a.repo.ApplyPlayMeeting(r.Context(), user, r.PathValue("meeting"), in)
	return playReply(w, m, e)
}
func (a *matchplayAPI) decide(w http.ResponseWriter, r *http.Request, user string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	m, e := a.repo.DecidePlayMember(r.Context(), user, r.PathValue("meeting"), r.PathValue("user"), r.Method == http.MethodPut)
	return playReply(w, m, e)
}
func (a *matchplayAPI) leave(w http.ResponseWriter, r *http.Request, user string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	m, e := a.repo.LeavePlayMeeting(r.Context(), user, r.PathValue("meeting"))
	return playReply(w, m, e)
}
func (a *matchplayAPI) close(w http.ResponseWriter, r *http.Request, user string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	m, e := a.repo.ClosePlayMeeting(r.Context(), user, r.PathValue("meeting"), r.Method == http.MethodDelete)
	return playReply(w, m, e)
}
func (a *matchplayAPI) propose(w http.ResponseWriter, r *http.Request, user string) error {
	if r.URL.RawQuery != "" {
		return matchplay.Invalid
	}
	var in matchplay.ResultInput
	if e := playBody(w, r, &in); e != nil {
		return e
	}
	if len(in.Sets) < 1 || len(in.Sets) > 5 || len(in.TeamA) < 1 || len(in.TeamA) > 2 || len(in.TeamB) < 1 || len(in.TeamB) > 2 {
		return matchplay.Invalid
	}
	for _, set := range in.Sets {
		if !set.Valid() {
			return matchplay.Invalid
		}
	}
	for _, team := range [][]string{in.TeamA, in.TeamB} {
		for _, id := range team {
			if !capture.ValidID(id) {
				return matchplay.Invalid
			}
		}
	}
	m, e := a.repo.ProposePlayResult(r.Context(), user, r.PathValue("meeting"), r.PathValue("result"), in)
	return playReply(w, m, e)
}
func (a *matchplayAPI) confirm(w http.ResponseWriter, r *http.Request, user string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	m, e := a.repo.ConfirmPlayResult(r.Context(), user, r.PathValue("meeting"), r.PathValue("result"), !strings.HasSuffix(r.URL.Path, "/reject"))
	return playReply(w, m, e)
}
func (a *matchplayAPI) ranking(w http.ResponseWriter, r *http.Request, user string) error {
	q, e := playQuery(r, true)
	if e != nil {
		return e
	}
	body, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(body) > 0 {
		return matchplay.Invalid
	}
	rows, e := a.repo.PlayRankings(r.Context(), user, q.Region, q.Mode)
	if e != nil {
		return e
	}
	writeJSON(w, 200, map[string]any{"rankings": rows, "region": q.Region, "mode": q.Mode, "formula": "sum_all_sets_games_won_minus_games_lost", "limit": 100})
	return nil
}
