package main

import (
	"context"
	"encoding/json"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"github.com/upphysical/backend/internal/motion"
	"github.com/upphysical/backend/internal/store"
	"io"
	"mime"
	"net/http"
	"strconv"
)

type motionRepo interface {
	PutMotionIndex(context.Context, string, string, json.RawMessage, int, int64) error
	MotionIndex(context.Context, string, string, bool) (json.RawMessage, error)
	PutMotionChunk(context.Context, string, string, int, json.RawMessage, bool) error
	MotionChunk(context.Context, string, string, int) (json.RawMessage, error)
	CompleteMotion(context.Context, string, string) error
	ListMotions(context.Context, string) ([]store.MotionSummary, error)
}
type motionAPI struct {
	repo         motionRepo
	authenticate func(context.Context, *http.Request) (string, bool)
}
type motionHandler func(http.ResponseWriter, *http.Request, string, string) error

func (a *motionAPI) routes(mux *http.ServeMux) {
	mux.HandleFunc("POST /v1/captures", retiredCapture)
	for pattern, h := range map[string]motionHandler{"PUT /v1/motions/{id}/index": a.putIndex, "GET /v1/motions/{id}/index": a.getIndex, "PUT /v1/motions/{id}/chunks/{ordinal}": a.putChunk, "GET /v1/motions/{id}/chunks/{ordinal}": a.getChunk, "POST /v1/motions/{id}/complete": a.complete, "GET /v1/motions": a.list} {
		mux.HandleFunc(pattern, a.authorize(h))
	}
}

var unsupportedMotionContent = errors.New("unsupported content")

func (a *motionAPI) authorize(h motionHandler) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		owner, ok := a.authenticate(r.Context(), r)
		if !ok || !capture.ValidID(owner) {
			writeProblem(w, 401, "unauthorized", "로그인이 필요합니다")
			return
		}
		id := r.PathValue("id")
		if id != "" && !capture.ValidID(id) {
			writeProblem(w, 400, "invalid_motion", "촬영 ID를 확인해 주세요")
			return
		}
		err := h(w, r, owner, id)
		if err == nil {
			return
		}
		var limit *http.MaxBytesError
		switch {
		case errors.Is(err, unsupportedMotionContent):
			writeProblem(w, 415, "motion_json_only", "관절 JSON만 허용합니다")
		case errors.As(err, &limit):
			writeProblem(w, 413, "motion_too_large", "동작 데이터 크기를 확인해 주세요")
		case errors.Is(err, motion.Invalid):
			writeProblem(w, 400, "invalid_motion", "동작 형식과 시간을 확인해 주세요")
		case errors.Is(err, store.ErrMotionMissing):
			writeProblem(w, 404, "not_found", "동작을 찾을 수 없습니다")
		case errors.Is(err, store.ErrMotionConflict):
			writeProblem(w, 409, "motion_conflict", "동작 조각이 미완료이거나 기존 기록과 다릅니다")
		default:
			writeProblem(w, 500, "storage_error", "동작 데이터를 저장하거나 읽을 수 없습니다")
		}
	}
}
func readMotionJSON(w http.ResponseWriter, r *http.Request, n int64, out any) error {
	typ, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || typ != "application/json" || r.Header.Get("Content-Encoding") != "" {
		return unsupportedMotionContent
	}
	if r.ContentLength > n {
		return &http.MaxBytesError{Limit: n}
	}
	body := http.MaxBytesReader(w, r.Body, n)
	defer body.Close()
	err = motion.Decode(body, out)
	var limit *http.MaxBytesError
	if err != nil && !errors.As(err, &limit) {
		return motion.Invalid
	}
	return err
}
func (a *motionAPI) putIndex(w http.ResponseWriter, r *http.Request, owner, id string) error {
	var ix motion.Index
	if err := readMotionJSON(w, r, motion.MaxIndexBytes, &ix); err != nil {
		return err
	}
	if err := ix.Validate(id); err != nil {
		return err
	}
	data, err := json.Marshal(ix)
	if err != nil {
		return err
	}
	if err = a.repo.PutMotionIndex(r.Context(), owner, id, data, len(ix.Chunks), ix.Duration); err != nil {
		return err
	}
	writeJSON(w, 200, map[string]string{"capture_id": id, "status": "accepted"})
	return nil
}
func (a *motionAPI) getIndex(w http.ResponseWriter, r *http.Request, owner, id string) error {
	data, err := a.repo.MotionIndex(r.Context(), owner, id, true)
	if err != nil {
		return err
	}
	writeJSON(w, 200, data)
	return nil
}
func ordinal(r *http.Request) (int, error) {
	s := r.PathValue("ordinal")
	n, err := strconv.ParseInt(s, 10, 32)
	if err != nil || n < 0 || strconv.FormatInt(n, 10) != s {
		return 0, motion.Invalid
	}
	return int(n), nil
}
func (a *motionAPI) putChunk(w http.ResponseWriter, r *http.Request, owner, id string) error {
	n, err := ordinal(r)
	if err != nil {
		return err
	}
	var c motion.Chunk
	if err = readMotionJSON(w, r, motion.MaxChunkBytes, &c); err != nil {
		return err
	}
	raw, err := a.repo.MotionIndex(r.Context(), owner, id, false)
	if err != nil {
		return err
	}
	var ix motion.Index
	if err = json.Unmarshal(raw, &ix); err != nil {
		return err
	}
	detected, err := c.Validate(&ix, n)
	if err != nil {
		return err
	}
	data, err := json.Marshal(c)
	if err != nil {
		return err
	}
	if err = a.repo.PutMotionChunk(r.Context(), owner, id, n, data, detected); err != nil {
		return err
	}
	writeJSON(w, 200, map[string]string{"capture_id": id, "status": "accepted"})
	return nil
}
func (a *motionAPI) getChunk(w http.ResponseWriter, r *http.Request, owner, id string) error {
	n, err := ordinal(r)
	if err != nil {
		return err
	}
	data, err := a.repo.MotionChunk(r.Context(), owner, id, n)
	if err != nil {
		return err
	}
	writeJSON(w, 200, data)
	return nil
}
func (a *motionAPI) complete(w http.ResponseWriter, r *http.Request, owner, id string) error {
	if r.ContentLength > 0 {
		return motion.Invalid
	}
	// Empty chunked requests are valid, but never parse/spool a media part.
	if r.ContentLength < 0 {
		var b [1]byte
		n, err := io.ReadFull(r.Body, b[:])
		if n != 0 || err != io.EOF {
			return motion.Invalid
		}
	}
	if err := a.repo.CompleteMotion(r.Context(), owner, id); err != nil {
		return err
	}
	writeJSON(w, 200, map[string]string{"capture_id": id, "status": "ready"})
	return nil
}
func (a *motionAPI) list(w http.ResponseWriter, r *http.Request, owner, _ string) error {
	items, err := a.repo.ListMotions(r.Context(), owner)
	if err != nil {
		return err
	}
	writeJSON(w, 200, map[string]any{"motions": items})
	return nil
}
