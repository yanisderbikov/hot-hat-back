-- Keep all old IDs playable for saved shots. Only the catalogue collapses equal files.
CREATE TABLE v2.meme_digest (
    storage_key text PRIMARY KEY,
    stamp text NOT NULL,
    digest varchar(64) NOT NULL
);
CREATE VIEW v2.meme_catalog AS
WITH published AS (
    SELECT s.id, s.title, s.video_id, s.start_ms, s.duration_ms, s.created_at,
           'segments/' || s.id || '.mp4' AS storage_key, NULL::text AS poster_key,
           extract(epoch FROM s.created_at)::text AS stamp, NULL::text AS owner_uid,
           NULL::text AS nickname, NULL::text AS language
    FROM v2.video_segment s
    UNION ALL
    SELECT m.slug, m.title, NULL, 0, m.duration_ms, m.created_at, a.storage_key, poster.storage_key,
           concat(a.revision, ':', extract(epoch FROM a.uploaded_at), ':', a.size_bytes),
           b.legacy_id, p.nickname, m.division_language
    FROM v2.meme m
    JOIN v2.meme_asset a ON a.meme_id=m.id AND a.kind='video' AND a.state='ready'
    LEFT JOIN v2.meme_asset poster ON poster.meme_id=m.id AND poster.kind='poster' AND poster.state='ready'
    LEFT JOIN v2.legacy_id_bridge b ON b.v2_id=m.owner_player_id AND b.kind='player'
    LEFT JOIN v2.player_profile p ON p.player_id=m.owner_player_id
    WHERE m.status='active'
    UNION ALL
    SELECT 'builtin-bmw-drugoy-ne-znayu','BMW — другой не знаю',NULL,0,5000,'epoch'::timestamptz,
           NULL,NULL,NULL,NULL,NULL,'ru'
    WHERE NOT EXISTS (SELECT 1 FROM v2.meme m JOIN v2.meme_asset a ON a.meme_id=m.id
                      WHERE m.slug='builtin-bmw-drugoy-ne-znayu' AND a.kind='video' AND a.state='ready'
                      AND m.status='active')
)
SELECT c.*, d.digest, coalesce('sha:' || d.digest, 'id:' || c.id) AS content_key
FROM published c LEFT JOIN v2.meme_digest d USING(storage_key, stamp);

-- Old releases can continue writing segment picks during a rolling deployment.
CREATE TABLE v2.upload_pick (
    uid varchar(160) NOT NULL,
    media_id varchar(180) NOT NULL,
    alias varchar(120) NOT NULL,
    added_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(uid, media_id)
);
CREATE VIEW v2.catalog_pick AS
SELECT uid,segment_id AS media_id,alias,added_at FROM v2.segment_pick
UNION ALL
SELECT uid,media_id,alias,added_at FROM v2.upload_pick;

CREATE TABLE v2.recent_meme_video (
    uid text NOT NULL, video_id varchar(11) NOT NULL, title varchar(160) NOT NULL,
    duration_ms integer, start_ms integer NOT NULL,
    seq bigserial NOT NULL, PRIMARY KEY(uid,video_id)
);
CREATE INDEX recent_meme_video_player ON v2.recent_meme_video(uid,seq DESC);
