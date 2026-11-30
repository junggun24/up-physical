// Package capture defines original motion recordings independently of analysis and sport.
package capture

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"path/filepath"
	"strings"
	"time"
	"unicode"

	"github.com/google/uuid"
)

const (
	MaxVideoBytes     int64 = 2 << 30
	MaxVideoSizeLabel       = "2 GiB"
	MaxMetadataBytes        = 64 << 10
)

type Activity struct {
	Sport    string `json:"sport"`
	Movement string `json:"movement"`
}

type Device struct {
	ID           string `json:"id"`
	Manufacturer string `json:"manufacturer"`
	Model        string `json:"model"`
}

type Timing struct {
	StartedAtUTC         *string `json:"recording_started_at_utc,omitempty"`
	StartedAtMonotonicNS *int64  `json:"recording_started_at_monotonic_ns,omitempty"`
	Synchronization      string  `json:"synchronization"`
}

type Video struct {
	FileName        string   `json:"file_name"`
	MIMEType        string   `json:"mime_type"`
	SizeBytes       int64    `json:"size_bytes"`
	SHA256          string   `json:"sha256"`
	DurationMS      int64    `json:"duration_ms"`
	Width           int      `json:"width"`
	Height          int      `json:"height"`
	RotationDegrees int      `json:"rotation_degrees"`
	NominalFPS      *float64 `json:"nominal_fps,omitempty"`
	FrameTiming     string   `json:"frame_timing"`
	AudioRecorded   *bool    `json:"audio_recorded,omitempty"`
}

type Manifest struct {
	SchemaVersion string   `json:"schema_version"`
	SessionID     string   `json:"session_id"`
	CaptureID     string   `json:"capture_id"`
	Activity      Activity `json:"activity"`
	CameraView    string   `json:"camera_view"`
	Source        string   `json:"source"`
	Device        Device   `json:"device"`
	CreatedAt     string   `json:"created_at"`
	Timing        Timing   `json:"timing"`
	Video         Video    `json:"video"`
}

func ValidID(s string) bool {
	id, err := uuid.Parse(s)
	return err == nil && id != uuid.Nil && id.String() == s
}

func Parse(raw []byte) (*Manifest, error) {
	if len(raw) > MaxMetadataBytes {
		return nil, fmt.Errorf("metadata exceeds 64 KiB")
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	var m Manifest
	if err := d.Decode(&m); err != nil {
		return nil, fmt.Errorf("invalid metadata JSON: %w", err)
	}
	if err := d.Decode(new(any)); err != io.EOF {
		return nil, fmt.Errorf("metadata must contain one JSON object")
	}
	if err := m.Validate(); err != nil {
		return nil, err
	}
	return &m, nil
}

func (m Manifest) Validate() error {
	fail := func(field string) error { return fmt.Errorf("invalid metadata field: %s", field) }
	if m.SchemaVersion != "1.0" {
		return fail("schema_version")
	}
	if !ValidID(m.SessionID) {
		return fail("session_id")
	}
	if !ValidID(m.CaptureID) {
		return fail("capture_id")
	}
	if !ValidID(m.Device.ID) {
		return fail("device.id")
	}
	for field, value := range map[string]string{"activity.sport": m.Activity.Sport, "activity.movement": m.Activity.Movement, "camera_view": m.CameraView, "device.manufacturer": m.Device.Manufacturer, "device.model": m.Device.Model} {
		if !validLabel(value, 256) {
			return fail(field)
		}
	}
	if m.Source != "camera" && m.Source != "import" {
		return fail("source")
	}
	if !validTime(m.CreatedAt) {
		return fail("created_at")
	}
	if m.Timing.Synchronization != "unsynchronized" {
		return fail("timing.synchronization")
	}
	if m.Timing.StartedAtUTC != nil && !validTime(*m.Timing.StartedAtUTC) {
		return fail("timing.recording_started_at_utc")
	}
	if m.Timing.StartedAtMonotonicNS != nil && *m.Timing.StartedAtMonotonicNS < 0 {
		return fail("timing.recording_started_at_monotonic_ns")
	}
	if m.Source == "import" && (m.Timing.StartedAtUTC != nil || m.Timing.StartedAtMonotonicNS != nil) {
		return fail("timing: import capture time must remain unknown")
	}
	v := m.Video
	if !validLabel(v.FileName, 128) || strings.ContainsAny(v.FileName, "/\\") || v.FileName == "." || v.FileName == ".." {
		return fail("video.file_name")
	}
	ext := strings.ToLower(filepath.Ext(v.FileName))
	if (v.MIMEType != "video/mp4" || ext != ".mp4") && (v.MIMEType != "video/quicktime" || ext != ".mov") {
		return fail("video.mime_type/file_name")
	}
	if v.SizeBytes <= 0 || v.SizeBytes > MaxVideoBytes {
		return fail("video.size_bytes")
	}
	hash, err := hex.DecodeString(v.SHA256)
	if err != nil || len(hash) != sha256.Size || strings.ToLower(v.SHA256) != v.SHA256 {
		return fail("video.sha256")
	}
	if v.DurationMS <= 0 {
		return fail("video.duration_ms")
	}
	if v.Width <= 0 || v.Width > 16384 || v.Height <= 0 || v.Height > 16384 {
		return fail("video.width/height")
	}
	if v.RotationDegrees != 0 && v.RotationDegrees != 90 && v.RotationDegrees != 180 && v.RotationDegrees != 270 {
		return fail("video.rotation_degrees")
	}
	if v.NominalFPS != nil && (math.IsNaN(*v.NominalFPS) || math.IsInf(*v.NominalFPS, 0) || *v.NominalFPS <= 0 || *v.NominalFPS > 1000) {
		return fail("video.nominal_fps")
	}
	if v.FrameTiming != "container_only" {
		return fail("video.frame_timing")
	}
	return nil
}

// Canonical normalizes JSON whitespace, key order and omitted optional values for replay checks.
// It does not rewrite metadata values or original video bytes.
func (m Manifest) Canonical() ([]byte, string, error) {
	raw, err := json.Marshal(m)
	if err != nil {
		return nil, "", err
	}
	sum := sha256.Sum256(raw)
	return raw, hex.EncodeToString(sum[:]), nil
}

func validLabel(s string, max int) bool {
	return strings.TrimSpace(s) != "" && len(s) <= max && !strings.ContainsFunc(s, unicode.IsControl)
}

func validTime(s string) bool {
	if len(s) > 64 {
		return false
	}
	_, err := time.Parse(time.RFC3339Nano, s)
	return err == nil
}
