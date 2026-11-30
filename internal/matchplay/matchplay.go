// Package matchplay contains local-account tennis recruitment and confirmed game-difference contracts.
package matchplay

import (
	"encoding/base64"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

var Invalid = errors.New("invalid match input")
var Missing = errors.New("match unavailable")
var Conflict = errors.New("match state conflict")

const MaxBodyBytes = 16 * 1024
const PageSize = 30

var Regions = map[string]string{"seoul": "서울", "busan": "부산", "daegu": "대구", "incheon": "인천", "gwangju": "광주", "daejeon": "대전", "ulsan": "울산", "sejong": "세종", "gyeonggi": "경기", "gangwon": "강원", "chungbuk": "충북", "chungnam": "충남", "jeonbuk": "전북", "jeonnam": "전남", "gyeongbuk": "경북", "gyeongnam": "경남", "jeju": "제주"}

func Capacity(mode string) int {
	switch mode {
	case "singles":
		return 2
	case "doubles":
		return 4
	}
	return 0
}
func Text(s string, min, max int) bool {
	if !utf8.ValidString(s) || utf8.RuneCountInString(s) > max || utf8.RuneCountInString(strings.TrimSpace(s)) < min {
		return false
	}
	for _, r := range s {
		if unicode.IsControl(r) {
			return false
		}
	}
	return true
}
func Name(name, id string) string {
	if strings.TrimSpace(name) != "" {
		return name
	}
	return "회원 " + id[len(id)-6:]
}

type MeetingInput struct {
	Region      string    `json:"region"`
	Mode        string    `json:"mode"`
	Title       string    `json:"title"`
	Court       string    `json:"court"`
	StartsAt    time.Time `json:"starts_at"`
	DisplayName string    `json:"display_name"`
}

func (m MeetingInput) Validate(now time.Time) error {
	if _, ok := Regions[m.Region]; !ok {
		return Invalid
	}
	if Capacity(m.Mode) == 0 || !Text(m.Title, 1, 80) || !Text(m.Court, 1, 100) || !Text(m.DisplayName, 0, 40) || m.StartsAt.Before(now.Add(-24*time.Hour)) || m.StartsAt.After(now.Add(365*24*time.Hour)) {
		return Invalid
	}
	return nil
}

type JoinInput struct {
	DisplayName string `json:"display_name"`
}
type Member struct {
	UserID      string `json:"user_id"`
	DisplayName string `json:"display_name"`
	State       string `json:"state"`
}
type Meeting struct {
	ID                 string              `json:"id"`
	HostID             string              `json:"host_id"`
	Region             string              `json:"region"`
	Mode               string              `json:"mode"`
	Title              string              `json:"title"`
	Court              string              `json:"court"`
	StartsAt           time.Time           `json:"starts_at"`
	CreatedAt          time.Time           `json:"created_at"`
	Status             string              `json:"status"`
	Accepted           int                 `json:"accepted"`
	Capacity           int                 `json:"capacity"`
	OwnState           string              `json:"own_state"`
	Own                bool                `json:"own"`
	WasParticipant     bool                `json:"was_participant"`
	Members            []Member            `json:"members,omitempty"`
	Result             *Result             `json:"result,omitempty"`
	SourceRecordID     string              `json:"source_record_id,omitempty"`
	OfficialCorrection *OfficialCorrection `json:"official_correction,omitempty"`
}

// Original Result remains history; this participant-only projection exposes the
// current confirmed correction without mutating the original play ledger.
type OfficialCorrection struct {
	Version int        `json:"version"`
	Sets    []SetScore `json:"sets"`
	Delta   int        `json:"delta"`
	Pending bool       `json:"pending"`
}
type MeetingPage struct {
	Meetings   []Meeting `json:"meetings"`
	NextCursor string    `json:"next_cursor,omitempty"`
}
type Query struct {
	Region, Mode string
	Mine         bool
	Limit        int
	BeforeTime   time.Time
	BeforeID     string
}

type SetScore struct {
	A int `json:"a"`
	B int `json:"b"`
}

func (s SetScore) Valid() bool {
	return (s.A == 6 && s.B >= 0 && s.B <= 4) || (s.A == 7 && (s.B == 5 || s.B == 6)) || (s.B == 6 && s.A >= 0 && s.A <= 4) || (s.B == 7 && (s.A == 5 || s.A == 6))
}

type ResultInput struct {
	TeamA []string   `json:"team_a"`
	TeamB []string   `json:"team_b"`
	Sets  []SetScore `json:"sets"`
}

func (r ResultInput) Validate(mode string, participants []string) error {
	cap := Capacity(mode)
	if cap == 0 || len(participants) != cap || len(r.TeamA) != cap/2 || len(r.TeamB) != cap/2 || len(r.Sets) < 1 || len(r.Sets) > 5 {
		return Invalid
	}
	allowed := map[string]bool{}
	for _, id := range participants {
		if !capture.ValidID(id) || allowed[id] {
			return Invalid
		}
		allowed[id] = true
	}
	seen := map[string]bool{}
	for _, team := range [][]string{r.TeamA, r.TeamB} {
		for _, id := range team {
			if !allowed[id] || seen[id] {
				return Invalid
			}
			seen[id] = true
		}
	}
	for _, s := range r.Sets {
		if !s.Valid() {
			return Invalid
		}
	}
	return nil
}
func (r ResultInput) Delta() int {
	n := 0
	for _, s := range r.Sets {
		n += s.A - s.B
	}
	return n
}
func (r ResultInput) Points(id string) int {
	for _, a := range r.TeamA {
		if a == id {
			return r.Delta()
		}
	}
	for _, b := range r.TeamB {
		if b == id {
			return -r.Delta()
		}
	}
	return 0
}

type Result struct {
	PolicyVersion int    `json:"policy_version"`
	RequiredVotes int    `json:"required_votes"`
	ApprovalCount int    `json:"approval_count"`
	OnHold        bool   `json:"on_hold"`
	MyHoldActive  bool   `json:"my_hold_active"`
	ID            string `json:"id"`
	MeetingID     string `json:"meeting_id"`
	SubmittedBy   string `json:"submitted_by"`
	ResultInput
	Status      string    `json:"status"`
	Delta       int       `json:"delta"`
	ConfirmedBy []string  `json:"confirmed_by"`
	CreatedAt   time.Time `json:"created_at"`
}
type Ranking struct {
	UserID      string `json:"user_id"`
	DisplayName string `json:"display_name"`
	Points      int    `json:"points"`
	Matches     int    `json:"matches"`
	Rank        int    `json:"rank"`
}

func EncodeCursor(t time.Time, id string) string {
	return base64.RawURLEncoding.EncodeToString([]byte(t.UTC().Format(time.RFC3339Nano) + "|" + id))
}
func DecodeCursor(s string) (time.Time, string, error) {
	if len(s) < 1 || len(s) > 200 {
		return time.Time{}, "", Invalid
	}
	raw, e := base64.RawURLEncoding.Strict().DecodeString(s)
	if e != nil {
		return time.Time{}, "", Invalid
	}
	parts := strings.Split(string(raw), "|")
	if len(parts) != 2 || !capture.ValidID(parts[1]) {
		return time.Time{}, "", Invalid
	}
	t, e := time.Parse(time.RFC3339Nano, parts[0])
	if e != nil {
		return time.Time{}, "", Invalid
	}
	return t, parts[1], nil
}
