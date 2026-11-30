-- Increase the original-video bound without changing historical migration0004.
BEGIN;

ALTER TABLE video_captures
    DROP CONSTRAINT video_captures_video_bytes_check,
    ADD CONSTRAINT video_captures_video_bytes_check
        CHECK (video_bytes > 0 AND video_bytes <= 2147483648);

COMMIT;
