-- Match the built-in poster card to any identical upload. When the bundled MP4 changes,
-- update its digest here alongside the asset. Never replace the hash of an actual S3 copy.
ALTER VIEW v2.meme_catalog RENAME TO published_meme_files;
CREATE VIEW v2.meme_catalog AS
WITH checked AS (
    SELECT id,title,video_id,start_ms,duration_ms,created_at,storage_key,poster_key,stamp,
           owner_uid,nickname,language,
           CASE WHEN storage_key IS NULL AND id='builtin-bmw-drugoy-ne-znayu'
                THEN '239f1779304d9391f453413ccb507dee408d29002d92f494d4b1c1727507a128'
                ELSE digest END AS digest
    FROM v2.published_meme_files
)
SELECT c.*,coalesce('sha:' || digest,'id:' || id) AS content_key FROM checked c;
