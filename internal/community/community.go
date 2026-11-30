// Package community defines the bounded text-only community contract.
package community

import (
	"encoding/base64"
	"errors"
	"github.com/upphysical/backend/internal/capture"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

var Invalid = errors.New("invalid community input")
var Missing = errors.New("community resource unavailable")
var Conflict = errors.New("community identifier conflict")

const MaxBodyBytes = 32 * 1024
const PageSize = 30

type PostInput struct {
	DisplayName string `json:"display_name"`
	Category    string `json:"category"`
	Title       string `json:"title"`
	Body        string `json:"body"`
}

func (p PostInput) Validate() error {
	if !Text(p.Title, 1, 120, false) || !Text(p.Body, 1, 5000, true) || !Text(p.DisplayName, 0, 40, false) {
		return Invalid
	}
	switch p.Category {
	case "question", "practice", "equipment", "court":
		return nil
	}
	return Invalid
}

type CommentInput struct {
	DisplayName string `json:"display_name"`
	Body        string `json:"body"`
}

func (c CommentInput) Validate() error {
	if !Text(c.Body, 1, 2000, true) || !Text(c.DisplayName, 0, 40, false) {
		return Invalid
	}
	return nil
}

type ReportInput struct {
	Reason string `json:"reason"`
	Detail string `json:"detail"`
}

func (r ReportInput) Validate() error {
	if !Text(r.Detail, 0, 1000, true) {
		return Invalid
	}
	switch r.Reason {
	case "spam", "abuse", "privacy", "rights", "other":
		return nil
	}
	return Invalid
}
func Text(s string, minimum, maximum int, multiline bool) bool {
	if !utf8.ValidString(s) || utf8.RuneCountInString(s) > maximum || utf8.RuneCountInString(strings.TrimSpace(s)) < minimum {
		return false
	}
	for _, r := range s {
		if unicode.IsControl(r) && !(multiline && (r == '\n' || r == '\t' || r == '\r')) {
			return false
		}
	}
	return true
}
func DisplayName(name, id string) string {
	if strings.TrimSpace(name) != "" {
		return name
	}
	return "익명회원 " + id[len(id)-6:]
}

type Post struct {
	ID          string    `json:"id"`
	AuthorID    string    `json:"author_id"`
	DisplayName string    `json:"display_name"`
	Category    string    `json:"category"`
	Title       string    `json:"title"`
	Body        string    `json:"body"`
	CreatedAt   time.Time `json:"created_at"`
	Own         bool      `json:"own"`
	Bookmarked  bool      `json:"bookmarked"`
}
type Comment struct {
	ID          string    `json:"id"`
	PostID      string    `json:"post_id"`
	AuthorID    string    `json:"author_id"`
	DisplayName string    `json:"display_name"`
	Body        string    `json:"body"`
	CreatedAt   time.Time `json:"created_at"`
	Own         bool      `json:"own"`
}
type Query struct {
	BeforeTime time.Time
	BeforeID   string
	Category   string
	Bookmarked bool
	Limit      int
}
type PostPage struct {
	Posts      []Post `json:"posts"`
	NextCursor string `json:"next_cursor"`
}
type CommentPage struct {
	Comments   []Comment `json:"comments"`
	NextCursor string    `json:"next_cursor"`
}
type Block struct {
	UserID    string    `json:"user_id"`
	CreatedAt time.Time `json:"created_at"`
}

func EncodeCursor(at time.Time, id string) string {
	return base64.RawURLEncoding.EncodeToString([]byte(at.UTC().Format(time.RFC3339Nano) + "|" + id))
}
func DecodeCursor(s string) (time.Time, string, error) {
	if len(s) > 180 {
		return time.Time{}, "", Invalid
	}
	raw, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return time.Time{}, "", Invalid
	}
	parts := strings.Split(string(raw), "|")
	if len(parts) != 2 || !capture.ValidID(parts[1]) {
		return time.Time{}, "", Invalid
	}
	at, err := time.Parse(time.RFC3339Nano, parts[0])
	if err != nil || at.IsZero() || EncodeCursor(at, parts[1]) != s {
		return time.Time{}, "", Invalid
	}
	return at, parts[1], nil
}
