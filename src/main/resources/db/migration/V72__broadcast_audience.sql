ALTER TABLE hh_highlight_game ADD COLUMN view_count bigint NOT NULL DEFAULT 0;

-- Keep deduplication separate from the lifetime counter and from profile saves.
CREATE TABLE hh_highlight_view (
    game_id text REFERENCES hh_highlight_game(id) ON DELETE CASCADE,
    viewer text NOT NULL,
    seen_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(game_id,viewer)
);
CREATE INDEX hh_highlight_view_expiry ON hh_highlight_view(seen_at);
CREATE INDEX hh_air_host_avatar_idx ON v2.player_avatar(sha256);
