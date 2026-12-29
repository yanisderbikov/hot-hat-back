-- Completed tours are independent. A stale tab must not undo another page's progress.
CREATE TABLE player_guide (
    player_id uuid NOT NULL,
    section varchar(48) NOT NULL,
    PRIMARY KEY (player_id,section)
);
