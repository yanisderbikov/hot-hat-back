ALTER TABLE room ADD COLUMN test_clip_game_number integer;

-- Preserve the session of an already recording test during a rolling deploy.
UPDATE room r SET test_clip_game_number = r.game_number
WHERE r.is_test_room AND EXISTS (
    SELECT 1 FROM hh_highlight_game h
    WHERE h.room_id = r.id AND h.game_number = r.game_number
);
