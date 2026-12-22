-- Only accepted game events, no speech, word text or webcam recordings.
CREATE TABLE hh_code_team_turn (
  room_id text NOT NULL, game_number integer NOT NULL, turn_id text NOT NULL,
  team_id text NOT NULL, explainer_uid text NOT NULL, guesser_uid text NOT NULL,
  score integer NOT NULL, rejected integer NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(room_id, game_number, turn_id)
);
CREATE INDEX hh_code_team_turn_expiry ON hh_code_team_turn(created_at);
CREATE TABLE hh_code_team_history (
  team_id text NOT NULL, room_id text NOT NULL, game_number integer NOT NULL,
  score integer NOT NULL, place integer NOT NULL, turns integer NOT NULL,
  rejected integer NOT NULL, mode text NOT NULL, ranked boolean NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(team_id,room_id,game_number)
);
-- Explicit, per-match approval for the optional paid event-only model.
CREATE TABLE hh_code_team_consent (
  room_id text NOT NULL, game_number integer NOT NULL, team_id text NOT NULL, uid text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(room_id,game_number,team_id,uid)
);
CREATE TABLE hh_code_team_ai (
  room_id text NOT NULL, game_number integer NOT NULL, team_id text NOT NULL,
  status text NOT NULL DEFAULT 'pending', analysis text,
  created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(room_id,game_number,team_id)
);
