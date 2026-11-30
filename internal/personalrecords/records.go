// Package personalrecords separates private drafts, consent-based guest links,
// immutable official proposals, and append-only score corrections.
package personalrecords

import (
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"github.com/upphysical/backend/internal/matchplay"
	"time"
)

var Invalid = matchplay.Invalid
var Missing = matchplay.Missing
var Conflict = matchplay.Conflict
var Ineligible = errors.New("official participants require configured Kakao accounts")

type Participant struct {
	Team    string `json:"team"`
	UserID  string `json:"user_id"`
	GuestID string `json:"guest_id"`
	Alias   string `json:"alias"`
}
type Input struct {
	BaseRevision int                  `json:"base_revision"`
	Mode         string               `json:"mode"`
	PlayedAt     time.Time            `json:"played_at"`
	Region       string               `json:"region"`
	Court        string               `json:"court"`
	Note         string               `json:"note"`
	Participants []Participant        `json:"participants"`
	Sets         []matchplay.SetScore `json:"sets"`
}

func ScoresValid(sets []matchplay.SetScore) bool {
	if len(sets) < 1 || len(sets) > 5 {
		return false
	}
	for _, s := range sets {
		if s.A < 0 || s.A > 99 || s.B < 0 || s.B > 99 {
			return false
		}
	}
	return true
}
func (i Input) Validate(owner string) error {
	cap := matchplay.Capacity(i.Mode)
	if cap == 0 || i.BaseRevision < 0 || i.PlayedAt.IsZero() || i.PlayedAt.Year() < 1970 || i.PlayedAt.Year() > 2200 || !ScoresValid(i.Sets) || !matchplay.Text(i.Court, 0, 100) || !matchplay.Text(i.Note, 0, 500) {
		return Invalid
	}
	if i.Region != "" {
		if _, ok := matchplay.Regions[i.Region]; !ok {
			return Invalid
		}
	}
	if len(i.Participants) != cap {
		return Invalid
	}
	a, b, self := 0, 0, 0
	seen := map[string]bool{}
	for _, p := range i.Participants {
		if p.Team == "a" {
			a++
		} else if p.Team == "b" {
			b++
		} else {
			return Invalid
		}
		if !matchplay.Text(p.Alias, 0, 40) {
			return Invalid
		}
		key := ""
		if p.UserID == owner && p.GuestID == "" {
			self++
			key = "u:" + owner
		} else if p.UserID == "" && capture.ValidID(p.GuestID) {
			key = "g:" + p.GuestID
		} else {
			return Invalid
		}
		if seen[key] {
			return Invalid
		}
		seen[key] = true
	}
	if a != cap/2 || b != cap/2 || self != 1 {
		return Invalid
	}
	return nil
}

type Snapshot struct {
	Mode     string               `json:"mode"`
	PlayedAt time.Time            `json:"played_at"`
	Region   string               `json:"region"`
	TeamA    []string             `json:"team_a"`
	TeamB    []string             `json:"team_b"`
	Sets     []matchplay.SetScore `json:"sets"`
	Delta    int                  `json:"delta"`
}

func OfficialSnapshot(in Input, a, b []string) (Snapshot, error) {
	s := Snapshot{Mode: in.Mode, PlayedAt: in.PlayedAt, Region: in.Region, TeamA: a, TeamB: b, Sets: in.Sets}
	if _, ok := matchplay.Regions[in.Region]; !ok {
		return s, Invalid
	}
	r := matchplay.ResultInput{TeamA: a, TeamB: b, Sets: in.Sets}
	all := append(append([]string{}, a...), b...)
	if e := r.Validate(in.Mode, all); e != nil {
		return s, e
	}
	s.Delta = r.Delta()
	return s, nil
}
func (s Snapshot) Users() []string { return append(append([]string{}, s.TeamA...), s.TeamB...) }
func (s Snapshot) Has(id string) bool {
	for _, v := range s.Users() {
		if v == id {
			return true
		}
	}
	return false
}
func (s Snapshot) Points(id string) int {
	for _, v := range s.TeamA {
		if v == id {
			return s.Delta
		}
	}
	return -s.Delta
}

type Vote struct {
	UserID   string `json:"user_id"`
	Approved bool   `json:"approved"`
}
type Proposal struct {
	PolicyVersion        int    `json:"policy_version"`
	RequiredVotes        int    `json:"required_votes"`
	ApprovalCount        int    `json:"approval_count"`
	OnHold               bool   `json:"on_hold"`
	BaseRecordRevision   int    `json:"-"`
	ID                   string `json:"id"`
	Version              int    `json:"version"`
	BaseConfirmedVersion int    `json:"base_confirmed_version"`
	Status               string `json:"status"`
	SubmittedBy          string `json:"submitted_by"`
	Snapshot
	Confirmations []Vote `json:"confirmations"`
}
type OverlayInput struct {
	BaseRevision int                  `json:"base_revision"`
	Sets         []matchplay.SetScore `json:"sets"`
	Note         string               `json:"note"`
}
type Overlay struct {
	Revision int                  `json:"revision"`
	Sets     []matchplay.SetScore `json:"sets"`
	Note     string               `json:"note"`
}
type Record struct {
	ScoreRequestsPending int    `json:"score_requests_pending"`
	MyHoldActive         bool   `json:"my_hold_active"`
	CanApproveOwnHold    bool   `json:"can_approve_own_hold"`
	ID                   string `json:"id"`
	OwnerID              string `json:"owner_id"`
	Revision             int    `json:"revision"`
	Input
	Own              bool      `json:"own"`
	Hidden           bool      `json:"hidden"`
	Archived         bool      `json:"archived"`
	ConfirmedVersion int       `json:"confirmed_version"`
	Proposal         *Proposal `json:"proposal"`
	Confirmed        *Proposal `json:"confirmed"`
	PersonalOverlay  *Overlay  `json:"personal_overlay"`
	LegacyMeetingID  string    `json:"-"`
	Grandfather      bool      `json:"-"`
}
type Claim struct {
	ID                    string `json:"id"`
	ClaimantUserID        string `json:"claimant_user_id"`
	ClaimantDisplayName   string `json:"claimant_display_name"`
	ClaimantKakaoEligible bool   `json:"claimant_kakao_eligible"`
	Status                string `json:"status"`
	RecordCount           int    `json:"record_count"`
}
type Guest struct {
	ID           string  `json:"id"`
	Alias        string  `json:"alias"`
	LinkedUserID string  `json:"linked_user_id"`
	RecordCount  int     `json:"record_count"`
	ScopeDigest  string  `json:"scope_digest"`
	Claims       []Claim `json:"claims"`
}
type Invite struct {
	Code        string    `json:"code"`
	ExpiresAt   time.Time `json:"expires_at"`
	RecordCount int       `json:"record_count"`
}
type ClaimInput struct {
	Code        string `json:"code"`
	DisplayName string `json:"display_name"`
}
type ClaimApproval struct {
	ExpectedRecordCount int    `json:"expected_record_count"`
	ExpectedScopeDigest string `json:"expected_scope_digest"`
}
type ProposalInput struct {
	BaseRevision         int                  `json:"base_revision"`
	BaseConfirmedVersion int                  `json:"base_confirmed_version"`
	Sets                 []matchplay.SetScore `json:"sets"`
}

type Query struct {
	Limit      int
	BeforeTime time.Time
	BeforeID   string
}
type Page struct {
	Records    []Record `json:"records"`
	NextCursor string   `json:"next_cursor"`
}

func RequiredVotes(mode string, policy int) int {
	if mode == "singles" {
		return 2
	}
	if mode == "doubles" {
		if policy >= 2 {
			return 3
		}
		return 4
	}
	return 0
}
