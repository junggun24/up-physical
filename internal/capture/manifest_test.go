package capture

import (
	"encoding/json"
	"math"
	"strings"
	"testing"
)

func validManifest() Manifest {
	return Manifest{
		SchemaVersion: "1.0", SessionID: "cf4b7ed0-a3a7-4321-9ba4-5c35a6103789",
		CaptureID: "7911d026-2942-48cd-bf8b-f28b17b42d1e", Activity: Activity{"squat", "bodyweight"},
		CameraView: "front", Source: "import", Device: Device{"49f50748-a16e-4754-8726-20243815d781", "test", "test"},
		CreatedAt: "2026-11-05T03:00:00Z", Timing: Timing{Synchronization: "unsynchronized"},
		Video: Video{FileName: "video.mp4", MIMEType: "video/mp4", SizeBytes: 24, SHA256: strings.Repeat("a", 64), DurationMS: 1000, Width: 1920, Height: 1080, FrameTiming: "container_only"},
	}
}

func TestManifestPreservesGenericActivityAndUnknownTiming(t *testing.T) {
	m := validManifest()
	raw, _ := json.Marshal(m)
	got, err := Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	if got.Activity.Sport != "squat" || got.Timing.StartedAtUTC != nil || got.Video.NominalFPS != nil {
		t.Fatalf("metadata changed: %+v", got)
	}
}

func TestOriginalVideoSizeBoundary(t *testing.T) {
	for _, size := range []int64{1, (512 << 20) + 1, 1 << 30, (2 << 30) - 1, 2 << 30} {
		m := validManifest()
		m.Video.SizeBytes = size
		raw, err := json.Marshal(m)
		if err != nil {
			t.Fatal(err)
		}
		got, err := Parse(raw)
		if err != nil {
			t.Errorf("rejected %d-byte original: %v", size, err)
			continue
		}
		if got.Video.SizeBytes != size {
			t.Errorf("size changed: want %d got %d", size, got.Video.SizeBytes)
		}
	}
	for _, size := range []int64{-1, 0, (2 << 30) + 1} {
		m := validManifest()
		m.Video.SizeBytes = size
		if err := m.Validate(); err == nil {
			t.Errorf("accepted invalid %d-byte original", size)
		}
	}
}

func TestManifestRejectsInvalidBoundaries(t *testing.T) {
	for name, mutate := range map[string]func(*Manifest){
		"unsupported version":        func(m *Manifest) { m.SchemaVersion = "2.0" },
		"invalid uuid":               func(m *Manifest) { m.CaptureID = "../x" },
		"filename path":              func(m *Manifest) { m.Video.FileName = "../video.mp4" },
		"blank activity":             func(m *Manifest) { m.Activity.Sport = " " },
		"oversized video":            func(m *Manifest) { m.Video.SizeBytes = MaxVideoBytes + 1 },
		"bad sha":                    func(m *Manifest) { m.Video.SHA256 = "bad" },
		"invalid rotation":           func(m *Manifest) { m.Video.RotationDegrees = 17 },
		"empty video":                func(m *Manifest) { m.Video.SizeBytes = 0 },
		"no duration":                func(m *Manifest) { m.Video.DurationMS = 0 },
		"no dimensions":              func(m *Manifest) { m.Video.Width = 0 },
		"fake sync":                  func(m *Manifest) { m.Timing.Synchronization = "synchronized" },
		"fake imported capture time": func(m *Manifest) { s := "2026-11-05T03:00:00Z"; m.Timing.StartedAtUTC = &s },
		"nan fps":                    func(m *Manifest) { n := math.NaN(); m.Video.NominalFPS = &n },
		"infinite fps":               func(m *Manifest) { n := math.Inf(1); m.Video.NominalFPS = &n },
		"negative monotonic":         func(m *Manifest) { m.Source = "camera"; n := int64(-1); m.Timing.StartedAtMonotonicNS = &n },
		"non video mime":             func(m *Manifest) { m.Video.MIMEType = "text/html" },
	} {
		t.Run(name, func(t *testing.T) {
			m := validManifest()
			mutate(&m)
			if err := m.Validate(); err == nil {
				t.Fatal("accepted invalid metadata")
			}
		})
	}
}

func TestParseRejectsUnknownFieldsAndTrailingJSON(t *testing.T) {
	raw, _ := json.Marshal(validManifest())
	for _, data := range [][]byte{append(raw, []byte(" {}")...), []byte(strings.Replace(string(raw), `"schema_version":`, `"unexpected":true,"schema_version":`, 1))} {
		if _, err := Parse(data); err == nil {
			t.Fatal("accepted unknown/trailing metadata")
		}
	}
}
