-- Track application separately from paid media generation.
ALTER TABLE neuro_game_order
    ADD COLUMN playback_failure_code varchar(96),
    ADD COLUMN playback_attempts integer NOT NULL DEFAULT 0;
-- Historical successes already had one confirmed application.
UPDATE neuro_game_order SET playback_attempts=1 WHERE applied_at IS NOT NULL OR played_at IS NOT NULL;
