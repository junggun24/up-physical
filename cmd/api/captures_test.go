package main

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

type unreadable struct{}

func (unreadable) Read([]byte) (int, error) { panic("request body read") }
func (unreadable) Close() error             { return nil }
func TestRetiredCaptureRejectsWithoutReading(t *testing.T) {
	mux := http.NewServeMux()
	(&motionAPI{}).routes(mux)
	req := httptest.NewRequest("POST", "/v1/captures", nil)
	req.Body = unreadable{}
	w := httptest.NewRecorder()
	mux.ServeHTTP(w, req)
	if w.Code != 410 {
		t.Fatalf("status %d", w.Code)
	}
}
