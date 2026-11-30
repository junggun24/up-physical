BEGIN;
-- Server-derived policy-cutover provenance. Only already-confirmed results
-- with a complete matching old ledger may retain score-only local-account
-- correction rights. Future records cannot manufacture grandfather status.
CREATE TABLE personal_legacy_baselines(meeting_id uuid PRIMARY KEY REFERENCES play_meetings(id),result_id uuid NOT NULL UNIQUE REFERENCES play_results(id),snapshot jsonb NOT NULL);
INSERT INTO personal_legacy_baselines(meeting_id,result_id,snapshot)
 SELECT m.id,r.id,jsonb_build_object('mode',m.mode,'played_at',m.starts_at,'region',m.region,'team_a',r.team_a,'team_b',r.team_b,'sets',r.sets,'delta',r.delta)
 FROM play_results r JOIN play_meetings m ON m.id=r.meeting_id
 WHERE r.status='confirmed' AND
 (SELECT count(*) FROM play_ranking_ledger l WHERE l.meeting_id=m.id AND l.result_id=r.id)=cardinality(r.team_a)+cardinality(r.team_b)
 AND NOT EXISTS(SELECT 1 FROM unnest(r.team_a||r.team_b) u WHERE NOT EXISTS(SELECT 1 FROM play_ranking_ledger l WHERE l.result_id=r.id AND l.meeting_id=m.id AND l.user_id=u AND l.region=m.region AND l.mode=m.mode AND l.delta=CASE WHEN u=ANY(r.team_a) THEN r.delta ELSE -r.delta END));
CREATE TABLE personal_guests(id uuid PRIMARY KEY,owner_id uuid NOT NULL REFERENCES users(id),alias text NOT NULL CHECK(char_length(alias)<=40),linked_user_id uuid REFERENCES users(id),invite_hash text UNIQUE,invite_generation integer NOT NULL DEFAULT 0,invite_expires_at timestamptz,created_at timestamptz NOT NULL DEFAULT now(),CHECK(linked_user_id IS NULL OR linked_user_id<>owner_id));
CREATE INDEX personal_guests_owner ON personal_guests(owner_id);
CREATE TABLE personal_claims(id uuid PRIMARY KEY,guest_id uuid NOT NULL REFERENCES personal_guests(id),claimant_id uuid NOT NULL REFERENCES users(id),display_name text NOT NULL CHECK(char_length(display_name)<=40),generation integer NOT NULL,status text NOT NULL CHECK(status IN('pending','approved','rejected','revoked')),approved_scope_digest text NOT NULL DEFAULT '',approved_record_count integer NOT NULL DEFAULT 0,created_at timestamptz NOT NULL DEFAULT now());
CREATE UNIQUE INDEX personal_claim_one_pending ON personal_claims(guest_id) WHERE status='pending';
CREATE TABLE personal_records(id uuid PRIMARY KEY,owner_id uuid NOT NULL REFERENCES users(id),revision integer NOT NULL CHECK(revision>0),body jsonb NOT NULL CHECK(jsonb_typeof(body)='object'),confirmed_version integer NOT NULL DEFAULT 0,legacy_meeting_id uuid UNIQUE REFERENCES play_meetings(id),legacy_grandfather boolean NOT NULL DEFAULT false,created_at timestamptz NOT NULL DEFAULT now(),CHECK(NOT legacy_grandfather OR legacy_meeting_id IS NOT NULL));
CREATE INDEX personal_records_owner ON personal_records(owner_id,created_at DESC);
CREATE TABLE personal_record_guests(record_id uuid NOT NULL REFERENCES personal_records(id),guest_id uuid NOT NULL REFERENCES personal_guests(id),PRIMARY KEY(record_id,guest_id));
CREATE INDEX personal_record_guests_guest ON personal_record_guests(guest_id,record_id);
CREATE TABLE personal_proposals(id uuid PRIMARY KEY,record_id uuid NOT NULL REFERENCES personal_records(id),version integer NOT NULL CHECK(version>0),base_confirmed_version integer NOT NULL,submitted_by uuid NOT NULL REFERENCES users(id),snapshot jsonb NOT NULL,status text NOT NULL CHECK(status IN('pending','confirmed','rejected','superseded','cancelled')),created_at timestamptz NOT NULL DEFAULT now(),UNIQUE(record_id,version));
CREATE UNIQUE INDEX personal_proposal_pending ON personal_proposals(record_id) WHERE status='pending';
CREATE TABLE personal_votes(proposal_id uuid NOT NULL REFERENCES personal_proposals(id),user_id uuid NOT NULL REFERENCES users(id),approved boolean NOT NULL,PRIMARY KEY(proposal_id,user_id));
CREATE TABLE personal_score_events(record_id uuid NOT NULL REFERENCES personal_records(id),version integer NOT NULL,user_id uuid NOT NULL REFERENCES users(id),display_name text NOT NULL,region text NOT NULL,mode text NOT NULL CHECK(mode IN('singles','doubles')),delta integer NOT NULL CHECK(delta BETWEEN -35 AND 35),match_delta integer NOT NULL CHECK(match_delta IN(-1,1)),kind text NOT NULL CHECK(kind IN('apply','reverse')),created_at timestamptz NOT NULL DEFAULT now(),PRIMARY KEY(record_id,version,user_id,kind));
CREATE INDEX personal_score_events_ranking ON personal_score_events(region,mode,user_id);
CREATE TABLE personal_record_hidden(record_id uuid NOT NULL REFERENCES personal_records(id),user_id uuid NOT NULL REFERENCES users(id),PRIMARY KEY(record_id,user_id));
CREATE TABLE personal_record_overlays(record_id uuid NOT NULL REFERENCES personal_records(id),user_id uuid NOT NULL REFERENCES users(id),revision integer NOT NULL CHECK(revision>0),sets jsonb NOT NULL,note text NOT NULL CHECK(char_length(note)<=500),PRIMARY KEY(record_id,user_id));
CREATE TABLE personal_record_archives(record_id uuid NOT NULL REFERENCES personal_records(id),user_id uuid NOT NULL REFERENCES users(id),snapshot jsonb NOT NULL,PRIMARY KEY(record_id,user_id));
COMMIT;
