package community

import (
	"strings"
	"testing"
	"time"
)

func TestTextInputRejectsMediaUnknownContentAndLimits(t *testing.T) {
	valid := PostInput{Title: "오늘 포핸드 연습", Body: "함께 이야기해요", Category: "practice"}
	if err := valid.Validate(); err != nil {
		t.Fatal(err)
	}
	for _, input := range []PostInput{
		{Title: " ", Body: "내용", Category: "practice"},
		{Title: "제목", Body: strings.Repeat("가", 5001), Category: "practice"},
		{Title: "제목", Body: "내용", Category: "unknown"},
		{Title: "제목\n다음", Body: "내용", Category: "practice"},
		{Title: "제목", Body: "내용", Category: "practice", DisplayName: strings.Repeat("가", 41)},
	} {
		if input.Validate() == nil {
			t.Fatalf("accepted invalid: %+v", input)
		}
	}
}

func TestCursorRoundTripAndRejectTampering(t *testing.T) {
	at := time.Date(2026, 11, 18, 1, 2, 3, 4, time.UTC)
	cursor := EncodeCursor(at, "24b85375-71f5-4e5e-a3bc-a124da6345fd")
	got, id, err := DecodeCursor(cursor)
	if err != nil || !got.Equal(at) || id != "24b85375-71f5-4e5e-a3bc-a124da6345fd" {
		t.Fatal(got, id, err)
	}
	for _, bad := range []string{"bad", cursor + "=", strings.Repeat("a", 200)} {
		if _, _, err := DecodeCursor(bad); err == nil {
			t.Fatal("accepted", bad)
		}
	}
}
