-- If larger originals exist this transaction fails; it never removes user data.
BEGIN;

ALTER TABLE video_captures
    DROP CONSTRAINT video_captures_video_bytes_check,
    ADD CONSTRAINT video_captures_video_bytes_check
        CHECK (video_bytes > 0 AND video_bytes <= 536870912);

COMMIT;
