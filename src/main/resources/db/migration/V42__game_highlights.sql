CREATE TABLE hh_highlight_game (
 id text PRIMARY KEY, room_id text NOT NULL, game_number integer NOT NULL,
 room_name text NOT NULL, host_uid text NOT NULL, test_room boolean NOT NULL,
 status text NOT NULL DEFAULT 'capture',
 created_at timestamptz NOT NULL DEFAULT now(), last_seen timestamptz NOT NULL DEFAULT now(),
 recorder_uid text, lease_until timestamptz, ready_after timestamptz,
 output_key text, output_bytes bigint, share_token text UNIQUE, failure text,
 attempts integer NOT NULL DEFAULT 0,
 UNIQUE(room_id, game_number)
);
CREATE TABLE hh_highlight_player (
 game_id text REFERENCES hh_highlight_game(id) ON DELETE CASCADE,
 uid text, name text NOT NULL, team_id text, bot boolean NOT NULL DEFAULT false,
 consent boolean NOT NULL DEFAULT false, PRIMARY KEY (game_id, uid)
);
CREATE TABLE hh_highlight_mark (
 game_id text REFERENCES hh_highlight_game(id) ON DELETE CASCADE,
 uid text, at_ms bigint NOT NULL, bucket bigint NOT NULL,
 PRIMARY KEY(game_id,uid,bucket)
);
CREATE TABLE hh_highlight_segment (
 game_id text REFERENCES hh_highlight_game(id) ON DELETE CASCADE,
 segment_id text, start_ms bigint NOT NULL, duration_ms integer NOT NULL,
 score double precision NOT NULL, object_key text NOT NULL,
 PRIMARY KEY(game_id,segment_id)
);
CREATE TABLE hh_highlight_save (
 game_id text REFERENCES hh_highlight_game(id) ON DELETE CASCADE,
 uid text, saved_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(game_id,uid)
);
CREATE INDEX hh_highlight_queue_idx ON hh_highlight_game(status,last_seen);
CREATE INDEX hh_highlight_saved_idx ON hh_highlight_save(uid,saved_at DESC);
