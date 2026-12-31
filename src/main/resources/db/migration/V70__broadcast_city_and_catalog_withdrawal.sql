-- A host may label future broadcasts. No IP/device location or address is collected.
CREATE TABLE v2.broadcast_city (
    uid text PRIMARY KEY,
    city_id varchar(13) NOT NULL CHECK (city_id ~ '^[0-9]{13}$')
);
ALTER TABLE hh_highlight_game ADD COLUMN city_id varchar(13);
ALTER TABLE hh_highlight_game ADD COLUMN broadcast_mode text;
ALTER TABLE hh_highlight_game ADD COLUMN broadcast_ranked boolean;
UPDATE hh_highlight_game g SET broadcast_mode=s.mode, broadcast_ranked=s.ranked
FROM (SELECT DISTINCT ON(room_id, game_number) room_id,game_number,mode,ranked FROM hh_match_seat) s
WHERE s.room_id=g.room_id AND s.game_number=g.game_number;

-- Keep archived game references intact. Even the bundled fallback must respect withdrawal.
CREATE TABLE v2.withdrawn_catalog_media (
    id text PRIMARY KEY, withdrawn_by text NOT NULL, withdrawn_at timestamptz NOT NULL DEFAULT now()
);
ALTER VIEW v2.meme_catalog RENAME TO catalog_before_moderation;
CREATE VIEW v2.meme_catalog AS SELECT c.* FROM v2.catalog_before_moderation c
WHERE NOT EXISTS (SELECT 1 FROM v2.withdrawn_catalog_media w WHERE w.id=c.id);
