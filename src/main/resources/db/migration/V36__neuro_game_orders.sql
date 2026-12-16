-- Game neuro orders remain private until application. Match expiry is derived
-- from room + game_number, but historical orders and their media are retained.
CREATE TABLE neuro_game_reference (
    room_id text NOT NULL,
    game_number integer NOT NULL,
    player_uid text NOT NULL,
    object_key text NOT NULL,
    content_type text NOT NULL,
    consent_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (room_id,game_number,player_uid)
);
CREATE TABLE neuro_game_order (
    id text PRIMARY KEY,
    room_id text NOT NULL,
    game_number integer NOT NULL,
    requester_uid text NOT NULL,
    target_uid text NOT NULL,
    target_name text NOT NULL,
    preset text NOT NULL CHECK (preset IN ('frutini','ketchup','syrup','boiling')),
    reference_key text NOT NULL,
    reference_mime text NOT NULL,
    state text NOT NULL CHECK (state IN ('queued','starting','processing','ready','failed')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    applied_at timestamptz,
    applied_event_id text,
    played_at timestamptz
);
CREATE UNIQUE INDEX neuro_game_one_inflight ON neuro_game_order(requester_uid)
    WHERE state IN ('queued','starting','processing');
CREATE INDEX neuro_game_owner_history ON neuro_game_order(requester_uid,created_at DESC);
CREATE INDEX neuro_game_queue ON neuro_game_order(state,created_at);
