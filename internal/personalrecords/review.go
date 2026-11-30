package personalrecords

import (
	"github.com/upphysical/backend/internal/matchplay"
	"golang.org/x/text/cases"
	"golang.org/x/text/unicode/norm"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

func NormalizeNickname(value string) (string, string, error) {
	display := norm.NFKC.String(strings.TrimSpace(value))
	if !utf8.ValidString(display) || utf8.RuneCountInString(display) < 2 || utf8.RuneCountInString(display) > 20 {
		return "", "", Invalid
	}
	for _, r := range display {
		if !unicode.IsLetter(r) && !unicode.IsDigit(r) && r != '_' && r != '-' {
			return "", "", Invalid
		}
	}
	return display, cases.Fold().String(display), nil
}

type PublicProfile struct {
	Nickname   string `json:"nickname"`
	Searchable bool   `json:"searchable"`
}
type PublicMember struct {
	UserID   string `json:"user_id"`
	Nickname string `json:"nickname"`
}
type SearchResult struct {
	Members []PublicMember `json:"members"`
	Limited bool           `json:"limited"`
}
type LinkInput struct {
	GuestID             string `json:"guest_id"`
	TargetUserID        string `json:"target_user_id"`
	ExpectedRecordCount int    `json:"expected_record_count"`
	ExpectedScopeDigest string `json:"expected_scope_digest"`
}
type LinkRequest struct {
	ID               string    `json:"id"`
	GuestID          string    `json:"guest_id"`
	TargetUserID     string    `json:"target_user_id"`
	AuthorNickname   string    `json:"author_nickname"`
	TargetNickname   string    `json:"target_nickname"`
	Status           string    `json:"status"`
	RecordCount      int       `json:"record_count"`
	ScopeDigest      string    `json:"scope_digest"`
	ExpiresAt        time.Time `json:"expires_at"`
	Stale            bool      `json:"stale"`
	ChangesRequested bool      `json:"changes_requested"`
	CreatedAt        time.Time `json:"-"`
	OwnerID          string    `json:"-"`
}
type PreviewRecord struct {
	ID                  string               `json:"id"`
	Revision            int                  `json:"revision"`
	Mode                string               `json:"mode"`
	PlayedAt            time.Time            `json:"played_at"`
	Region              string               `json:"region"`
	Court               string               `json:"court"`
	Sets                []matchplay.SetScore `json:"sets"`
	TargetTeam          string               `json:"target_team"`
	BaseProposalVersion int                  `json:"base_proposal_version"`
}
type LinkPage struct {
	Requests   []LinkRequest `json:"requests"`
	NextCursor string        `json:"next_cursor"`
}
type PreviewPage struct {
	Records    []PreviewRecord `json:"records"`
	NextCursor string          `json:"next_cursor"`
}
type ScoreInput struct {
	RecordID            string               `json:"record_id"`
	BaseRevision        int                  `json:"base_revision"`
	BaseProposalVersion int                  `json:"base_proposal_version"`
	Sets                []matchplay.SetScore `json:"sets"`
	Reason              string               `json:"reason"`
}
type ScoreRequest struct {
	ID                      string               `json:"id"`
	RecordID                string               `json:"record_id"`
	RequesterNickname       string               `json:"requester_nickname"`
	Own                     bool                 `json:"own"`
	Status                  string               `json:"status"`
	HoldActive              bool                 `json:"hold_active"`
	BaseRevision            int                  `json:"base_revision"`
	BaseProposalVersion     int                  `json:"base_proposal_version"`
	Sets                    []matchplay.SetScore `json:"sets"`
	Reason                  string               `json:"reason"`
	CreatedAt               time.Time            `json:"created_at"`
	ResolvedRevision        int                  `json:"resolved_revision"`
	ResolvedProposalVersion int                  `json:"resolved_proposal_version"`
	RequesterID             string               `json:"-"`
	LinkRequestID           string               `json:"-"`
	HoldScope               string               `json:"-"`
}
type ScoreResolve struct {
	BaseRevision        int    `json:"base_revision"`
	BaseProposalVersion int    `json:"base_proposal_version"`
	Decision            string `json:"decision"`
}
type ScoreApprove struct {
	BaseRevision    int `json:"base_revision"`
	ProposalVersion int `json:"proposal_version"`
}
