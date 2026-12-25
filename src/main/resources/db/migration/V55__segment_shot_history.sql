ALTER TABLE v2.video_segment ADD COLUMN source_ms integer;
-- Keep exact original boundaries even after a player edits or removes a favourite.
CREATE TABLE v2.segment_shot (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    room_id text NOT NULL,
    event_id text NOT NULL,
    uid text NOT NULL,
    nickname text NOT NULL,
    video_id varchar(11) NOT NULL,
    start_ms integer NOT NULL CHECK (start_ms BETWEEN 0 AND 86400000),
    duration_ms integer NOT NULL CHECK (duration_ms BETWEEN 400 AND 10000),
    title text NOT NULL,
    source_ms integer,
    fired_at_ms bigint NOT NULL,
    UNIQUE(room_id, event_id)
);
CREATE INDEX segment_shot_player ON v2.segment_shot(uid, seq DESC);
