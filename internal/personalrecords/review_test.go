package personalrecords

import "testing"

func TestPublicNicknameNormalizationAndPrivateAliasBoundary(t *testing.T) {
	display, key, e := NormalizeNickname(" Ａlice ")
	if e != nil || display != "Alice" || key != "alice" {
		t.Fatal("NFKC/casefold profile mismatch")
	}
	_, other, e := NormalizeNickname("aLICE")
	if e != nil || other != key {
		t.Fatal("case collision not canonical")
	}
	if _, _, e = NormalizeNickname("테니스_친구"); e != nil {
		t.Fatal("Korean nickname rejected")
	}
	for _, bad := range []string{"a", "a b", "a%", "a@example.com", "a\nb", "a/b"} {
		if _, _, e = NormalizeNickname(bad); e == nil {
			t.Fatal("unsafe nickname accepted")
		}
	}
}
