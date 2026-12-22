CREATE TABLE IF NOT EXISTS hh_rematch_ready (
    room_id varchar(80) NOT NULL REFERENCES room(id) ON DELETE CASCADE,
    game_number integer NOT NULL,
    uid varchar(160) NOT NULL,
    PRIMARY KEY(room_id, game_number, uid)
);
