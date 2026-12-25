package ru.hothat.media.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.weapon.YoutubeMemeClip;
import ru.hothat.game.usecase.MatchEvents;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class SegmentShotHistory {
    private final JdbcTemplate db;
    private final SegmentLibrary library;
    private record Source(String title, Integer ms) {}
    // Optional metadata only. Never store service credentials, media links or player IDs here.
    private static final LinkedHashMap<String,Source> sources = new LinkedHashMap<>(32,.75f,true);

    public static synchronized void remember(String id, String title, Long ms) {
        if (id == null) return;
        Source old = sources.getOrDefault(id, new Source("YouTube · " + id, null));
        sources.put(id, new Source(title == null || title.isBlank() ? old.title() : title,
                ms == null || ms < 400 || ms > Integer.MAX_VALUE ? old.ms() : Integer.valueOf(ms.intValue())));
        if (sources.size() > 4096) sources.remove(sources.keySet().iterator().next());
    }

    private static synchronized Source source(String id) {
        return sources.getOrDefault(id, new Source("YouTube · " + id,null));
    }

    // Synchronous delivery from UseWeaponUseCase keeps the row in the shot transaction.
    @EventListener
    public void accepted(MatchEvents.SabotageApplied applied) {
        var e = applied.event();
        if (e == null || !"meme".equals(e.type()) || e.memeId() == null || e.attackerUid() == null) return;
        String nickname = Objects.toString(e.attackerName(),"");
        if (YoutubeMemeClip.parse(e.memeId()).isPresent()) {
            String[] parts = e.memeId().split(":");
            Source meta = source(parts[1]);
            db.update("""
                insert into v2.segment_shot(room_id,event_id,uid,nickname,video_id,start_ms,duration_ms,title,source_ms,fired_at_ms)
                values(?,?,?,?,?,?,?,?,?,?) on conflict(room_id,event_id) do nothing
                """,applied.roomId(),e.id(),e.attackerUid(),nickname,parts[1],Integer.parseInt(parts[2]),
                    Integer.parseInt(parts[3]),meta.title(),meta.ms(),e.createdAtMs());
        } else if (e.memeId().startsWith("meme-cut-")) {
            db.update("""
                insert into v2.segment_shot(room_id,event_id,uid,nickname,video_id,start_ms,duration_ms,title,source_ms,fired_at_ms)
                select ?,?,?,?,video_id,start_ms,duration_ms,title,source_ms,? from v2.video_segment where id=?
                on conflict(room_id,event_id) do nothing
                """,applied.roomId(),e.id(),e.attackerUid(),nickname,e.createdAtMs(),e.memeId());
        }
    }

    static Integer duration(String video) { return source(video).ms(); }

    public record Shot(String shotId, String videoId, String title, int startMs, int durationMs,
                       Integer sourceMs, long firedAtMs, String nickname, String savedId, boolean picked, String url) {}
    public record Page(List<Shot> items, boolean hasMore, boolean canSeeOthers) {}

    public Page list(HotHatUser user, boolean others, String q, long before) {
        if (others && !user.owner()) throw ApiException.of("FORBIDDEN",403);
        var rows = db.query("""
            select h.seq,h.video_id,coalesce(p.alias,s.title,h.title),h.start_ms,h.duration_ms,
                   coalesce(h.source_ms,s.source_ms),h.fired_at_ms,h.nickname,s.id,p.uid is not null
            from v2.segment_shot h
            left join v2.video_segment s using(video_id,start_ms,duration_ms)
            left join v2.segment_pick p on p.segment_id=s.id and p.uid=?
            where h.seq < ? and (h.uid = ?) = ? and
              strpos(lower(concat_ws(' ',h.title,s.title,p.alias,h.nickname,h.video_id)),lower(?)) > 0
            order by h.seq desc limit 25
            """,(rs,i) -> {
                String saved = rs.getString(9);
                return new Shot(rs.getString(1),rs.getString(2),rs.getString(3),rs.getInt(4),rs.getInt(5),
                    rs.getObject(6,Integer.class),rs.getLong(7),rs.getString(8),saved,rs.getBoolean(10),
                    saved == null ? null : library.url(saved));
            },user.uid(),before == 0 ? Long.MAX_VALUE : before,user.uid(),!others,q.strip());
        return new Page(rows.stream().limit(24).toList(),rows.size()>24,user.owner());
    }
}
