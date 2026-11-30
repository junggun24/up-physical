BEGIN;
CREATE TABLE community_posts (
 id uuid PRIMARY KEY, author_id uuid NOT NULL REFERENCES users(id), display_name text NOT NULL CHECK(char_length(display_name) BETWEEN 1 AND 64),
 category text NOT NULL CHECK(category IN ('question','practice','equipment','court')),
 title text NOT NULL CHECK(char_length(title) BETWEEN 1 AND 120), body text NOT NULL CHECK(char_length(body) BETWEEN 1 AND 5000),
 created_at timestamptz NOT NULL DEFAULT now(), deleted_at timestamptz
);
CREATE INDEX community_posts_feed ON community_posts(created_at DESC,id DESC) WHERE deleted_at IS NULL;
CREATE TABLE community_comments (
 id uuid PRIMARY KEY, post_id uuid NOT NULL REFERENCES community_posts(id) ON DELETE CASCADE,
 author_id uuid NOT NULL REFERENCES users(id), display_name text NOT NULL CHECK(char_length(display_name) BETWEEN 1 AND 64),
 body text NOT NULL CHECK(char_length(body) BETWEEN 1 AND 2000), created_at timestamptz NOT NULL DEFAULT now(), deleted_at timestamptz
);
CREATE INDEX community_comments_post ON community_comments(post_id,created_at DESC,id DESC) WHERE deleted_at IS NULL;
CREATE TABLE community_bookmarks (
 owner_id uuid NOT NULL REFERENCES users(id), post_id uuid NOT NULL REFERENCES community_posts(id) ON DELETE CASCADE,
 created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(owner_id,post_id)
);
CREATE TABLE community_blocks (
 owner_id uuid NOT NULL REFERENCES users(id), user_id uuid NOT NULL REFERENCES users(id), created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(owner_id,user_id), CHECK(owner_id<>user_id)
);
CREATE INDEX community_blocks_reverse ON community_blocks(user_id,owner_id);
CREATE TABLE community_reports (
 reporter_id uuid NOT NULL REFERENCES users(id), target_id uuid NOT NULL, target_kind text NOT NULL CHECK(target_kind IN ('post','comment')),
 reason text NOT NULL CHECK(reason IN ('spam','abuse','privacy','rights','other')), detail text NOT NULL CHECK(char_length(detail)<=1000),
 created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(reporter_id,target_kind,target_id)
);
COMMIT;
