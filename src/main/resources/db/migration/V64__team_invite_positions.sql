-- Null means an ordinary invitation or an ordinary team.
ALTER TABLE room_invite ADD COLUMN target_team_id varchar(80),
    ADD COLUMN seat_index integer CHECK (seat_index IN (0, 1));
ALTER TABLE room_team ADD COLUMN second_seat_uid varchar(160);
