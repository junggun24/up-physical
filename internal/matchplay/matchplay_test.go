package matchplay

import (
	"testing"
	"time"
)

var people = []string{"00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000002", "00000000-0000-0000-0000-000000000003", "00000000-0000-0000-0000-000000000004"}

func TestAllCompletedSetsCountGamesInsteadOfMatchWinner(t *testing.T) {
	in := ResultInput{TeamA: people[:1], TeamB: people[1:2], Sets: []SetScore{{6, 2}, {4, 6}}}
	if err := in.Validate("singles", people[:2]); err != nil {
		t.Fatal(err)
	}
	if in.Delta() != 2 {
		t.Fatal(in.Delta())
	}
	in = ResultInput{TeamA: people[:2], TeamB: people[2:], Sets: []SetScore{{6, 2}}}
	if err := in.Validate("doubles", people); err != nil {
		t.Fatal(err)
	}
	for _, id := range people {
		want := 4
		if id == people[2] || id == people[3] {
			want = -4
		}
		if in.Points(id) != want {
			t.Fatalf("%s %d", id, in.Points(id))
		}
	}
}

func TestOnlySupportedCompletedSetsAndExactRosterAreAccepted(t *testing.T) {
	for _, bad := range []SetScore{{6, 5}, {7, 4}, {8, 6}, {10, 8}, {0, 0}, {6, -1}, {99, 0}} {
		in := ResultInput{TeamA: people[:1], TeamB: people[1:2], Sets: []SetScore{bad}}
		if in.Validate("singles", people[:2]) == nil {
			t.Fatalf("bad set accepted%v", bad)
		}
	}
	for _, good := range []SetScore{{6, 0}, {0, 6}, {7, 5}, {6, 7}, {7, 6}} {
		in := ResultInput{TeamA: people[:1], TeamB: people[1:2], Sets: []SetScore{good}}
		if in.Validate("singles", people[:2]) != nil {
			t.Fatalf("supported set rejected%v", good)
		}
	}
	invalid := []ResultInput{{TeamA: people[:1], TeamB: people[:1], Sets: []SetScore{{6, 2}}}, {TeamA: people[:1], TeamB: people[1:2]},
		{TeamA: people[:1], TeamB: people[2:3], Sets: []SetScore{{6, 2}}}, {TeamA: people[:1], TeamB: people[1:2], Sets: make([]SetScore, 6)}}
	for _, in := range invalid {
		if in.Validate("singles", people[:2]) == nil {
			t.Fatal("invalid roster/sets accepted", in)
		}
	}
}

func TestMeetingRegionModeNamesAndScheduleAreBounded(t *testing.T) {
	now := time.Date(2026, 11, 18, 1, 0, 0, 0, time.UTC)
	in := MeetingInput{Region: "seoul", Mode: "singles", Title: "단식 연습", Court: "공개할 코트 이름", StartsAt: now.Add(time.Hour)}
	if in.Validate(now) != nil {
		t.Fatal("valid meeting rejected")
	}
	for _, modify := range []func(*MeetingInput){func(x *MeetingInput) { x.Region = "street address" }, func(x *MeetingInput) { x.Mode = "triples" }, func(x *MeetingInput) { x.Title = "" }, func(x *MeetingInput) { x.StartsAt = now.Add(366 * 24 * time.Hour) }, func(x *MeetingInput) { x.Court = "bad\x00name" }} {
		bad := in
		modify(&bad)
		if bad.Validate(now) == nil {
			t.Fatal("invalid meeting accepted", bad)
		}
	}
	if Capacity("singles") != 2 || Capacity("doubles") != 4 || Capacity("bad") != 0 {
		t.Fatal("capacity")
	}
	if len(Regions) != 17 {
		t.Fatal("sido registry")
	}
}

func TestQueryCursorIsBoundedAndRoundTrips(t *testing.T) {
	now := time.Date(2026, 11, 18, 1, 0, 0, 0, time.UTC)
	encoded := EncodeCursor(now, people[0])
	tm, id, err := DecodeCursor(encoded)
	if err != nil || !tm.Equal(now) || id != people[0] {
		t.Fatal(tm, id, err)
	}
	for _, bad := range []string{"bad", "", encoded + "junk"} {
		if _, _, err := DecodeCursor(bad); err == nil {
			t.Fatal("accepted", bad)
		}
	}
}
