BEGIN;
CREATE TABLE play_meetings (
 id uuid PRIMARY KEY,host_id uuid NOT NULL REFERENCES users(id),region text NOT NULL,
 mode text NOT NULL CHECK(mode IN ('singles','doubles')),title text NOT NULL CHECK(char_length(title) BETWEEN 1 AND 80),
 court text NOT NULL CHECK(char_length(court) BETWEEN 1 AND 100),starts_at timestamptz NOT NULL,
 status text NOT NULL DEFAULT 'open' CHECK(status IN ('open','closed','cancelled')),created_at timestamptz NOT NULL DEFAULT now(),
 CHECK(region IN ('seoul','busan','daegu','incheon','gwangju','daejeon','ulsan','sejong','gyeonggi','gangwon','chungbuk','chungnam','jeonbuk','jeonnam','gyeongbuk','gyeongnam','jeju'))
);
CREATE INDEX play_meetings_feed ON play_meetings(region,mode,created_at DESC,id DESC);
CREATE TABLE play_members (
 meeting_id uuid NOT NULL REFERENCES play_meetings(id) ON DELETE CASCADE,user_id uuid NOT NULL REFERENCES users(id),
 display_name text NOT NULL CHECK(char_length(display_name) BETWEEN 1 AND 64),
 state text NOT NULL CHECK(state IN ('pending','accepted','rejected','left')),accepted_at timestamptz,created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(meeting_id,user_id)
);
CREATE TABLE play_results (
 id uuid PRIMARY KEY,meeting_id uuid NOT NULL REFERENCES play_meetings(id) ON DELETE CASCADE,submitted_by uuid NOT NULL REFERENCES users(id),
 mode text NOT NULL CHECK(mode IN ('singles','doubles')),team_a uuid[] NOT NULL,team_b uuid[] NOT NULL,
 sets jsonb NOT NULL CHECK(jsonb_typeof(sets)='array' AND jsonb_array_length(sets) BETWEEN 1 AND 5),
 delta integer NOT NULL CHECK(delta BETWEEN -35 AND 35),status text NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','confirmed','rejected')),
 created_at timestamptz NOT NULL DEFAULT now(),
 CHECK(cardinality(team_a)=CASE WHEN mode='singles' THEN 1 ELSE 2 END),
 CHECK(cardinality(team_b)=CASE WHEN mode='singles' THEN 1 ELSE 2 END),CHECK(NOT (team_a && team_b)),
 CHECK(cardinality(team_a)=1 OR team_a[1]<>team_a[2]),CHECK(cardinality(team_b)=1 OR team_b[1]<>team_b[2])
);
CREATE UNIQUE INDEX play_results_one_live ON play_results(meeting_id) WHERE status IN ('pending','confirmed');
CREATE TABLE play_confirmations (
 result_id uuid NOT NULL REFERENCES play_results(id) ON DELETE CASCADE,user_id uuid NOT NULL REFERENCES users(id),
 approved boolean NOT NULL,created_at timestamptz NOT NULL DEFAULT now(),PRIMARY KEY(result_id,user_id)
);
CREATE TABLE play_ranking_ledger (
 result_id uuid NOT NULL REFERENCES play_results(id),meeting_id uuid NOT NULL REFERENCES play_meetings(id),user_id uuid NOT NULL REFERENCES users(id),
 display_name text NOT NULL,region text NOT NULL,mode text NOT NULL CHECK(mode IN ('singles','doubles')),
 delta integer NOT NULL CHECK(delta BETWEEN -35 AND 35),created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(result_id,user_id),UNIQUE(meeting_id,user_id)
);
CREATE INDEX play_ranking_region ON play_ranking_ledger(region,mode,user_id);
COMMIT;
