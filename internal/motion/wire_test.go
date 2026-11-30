package motion

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"
)

func testIndex() Index {
	t := int64(50_000_000)
	return Index{Metadata: Metadata{Schema: "1.1", Capture: "24b85375-71f5-4e5e-a3bc-a124da6345fd", SourceHash: strings.Repeat("a", 64), Model: "mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-chunked-v2", ModelHash: strings.Repeat("b", 64), Duration: t, Space: "mediapipe_world_hip_relative_estimated", Timing: "decoded_presentation_time_us", FPS: 60}, Chunks: []Info{{Name: "chunk-00000000.json", Start: &t, End: &t, Count: 1}}}
}
func TestValidateWorldOnlyWire(t *testing.T) {
	ix := testIndex()
	if err := ix.Validate(ix.Capture); err != nil {
		t.Fatal(err)
	}
	c := Chunk{Metadata: ix.Metadata}
	c.Schema = "1.0"
	c.Frames = []Frame{{Timestamp: ix.Chunks[0].Start}}
	for i := 0; i < 33; i++ {
		v := float64(i)
		vis := 0.8
		c.Frames[0].Points = append(c.Frames[0].Points, Point{&v, &v, &v, &vis})
	}
	if observed, err := c.Validate(&ix, 0); err != nil || !observed {
		t.Fatal(observed, err)
	}
	c.Frames[0].Image = json.RawMessage(`[{"x":0}]`)
	if _, err := c.Validate(&ix, 0); err == nil {
		t.Fatal("image coordinates accepted")
	}
	c.Frames[0].Image = nil
	c.Frames[0].Points = nil
	if observed, err := c.Validate(&ix, 0); err != nil || observed {
		t.Fatal(observed, err)
	}
	c.ModelHash = strings.Repeat("c", 64)
	if _, err := c.Validate(&ix, 0); err == nil {
		t.Fatal("model mismatch accepted")
	}
}

func TestReleasedPreprocessingModelsRemainCompatible(t *testing.T) {
	for _, model := range []string{
		"mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-v1",
		"mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-chunked-v2",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-chunked-v3",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v1",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v2",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v3",
	} {
		index := testIndex()
		index.Model = model
		if err := index.Validate(index.Capture); err != nil {
			t.Errorf("%s: %v", model, err)
		}
	}
}
func TestHighFrameRatePreprocessingModels(t *testing.T) {
	for _, model := range []string{
		"mediapipe_full_v1_tasks1.2.2_yuv-adaptive-pts240-chunked-v4",
		"mediapipe_full-heavy1_tasks1.2.2_yuv-adaptive-pts240-selected-v17",
	} {
		ix := testIndex()
		ix.Model, ix.FPS = model, 240
		if err := ix.Validate(ix.Capture); err != nil {
			t.Errorf("%s rejected at 240 fps: %v", model, err)
		}
		ix.FPS++
		if ix.Validate(ix.Capture) == nil {
			t.Errorf("%s accepted out-of-range fps", model)
		}
	}
}

func TestRejectUnknownPayloadInsteadOfPersistingIt(t *testing.T) {
	var ix Index
	raw, _ := json.Marshal(testIndex())
	raw = append([]byte(`{"video":"encoded-media",`), raw[1:]...)
	if err := Decode(bytes.NewReader(raw), &ix); err == nil {
		t.Fatal("unknown field accepted")
	}
	ix = testIndex()
	ix.Model = strings.Repeat("x", 4096)
	if ix.Validate(ix.Capture) == nil {
		t.Fatal("arbitrary model string accepted")
	}
	ix = testIndex()
	ix.Chunks[0].Name = "../clip.mp4"
	if ix.Validate(ix.Capture) == nil {
		t.Fatal("untrusted filename accepted")
	}
}

func TestOversizedArraysRejectedDuringDecode(t *testing.T) {
	for _, tc := range []struct {
		raw   string
		value any
	}{
		{`{"frames":[` + strings.Repeat("{},", 600) + `{}]}`, new(Chunk)},
		{`{"landmarks":[` + strings.Repeat("{},", 33) + `{}]}`, new(Frame)},
	} {
		if Decode(strings.NewReader(tc.raw), tc.value) == nil {
			t.Error("decoded oversized array")
		}
	}
}
