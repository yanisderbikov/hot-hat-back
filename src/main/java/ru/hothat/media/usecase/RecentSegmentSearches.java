package ru.hothat.media.usecase;

import java.util.List;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;
import org.springframework.transaction.annotation.Transactional;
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

    @Schema(description="Ролик из истории интернет-поиска")
    public record RecentMemeVideo(
            @Schema(description="Идентификатор видео") @NotBlank @Pattern(regexp="[A-Za-z0-9_-]{11}") String id,
            @Schema(description="Название видео") @NotBlank @Size(max=160) String title,
            @Schema(description="Длительность оригинала в миллисекундах") @Min(1) Integer durationMs,
            @Schema(description="Начало фрагмента в миллисекундах") @Min(0) @Max(7200000) int startMs) {}

    public List<RecentMemeVideo> videos(String uid) {
        return db.query("""
            select video_id,title,duration_ms,start_ms from v2.recent_meme_video
            where uid=? order by seq desc limit 12
            """,(rs,i)->new RecentMemeVideo(rs.getString(1),rs.getString(2),
                rs.getObject(3,Integer.class),rs.getInt(4)),uid);
    }

    @Transactional
    public List<String> remember(String uid, String term, List<RecentMemeVideo> videos) {
        db.queryForObject("select pg_advisory_xact_lock(hashtext(?))",Object.class,"searches:"+uid);
        String text = term.replaceAll("(?U)[\\s\\p{Cc}]+", " ").strip();
        if (text.isEmpty()) {
            db.update("DELETE FROM v2.recent_segment_search WHERE uid = ?", uid);
            db.update("DELETE FROM v2.recent_meme_video WHERE uid = ?", uid);
            return List.of();
        }
        if (videos!=null && !videos.isEmpty()) {
            for (int i=videos.size()-1;i>=0;i--) {
                RecentMemeVideo v=videos.get(i);
                db.update("""
                    insert into v2.recent_meme_video as prev(uid,video_id,title,duration_ms,start_ms)
                    values(?,?,?,?,?) on conflict(uid,video_id) do update set seq=default,title=excluded.title,
                    duration_ms=coalesce(excluded.duration_ms,prev.duration_ms),start_ms=excluded.start_ms
                    """,uid,v.id(),v.title(),v.durationMs(),v.startMs());
            }
            db.update("""
                delete from v2.recent_meme_video where uid=? and seq in
                (select seq from v2.recent_meme_video where uid=? order by seq desc offset 12)
                """,uid,uid);
        }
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
