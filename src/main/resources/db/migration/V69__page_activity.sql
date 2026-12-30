-- One cursor per live subject. We store neither media URLs nor chat text.
CREATE TABLE hh_page_activity (
    player_id uuid NOT NULL,
    kind text NOT NULL,
    subject text NOT NULL,
    seen text NOT NULL,
    PRIMARY KEY (player_id,kind,subject)
);
