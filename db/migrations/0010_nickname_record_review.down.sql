BEGIN;
DROP TRIGGER personal_vote_policy ON personal_proposals;
DROP TRIGGER play_vote_policy ON play_results;
DROP FUNCTION fill_personal_vote_policy();
DROP FUNCTION fill_play_vote_policy();
DROP TABLE personal_score_revisions,play_review_holds,personal_review_holds,personal_score_requests,personal_link_requests,user_public_nicknames;
ALTER TABLE personal_proposals DROP COLUMN policy_version,DROP COLUMN required_votes,DROP COLUMN base_record_revision;
ALTER TABLE play_results DROP COLUMN policy_version,DROP COLUMN required_votes;
COMMIT;
