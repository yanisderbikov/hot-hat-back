-- Millisecond position of the actual strongest reaction in a capture fragment.
ALTER TABLE hh_highlight_segment ADD COLUMN IF NOT EXISTS peak_ms integer NOT NULL DEFAULT 0;
