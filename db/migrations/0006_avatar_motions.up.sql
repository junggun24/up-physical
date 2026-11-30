BEGIN;
CREATE TABLE avatar_motions (
 owner_id uuid NOT NULL REFERENCES users(id), capture_id uuid NOT NULL,
 pose_index jsonb NOT NULL, expected_chunks integer NOT NULL CHECK(expected_chunks>0),
 duration_us bigint NOT NULL CHECK(duration_us>0), ready boolean NOT NULL DEFAULT false,
 created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(owner_id,capture_id)
);
CREATE TABLE avatar_motion_chunks (
 owner_id uuid NOT NULL, capture_id uuid NOT NULL, ordinal integer NOT NULL CHECK(ordinal>=0),
 pose_chunk jsonb NOT NULL, observed boolean NOT NULL,
 PRIMARY KEY(owner_id,capture_id,ordinal),
 FOREIGN KEY(owner_id,capture_id) REFERENCES avatar_motions(owner_id,capture_id) ON DELETE CASCADE
);
CREATE INDEX avatar_motion_library ON avatar_motions(owner_id,created_at DESC,capture_id) WHERE ready;
COMMIT;
