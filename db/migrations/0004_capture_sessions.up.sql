-- Original motion recordings are independent of reference/scoring sessions.
BEGIN;

CREATE TABLE capture_sessions (
    user_id uuid NOT NULL REFERENCES users(id),
    session_id uuid NOT NULL,
    sport text NOT NULL CHECK (length(btrim(sport)) > 0),
    movement text NOT NULL CHECK (length(btrim(movement)) > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, session_id)
);

CREATE TABLE video_captures (
    user_id uuid NOT NULL,
    capture_id uuid NOT NULL,
    session_id uuid NOT NULL,
    metadata jsonb NOT NULL,
    metadata_sha256 char(64) NOT NULL,
    video_sha256 char(64) NOT NULL,
    video_bytes bigint NOT NULL CHECK (video_bytes > 0 AND video_bytes <= 536870912),
    bucket text NOT NULL,
    object_key text NOT NULL,
    stored_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, capture_id),
    FOREIGN KEY (user_id, session_id) REFERENCES capture_sessions(user_id, session_id)
);
CREATE INDEX video_captures_session_idx ON video_captures (user_id, session_id, stored_at DESC);

COMMIT;
