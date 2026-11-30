package store

import (
	"context"
	"testing"
)

func TestKakaoStoreRejectsInvalidIdentityWithoutDatabase(t *testing.T) {
	st := &Store{}
	for _, pair := range [][2]int64{{0, 1}, {1, 0}, {-1, 1}, {1, -1}} {
		if _, e := st.FindOrCreateKakaoUser(context.Background(), pair[0], pair[1]); e == nil {
			t.Fatal("invalid provider identity accepted")
		}
	}
}
