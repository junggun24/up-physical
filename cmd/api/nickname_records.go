package main

import (
	"context"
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

type nicknameRecordsRepo interface {
	NicknameProfile(context.Context, string) (pr.PublicProfile, error)
	SetNicknameProfile(context.Context, string, pr.PublicProfile) (pr.PublicProfile, error)
	SearchNicknames(context.Context, string, string) (pr.SearchResult, error)
	CreateRecordLink(context.Context, string, pr.LinkInput) (pr.LinkRequest, error)
	ListRecordLinks(context.Context, string, string, pr.Query) (pr.LinkPage, error)
	RecordLink(context.Context, string, string) (pr.LinkRequest, error)
	RecordLinkPreviews(context.Context, string, string, pr.Query) (pr.PreviewPage, error)
	DecideRecordLink(context.Context, string, string, string, pr.ClaimApproval) (pr.LinkRequest, error)
	RequestScoreReview(context.Context, string, string, string, pr.ScoreInput) (pr.ScoreRequest, error)
	ScoreReviews(context.Context, string, string, string) ([]pr.ScoreRequest, error)
	ResolveScoreReview(context.Context, string, string, string, pr.ScoreResolve) (pr.Record, error)
	ApproveScoreReview(context.Context, string, string, string, pr.ScoreApprove) (pr.Record, error)
	WithdrawLinkScoreReview(context.Context, string, string, string) (pr.ScoreRequest, error)
	WithdrawPersonalReviewHold(context.Context, string, string) (pr.Record, error)
	WithdrawPlayReviewHold(context.Context, string, string) (matchplay.Meeting, error)
}
type nicknameRecordsAPI struct {
	repo         nicknameRecordsRepo
	authenticate func(context.Context, *http.Request) (string, bool)
}

func (a *nicknameRecordsAPI) routes(mux *http.ServeMux) {
	for path, h := range map[string]personalHandler{
		"GET /v1/profile/nickname": a.profile, "PUT /v1/profile/nickname": a.profile, "GET /v1/members/nickname-search": a.search,
		"POST /v1/record-links": a.create, "GET /v1/record-links": a.list, "GET /v1/record-links/{link}": a.get, "GET /v1/record-links/{link}/records": a.previews,
		"PUT /v1/record-links/{link}/accept": a.decide, "PUT /v1/record-links/{link}/decline": a.decide, "PUT /v1/record-links/{link}/cancel": a.decide,
		"POST /v1/record-links/{link}/score-requests": a.requestScore, "GET /v1/record-links/{link}/score-requests": a.scores,
		"POST /v1/records/{record}/score-requests": a.requestScore, "GET /v1/records/{record}/score-requests": a.scores,
		"PUT /v1/records/{record}/score-requests/{review}/resolve": a.resolve, "PUT /v1/records/{record}/score-requests/{review}/approve": a.approve,
		"PUT /v1/record-links/{link}/score-requests/{review}/withdraw": a.withdraw, "DELETE /v1/records/{record}/review-hold": a.withdraw, "DELETE /v1/play/meetings/{meeting}/review-hold": a.withdraw,
	} {
		mux.HandleFunc(path, a.authorize(h))
	}
}
func (a *nicknameRecordsAPI) authorize(h personalHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		u, ok := a.authenticate(r.Context(), r)
		if !ok || !capture.ValidID(u) {
			writeProblem(w, 401, "unauthorized", "로그인이 필요합니다")
			return
		}
		for _, key := range []string{"record", "link", "review", "meeting"} {
			if id := r.PathValue(key); id != "" && !capture.ValidID(id) {
				writeProblem(w, 400, "invalid_review", "식별자를 확인해 주세요")
				return
			}
		}
		e := h(w, r, u)
		if e == nil {
			return
		}
		var size *http.MaxBytesError
		switch {
		case errors.Is(e, unsupportedMotionContent):
			writeProblem(w, 415, "json_only", "JSON만 사용할 수 있습니다")
		case errors.As(e, &size):
			writeProblem(w, 413, "review_too_large", "요청이 너무 큽니다")
		case errors.Is(e, pr.Ineligible):
			writeProblem(w, 400, "kakao_participants_required", "공식 참가자 전원의 카카오 연결을 확인해 주세요")
		case errors.Is(e, pr.Invalid):
			writeProblem(w, 400, "invalid_review", "공개 닉네임·선택 대상·점수와 입력을 확인해 주세요")
		case errors.Is(e, pr.Missing):
			writeProblem(w, 404, "review_unavailable", "요청 또는 기록을 찾을 수 없습니다")
		case errors.Is(e, pr.Conflict):
			writeProblem(w, 409, "review_conflict", "닉네임 중복 또는 기록·동의 범위가 바뀌었습니다. 새로고침해 주세요")
		default:
			writeProblem(w, 500, "review_storage", "요청을 처리하지 못했습니다")
		}
	}
}
func reviewNoQuery(r *http.Request) error {
	if r.URL.RawQuery != "" {
		return pr.Invalid
	}
	return nil
}
func reviewQuery(r *http.Request, allowBox bool) (pr.Query, string, error) {
	q := pr.Query{Limit: 30}
	box := "incoming"
	if len(r.URL.RawQuery) > 512 {
		return q, box, pr.Invalid
	}
	v, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil {
		return q, box, pr.Invalid
	}
	for k, list := range v {
		if len(list) != 1 || list[0] == "" {
			return q, box, pr.Invalid
		}
		switch k {
		case "limit":
			q.Limit, e = strconv.Atoi(list[0])
			if e != nil || q.Limit < 1 || q.Limit > 100 {
				return q, box, pr.Invalid
			}
		case "cursor":
			q.BeforeTime, q.BeforeID, e = matchplay.DecodeCursor(list[0])
			if e != nil {
				return q, box, pr.Invalid
			}
		case "box":
			if !allowBox || (list[0] != "incoming" && list[0] != "outgoing") {
				return q, box, pr.Invalid
			}
			box = list[0]
		default:
			return q, box, pr.Invalid
		}
	}
	raw, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(raw) > 0 {
		return q, box, pr.Invalid
	}
	return q, box, nil
}
func (a *nicknameRecordsAPI) profile(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	var v pr.PublicProfile
	var e error
	if r.Method == "GET" {
		if e = playEmpty(r); e != nil {
			return e
		}
		v, e = a.repo.NicknameProfile(r.Context(), u)
	} else {
		var in pr.PublicProfile
		if e = personalBody(w, r, &in, "nickname", "searchable"); e != nil {
			return e
		}
		v, e = a.repo.SetNicknameProfile(r.Context(), u, in)
	}
	if e == nil {
		personalReply(w, "profile", v)
	}
	return e
}
func (a *nicknameRecordsAPI) search(w http.ResponseWriter, r *http.Request, u string) error {
	if len(r.URL.RawQuery) > 512 {
		return pr.Invalid
	}
	v, e := url.ParseQuery(r.URL.RawQuery)
	if e != nil || len(v) != 1 || len(v["q"]) != 1 {
		return pr.Invalid
	}
	raw, e := io.ReadAll(io.LimitReader(r.Body, 1))
	if e != nil || len(raw) > 0 {
		return pr.Invalid
	}
	result, e := a.repo.SearchNicknames(r.Context(), u, v.Get("q"))
	if e == nil {
		writeJSON(w, 200, result)
	}
	return e
}
func (a *nicknameRecordsAPI) create(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	var in pr.LinkInput
	if e := personalBody(w, r, &in, "guest_id", "target_user_id", "expected_record_count", "expected_scope_digest"); e != nil {
		return e
	}
	if !capture.ValidID(in.GuestID) || !capture.ValidID(in.TargetUserID) {
		return pr.Invalid
	}
	v, e := a.repo.CreateRecordLink(r.Context(), u, in)
	if e == nil {
		personalReply(w, "request", v)
	}
	return e
}
func (a *nicknameRecordsAPI) list(w http.ResponseWriter, r *http.Request, u string) error {
	q, box, e := reviewQuery(r, true)
	if e != nil {
		return e
	}
	v, e := a.repo.ListRecordLinks(r.Context(), u, box, q)
	if e == nil {
		writeJSON(w, 200, v)
	}
	return e
}
func (a *nicknameRecordsAPI) get(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	v, e := a.repo.RecordLink(r.Context(), u, r.PathValue("link"))
	if e == nil {
		personalReply(w, "request", v)
	}
	return e
}
func (a *nicknameRecordsAPI) previews(w http.ResponseWriter, r *http.Request, u string) error {
	q, _, e := reviewQuery(r, false)
	if e != nil {
		return e
	}
	v, e := a.repo.RecordLinkPreviews(r.Context(), u, r.PathValue("link"), q)
	if e == nil {
		writeJSON(w, 200, v)
	}
	return e
}
func (a *nicknameRecordsAPI) decide(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	parts := strings.Split(r.URL.Path, "/")
	action := parts[len(parts)-1]
	var in pr.ClaimApproval
	if action == "accept" {
		if e := personalBody(w, r, &in, "expected_record_count", "expected_scope_digest"); e != nil {
			return e
		}
	} else {
		var empty struct{}
		if e := personalBody(w, r, &empty); e != nil {
			return e
		}
	}
	v, e := a.repo.DecideRecordLink(r.Context(), u, r.PathValue("link"), action, in)
	if e == nil {
		personalReply(w, "request", v)
	}
	return e
}
func (a *nicknameRecordsAPI) requestScore(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	var in pr.ScoreInput
	keys := []string{"base_revision", "base_proposal_version", "sets", "reason"}
	if r.PathValue("link") != "" {
		keys = append(keys, "record_id")
	}
	if e := personalBody(w, r, &in, keys...); e != nil {
		return e
	}
	if r.PathValue("link") != "" && !capture.ValidID(in.RecordID) {
		return pr.Invalid
	}
	v, e := a.repo.RequestScoreReview(r.Context(), u, r.PathValue("record"), r.PathValue("link"), in)
	if e == nil {
		personalReply(w, "score_request", v)
	}
	return e
}
func (a *nicknameRecordsAPI) scores(w http.ResponseWriter, r *http.Request, u string) error {
	if e := playEmpty(r); e != nil {
		return e
	}
	v, e := a.repo.ScoreReviews(r.Context(), u, r.PathValue("record"), r.PathValue("link"))
	if e == nil {
		personalReply(w, "score_requests", v)
	}
	return e
}
func (a *nicknameRecordsAPI) resolve(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	var in pr.ScoreResolve
	if e := personalBody(w, r, &in, "base_revision", "base_proposal_version", "decision"); e != nil {
		return e
	}
	v, e := a.repo.ResolveScoreReview(r.Context(), u, r.PathValue("record"), r.PathValue("review"), in)
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *nicknameRecordsAPI) approve(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	var in pr.ScoreApprove
	if e := personalBody(w, r, &in, "base_revision", "proposal_version"); e != nil {
		return e
	}
	v, e := a.repo.ApproveScoreReview(r.Context(), u, r.PathValue("record"), r.PathValue("review"), in)
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
func (a *nicknameRecordsAPI) withdraw(w http.ResponseWriter, r *http.Request, u string) error {
	if e := reviewNoQuery(r); e != nil {
		return e
	}
	if r.PathValue("link") != "" {
		var empty struct{}
		if e := personalBody(w, r, &empty); e != nil {
			return e
		}
		v, e := a.repo.WithdrawLinkScoreReview(r.Context(), u, r.PathValue("link"), r.PathValue("review"))
		if e == nil {
			personalReply(w, "score_request", v)
		}
		return e
	}
	if e := playEmpty(r); e != nil {
		return e
	}
	if r.PathValue("meeting") != "" {
		v, e := a.repo.WithdrawPlayReviewHold(r.Context(), u, r.PathValue("meeting"))
		if e == nil {
			personalReply(w, "meeting", v)
		}
		return e
	}
	v, e := a.repo.WithdrawPersonalReviewHold(r.Context(), u, r.PathValue("record"))
	if e == nil {
		personalReply(w, "record", v)
	}
	return e
}
