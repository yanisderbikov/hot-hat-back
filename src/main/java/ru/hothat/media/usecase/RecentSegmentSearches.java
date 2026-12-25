package ru.hothat.media.usecase;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RecentSegmentSearches {
    private final JdbcTemplate db;

    public List<String> list(String uid) {
        return db.queryForList("SELECT unnest(terms) FROM v2.recent_segment_search WHERE uid = ?", String.class, uid);
    }

    public List<String> remember(String uid, String term) {
        String text = term.replaceAll("(?U)[\\s\\p{Cc}]+", " ").strip();
        if (text.isEmpty()) {
            db.update("DELETE FROM v2.recent_segment_search WHERE uid = ?", uid);
            return List.of();
        }
        // The UPSERT serializes two tabs of the same account without locking other players.
        return db.queryForList("""
            WITH saved AS (
                INSERT INTO v2.recent_segment_search AS prev(uid, terms)
                VALUES (?, ARRAY[?]::text[])
                ON CONFLICT(uid) DO UPDATE SET terms = excluded.terms || ARRAY(
                    SELECT item FROM unnest(prev.terms) WITH ORDINALITY AS t(item, pos)
                    WHERE lower(item) <> lower(excluded.terms[1])
                    ORDER BY pos LIMIT 11
                )
                RETURNING terms
            )
            SELECT unnest(terms) FROM saved
            """, String.class, uid, text);
    }
}
