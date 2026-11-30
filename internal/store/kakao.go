package store

import (
	"context"
	"errors"
	"strconv"

	"github.com/google/uuid"
)

// FindOrCreateKakaoUser binds a server-verified, app-scoped provider identity.
// The unique external_id and atomic UPSERT keep concurrent first logins on one
// UUID. No local email/password fields are read, linked, or changed.
func (s *Store) FindOrCreateKakaoUser(ctx context.Context, appID, providerUserID int64) (string, error) {
	if appID <= 0 || providerUserID <= 0 {
		return "", errors.New("invalid Kakao identity")
	}
	externalID := "kakao:" + strconv.FormatInt(appID, 10) + ":" + strconv.FormatInt(providerUserID, 10)
	var id string
	err := s.Pool.QueryRow(ctx, `
		INSERT INTO users(id, external_id) VALUES ($1, $2)
		ON CONFLICT(external_id) DO UPDATE SET external_id=EXCLUDED.external_id
		RETURNING id::text`, uuid.NewString(), externalID).Scan(&id)
	return id, err
}
