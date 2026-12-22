-- Optional edit metadata only. Existing clips stay playable.
ALTER TABLE hh_highlight_segment ADD COLUMN IF NOT EXISTS hook_score double precision NOT NULL DEFAULT 0;
ALTER TABLE hh_highlight_segment ADD COLUMN IF NOT EXISTS focus_track text NOT NULL DEFAULT '';
ALTER TABLE hh_highlight_game ADD COLUMN IF NOT EXISTS focus_track text NOT NULL DEFAULT '';
