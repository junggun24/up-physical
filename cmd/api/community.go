package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"github.com/upphysical/backend/internal/community"
	"io"
	"mime"
	"net/http"
	"net/url"
	"strconv"
	"unicode/utf8"
)

type communityRepo interface {
	CreateCommunityPost(context.Context, string, string, community.PostInput) (community.Post, error)
	CommunityPost(context.Context, string, string) (community.Post, error)
	ListCommunityPosts(context.Context, string, community.Query) (community.PostPage, error)
	DeleteCommunityPost(context.Context, string, string) error
	CreateCommunityComment(context.Context, string, string, string, community.CommentInput) (community.Comment, error)
	ListCommunityComments(context.Context, string, string, community.Query) (community.CommentPage, error)
	DeleteCommunityComment(context.Context, string, string, string) error
	SetCommunityBookmark(context.Context, string, string, bool) error
	ReportCommunity(context.Context, string, string, string, community.ReportInput) error
	SetCommunityBlock(context.Context, string, string, bool) error
	ListCommunityBlocks(context.Context, string) ([]community.Block, error)
}
type communityAPI struct {
	repo         communityRepo
	authenticate func(context.Context, *http.Request) (string, bool)
}
type communityHandler func(http.ResponseWriter, *http.Request, string) error

func (a *communityAPI) routes(mux *http.ServeMux) {
	for path, h := range map[string]communityHandler{
		"GET /v1/community/posts": a.list, "PUT /v1/community/posts/{post}": a.create, "GET /v1/community/posts/{post}": a.get, "DELETE /v1/community/posts/{post}": a.remove,
		"GET /v1/community/posts/{post}/comments": a.comments, "PUT /v1/community/posts/{post}/comments/{comment}": a.comment, "DELETE /v1/community/posts/{post}/comments/{comment}": a.removeComment,
		"PUT /v1/community/posts/{post}/bookmark": a.bookmark, "DELETE /v1/community/posts/{post}/bookmark": a.bookmark,
		"POST /v1/community/posts/{post}/reports": a.report, "POST /v1/community/comments/{comment}/reports": a.report,
		"GET /v1/community/blocks": a.blocks, "PUT /v1/community/blocks/{user}": a.block, "DELETE /v1/community/blocks/{user}": a.block,
	} {
		mux.HandleFunc(path, a.authorize(h))
	}
}
func (a *communityAPI) authorize(h communityHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		owner, ok := a.authenticate(r.Context(), r)
		if !ok || !capture.ValidID(owner) {
			writeProblem(w, 401, "unauthorized", "로그인이 필요합니다")
			return
		}
		for _, key := range []string{"post", "comment", "user"} {
			if id := r.PathValue(key); id != "" && !capture.ValidID(id) {
				writeProblem(w, 400, "invalid_community", "요청 식별자를 확인해 주세요")
				return
			}
		}
		err := h(w, r, owner)
		if err == nil {
			return
		}
		var size *http.MaxBytesError
		switch {
		case errors.Is(err, unsupportedMotionContent):
			writeProblem(w, 415, "text_json_only", "텍스트 JSON만 보낼 수 있습니다")
		case errors.As(err, &size):
			writeProblem(w, 413, "community_too_large", "내용이 너무 깁니다")
		case errors.Is(err, community.Invalid):
			writeProblem(w, 400, "invalid_community", "입력 내용과 범위를 확인해 주세요")
		case errors.Is(err, community.Missing):
			writeProblem(w, 404, "not_found", "게시물이나 사용자를 찾을 수 없습니다")
		case errors.Is(err, community.Conflict):
			writeProblem(w, 409, "community_conflict", "같은 요청 번호로 다른 내용을 보낼 수 없습니다")
		default:
			writeProblem(w, 500, "community_storage", "커뮤니티 요청을 처리하지 못했습니다")
		}
	}
}
func communityBody(w http.ResponseWriter, r *http.Request, out any) error {
	typ, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || typ != "application/json" || r.Header.Get("Content-Encoding") != "" {
		return unsupportedMotionContent
	}
	if r.ContentLength > community.MaxBodyBytes {
		return &http.MaxBytesError{Limit: community.MaxBodyBytes}
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, community.MaxBodyBytes))
	if err != nil {
		return err
	}
	if !utf8.Valid(raw) {
		return community.Invalid
	}
	// Reject duplicate keys as well as unknown fields and trailing documents.
	dec := json.NewDecoder(bytes.NewReader(raw))
	token, err := dec.Token()
	if err != nil || token != json.Delim('{') {
		return community.Invalid
	}
	seen := map[string]bool{}
	for dec.More() {
		key, err := dec.Token()
		if err != nil {
			return community.Invalid
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			return community.Invalid
		}
		seen[name] = true
		var value *string
		if err := dec.Decode(&value); err != nil || value == nil {
			return community.Invalid
		}
	}
	if _, err = dec.Token(); err != nil {
		return community.Invalid
	}
	if _, err = dec.Token(); err != io.EOF {
		return community.Invalid
	}
	dec = json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if dec.Decode(out) != nil {
		return community.Invalid
	}
	return nil
}
func communityEmptyBody(r *http.Request) error {
	raw, err := io.ReadAll(io.LimitReader(r.Body, 1))
	if err != nil || len(raw) > 0 {
		return community.Invalid
	}
	return nil
}
func communityQuery(r *http.Request, comments bool) (community.Query, error) {
	q := community.Query{Limit: community.PageSize}
	if len(r.URL.RawQuery) > 512 {
		return q, community.Invalid
	}
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		return q, community.Invalid
	}
	for key, list := range values {
		if len(list) != 1 || list[0] == "" {
			return q, community.Invalid
		}
		switch key {
		case "cursor":
			q.BeforeTime, q.BeforeID, err = community.DecodeCursor(list[0])
			if err != nil {
				return q, err
			}
		case "limit":
			n, e := strconv.Atoi(list[0])
			if e != nil || n < 1 || n > 50 || strconv.Itoa(n) != list[0] {
				return q, community.Invalid
			}
			q.Limit = n
		case "category":
			if comments {
				return q, community.Invalid
			}
			q.Category = list[0]
			if (community.PostInput{Title: "x", Body: "x", Category: q.Category}).Validate() != nil {
				return q, community.Invalid
			}
		case "bookmarked":
			if comments || list[0] != "true" {
				return q, community.Invalid
			}
			q.Bookmarked = true
		default:
			return q, community.Invalid
		}
	}
	// URL.Query silently discards malformed escaped query components.
	if len(r.URL.RawQuery) > 512 {
		return q, community.Invalid
	}
	return q, nil
}
func (a *communityAPI) create(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" {
		return community.Invalid
	}
	var in community.PostInput
	if err := communityBody(w, r, &in); err != nil {
		return err
	}
	if err := in.Validate(); err != nil {
		return err
	}
	post, err := a.repo.CreateCommunityPost(r.Context(), owner, r.PathValue("post"), in)
	if err == nil {
		writeJSON(w, 200, post)
	}
	return err
}
func (a *communityAPI) list(w http.ResponseWriter, r *http.Request, owner string) error {
	q, err := communityQuery(r, false)
	if err != nil {
		return err
	}
	page, err := a.repo.ListCommunityPosts(r.Context(), owner, q)
	if err == nil {
		writeJSON(w, 200, page)
	}
	return err
}
func (a *communityAPI) get(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" {
		return community.Invalid
	}
	p, err := a.repo.CommunityPost(r.Context(), owner, r.PathValue("post"))
	if err == nil {
		writeJSON(w, 200, p)
	}
	return err
}
func (a *communityAPI) remove(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" || communityEmptyBody(r) != nil {
		return community.Invalid
	}
	err := a.repo.DeleteCommunityPost(r.Context(), owner, r.PathValue("post"))
	if err == nil {
		w.WriteHeader(204)
	}
	return err
}
func (a *communityAPI) comment(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" {
		return community.Invalid
	}
	var in community.CommentInput
	if err := communityBody(w, r, &in); err != nil {
		return err
	}
	if err := in.Validate(); err != nil {
		return err
	}
	c, err := a.repo.CreateCommunityComment(r.Context(), owner, r.PathValue("post"), r.PathValue("comment"), in)
	if err == nil {
		writeJSON(w, 200, c)
	}
	return err
}
func (a *communityAPI) comments(w http.ResponseWriter, r *http.Request, owner string) error {
	q, err := communityQuery(r, true)
	if err != nil {
		return err
	}
	page, err := a.repo.ListCommunityComments(r.Context(), owner, r.PathValue("post"), q)
	if err == nil {
		writeJSON(w, 200, page)
	}
	return err
}
func (a *communityAPI) removeComment(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" || communityEmptyBody(r) != nil {
		return community.Invalid
	}
	err := a.repo.DeleteCommunityComment(r.Context(), owner, r.PathValue("post"), r.PathValue("comment"))
	if err == nil {
		w.WriteHeader(204)
	}
	return err
}
func (a *communityAPI) bookmark(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" || communityEmptyBody(r) != nil {
		return community.Invalid
	}
	err := a.repo.SetCommunityBookmark(r.Context(), owner, r.PathValue("post"), r.Method == "PUT")
	if err == nil {
		w.WriteHeader(204)
	}
	return err
}
func (a *communityAPI) report(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" {
		return community.Invalid
	}
	var in community.ReportInput
	if err := communityBody(w, r, &in); err != nil {
		return err
	}
	if err := in.Validate(); err != nil {
		return err
	}
	id, kind := r.PathValue("post"), "post"
	if id == "" {
		id, kind = r.PathValue("comment"), "comment"
	}
	err := a.repo.ReportCommunity(r.Context(), owner, kind, id, in)
	if err == nil {
		writeJSON(w, 202, map[string]string{"status": "received"})
	}
	return err
}
func (a *communityAPI) block(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" || communityEmptyBody(r) != nil || owner == r.PathValue("user") {
		return community.Invalid
	}
	err := a.repo.SetCommunityBlock(r.Context(), owner, r.PathValue("user"), r.Method == "PUT")
	if err == nil {
		w.WriteHeader(204)
	}
	return err
}
func (a *communityAPI) blocks(w http.ResponseWriter, r *http.Request, owner string) error {
	if r.URL.RawQuery != "" {
		return community.Invalid
	}
	out, err := a.repo.ListCommunityBlocks(r.Context(), owner)
	if err == nil {
		writeJSON(w, 200, map[string]any{"blocks": out})
	}
	return err
}
