package main

import "net/http"

// This route also protects older clients that still attempt a raw-video upload.
// Return before reading the request body, creating a file, or invoking storage.
func retiredCapture(w http.ResponseWriter, _ *http.Request) {
	writeProblem(w, http.StatusGone, "raw_video_disabled", "영상은 기기에서 처리하고 관절 데이터만 동기화해 주세요")
}
