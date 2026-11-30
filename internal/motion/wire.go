// Package motion validates the minimal world-coordinate avatar synchronization format.
package motion

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"

	"github.com/upphysical/backend/internal/capture"
)

const (
	MaxIndexBytes = 4 << 20
	MaxChunkBytes = 16 << 20
)

var hash = regexp.MustCompile("^[a-f0-9]{64}$")
var Invalid = errors.New("invalid motion data")

type Metadata struct {
	Schema     string `json:"schema_version"`
	Capture    string `json:"capture_id"`
	SourceHash string `json:"source_sha256"`
	Model      string `json:"model_id"`
	ModelHash  string `json:"model_sha256"`
	Duration   int64  `json:"duration_us"`
	Space      string `json:"coordinate_space"`
	Timing     string `json:"timing_source"`
	FPS        int    `json:"max_analysis_fps"`
}

func (m Metadata) valid(id, schema string) bool {
	fpsLimit := 60
	switch m.Model {
	case "mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-v1",
		"mediapipe_full_v1_tasks1.2.2_yuv8-rgb640-pts60-chunked-v2",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-chunked-v3",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v1",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v2",
		"mediapipe_full_v1_tasks1.2.2_yuv-sdr640-pts60-selected-v3":
	case "mediapipe_full_v1_tasks1.2.2_yuv-adaptive-pts240-chunked-v4",
		"mediapipe_full-heavy1_tasks1.2.2_yuv-adaptive-pts240-selected-v17":
		fpsLimit = 240
	default:
		return false
	}
	return m.Capture == id && capture.ValidID(id) && m.Schema == schema && hash.MatchString(m.SourceHash) && hash.MatchString(m.ModelHash) && m.Space == "mediapipe_world_hip_relative_estimated" && m.Timing == "decoded_presentation_time_us" && m.Duration > 0 && m.FPS >= 1 && m.FPS <= fpsLimit
}

type Info struct {
	Name  string `json:"file_name"`
	Start *int64 `json:"start_us"`
	End   *int64 `json:"end_us"`
	Count int    `json:"frame_count"`
}
type Index struct {
	Metadata
	Chunks infos `json:"chunks"`
}

func (ix *Index) Validate(id string) error {
	if !ix.Metadata.valid(id, "1.1") || len(ix.Chunks) == 0 {
		return Invalid
	}
	prev := int64(-1)
	for i, c := range ix.Chunks {
		if c.Name != fmt.Sprintf("chunk-%08d.json", i) || c.Start == nil || c.End == nil || *c.Start <= prev || *c.End < *c.Start || *c.End > ix.Duration || c.Count < 1 || c.Count > 600 {
			return Invalid
		}
		prev = *c.End
	}
	return nil
}

type Point struct {
	X          *float64 `json:"x"`
	Y          *float64 `json:"y"`
	Z          *float64 `json:"z"`
	Visibility *float64 `json:"visibility"`
}
type Frame struct {
	Timestamp *int64          `json:"timestamp_us"`
	Points    points          `json:"landmarks"`
	Image     json.RawMessage `json:"image_landmarks,omitempty"`
}
type Chunk struct {
	Metadata
	Frames frames `json:"frames"`
}

func (c *Chunk) Validate(ix *Index, ordinal int) (bool, error) {
	if ordinal < 0 || ordinal >= len(ix.Chunks) || !c.Metadata.valid(ix.Capture, "1.0") {
		return false, Invalid
	}
	meta := ix.Metadata
	meta.Schema = "1.0"
	meta.Duration = c.Duration
	if c.Metadata != meta || c.Duration > ix.Duration {
		return false, Invalid
	}
	info := ix.Chunks[ordinal]
	if len(c.Frames) != info.Count {
		return false, Invalid
	}
	prev := int64(-1)
	observed := false
	for i := range c.Frames {
		f := &c.Frames[i]
		if f.Timestamp == nil || *f.Timestamp <= prev || *f.Timestamp > c.Duration || (f.Image != nil && string(f.Image) != "null") {
			return false, Invalid
		}
		f.Image = nil // Do not persist image-space information.
		prev = *f.Timestamp
		if f.Points == nil {
			continue
		}
		if len(f.Points) != 33 {
			return false, Invalid
		}
		for _, p := range f.Points {
			if p.X == nil || p.Y == nil || p.Z == nil || p.Visibility == nil || *p.Visibility < 0 || *p.Visibility > 1 {
				return false, Invalid
			}
		}
		observed = true
	}
	if *c.Frames[0].Timestamp != *info.Start || prev != *info.End {
		return false, Invalid
	}
	return observed, nil
}
func Decode(r io.Reader, out any) error {
	dec := json.NewDecoder(r)
	dec.DisallowUnknownFields()
	if err := dec.Decode(out); err != nil {
		return err
	}
	if _, err := dec.Token(); err != io.EOF {
		return Invalid
	}
	return nil
}

// Cap element allocations while decoding. A small JSON array element can expand
// into a much larger Go struct, even under the HTTP byte limit.
type infos []Info
type frames []Frame
type points []Point

func (v *infos) UnmarshalJSON(b []byte) error {
	// Each valid index entry needs at least 50 encoded bytes.
	result, err := decodeArray[Info](b, MaxIndexBytes/50)
	*v = result
	return err
}
func (v *frames) UnmarshalJSON(b []byte) error {
	result, err := decodeArray[Frame](b, 600)
	*v = result
	return err
}
func (v *points) UnmarshalJSON(b []byte) error {
	if bytes.Equal(b, []byte("null")) {
		*v = nil
		return nil
	}
	result, err := decodeArray[Point](b, 33)
	*v = result
	return err
}
func decodeArray[T any](b []byte, limit int) ([]T, error) {
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	first, err := dec.Token()
	if err != nil || first != json.Delim('[') {
		return nil, Invalid
	}
	result := []T{}
	for dec.More() {
		if len(result) >= limit {
			return nil, Invalid
		}
		var item T
		if err := dec.Decode(&item); err != nil {
			return nil, err
		}
		result = append(result, item)
	}
	_, err = dec.Token()
	return result, err
}
