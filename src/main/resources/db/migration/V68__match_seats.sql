CREATE TABLE hh_match_seat (
    room_id text NOT NULL, game_number int NOT NULL, uid text NOT NULL,
    finished_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, room_name text,
    team_id text NOT NULL, team_name text, fixed_team text, nickname text, bot boolean NOT NULL,
    score int NOT NULL, place int NOT NULL, guessed int NOT NULL, explained int NOT NULL,
    turns int NOT NULL, rejected int NOT NULL, mode text, ranked boolean NOT NULL,
    PRIMARY KEY(room_id, game_number, uid)
);
CREATE INDEX hh_match_mine ON hh_match_seat(uid,finished_at DESC,room_id,game_number DESC);
