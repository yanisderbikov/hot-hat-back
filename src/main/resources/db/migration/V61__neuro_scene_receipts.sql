-- Bind playback confirmations to an individual shot, including retries.
ALTER TABLE neuro_game_order ADD COLUMN IF NOT EXISTS requester_seen_event text;
ALTER TABLE neuro_game_order ADD COLUMN IF NOT EXISTS target_seen_event text;
