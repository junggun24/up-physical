package personalrecords

import (
	"github.com/upphysical/backend/internal/matchplay"
	"testing"
	"time"
)

const owner = "f6d03bba-7cf8-46dd-bc23-5c19c8a2d88c"
const guest = "2c621dfe-e45f-4b0d-9a6f-9b580b6d7c93"

func TestPersonalDraftAllowsIncompleteScoreButRequiresOwnedReferenceShape(t *testing.T) {
	in := Input{Mode: "singles", PlayedAt: time.Now().UTC(), Participants: []Participant{{Team: "a", UserID: owner}, {Team: "b", GuestID: guest}}, Sets: []matchplay.SetScore{{A: 3, B: 2}}}
	if in.Validate(owner) != nil {
		t.Fatal("incomplete private score must save")
	}
	in.Participants[1].UserID = guest
	in.Participants[1].GuestID = ""
	if in.Validate(owner) == nil {
		t.Fatal("arbitrary account bypassed guest consent")
	}
}
func TestOfficialSnapshotRequiresUniqueCompleteRosterAndSupportedSets(t *testing.T) {
	in := Input{Mode: "doubles", Region: "seoul", PlayedAt: time.Now().UTC(), Sets: []matchplay.SetScore{{A: 6, B: 2}, {A: 4, B: 6}}}
	a := []string{owner, guest}
	b := []string{"79ea1a6a-5cb3-49ca-b8df-79fbcdf2b56f", "7209fa37-5b6d-4ef2-97ad-4df182a738ea"}
	snapshot, e := OfficialSnapshot(in, a, b)
	if e != nil || snapshot.Delta != 2 {
		t.Fatal("all-set game difference")
	}
	b[1] = a[1]
	if _, e = OfficialSnapshot(in, a, b); e == nil {
		t.Fatal("duplicate participant accepted")
	}
	b[1] = ""
	if _, e = OfficialSnapshot(in, a, b); e == nil {
		t.Fatal("guest accepted in official roster")
	}
	in.Sets = []matchplay.SetScore{{A: 3, B: 2}}
	if _, e = OfficialSnapshot(in, a, []string{"79ea1a6a-5cb3-49ca-b8df-79fbcdf2b56f", "7209fa37-5b6d-4ef2-97ad-4df182a738ea"}); e == nil {
		t.Fatal("unfinished official score")
	}
}
