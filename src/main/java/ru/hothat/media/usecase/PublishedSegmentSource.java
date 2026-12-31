package ru.hothat.media.usecase;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.hothat.common.storage.ObjectStore;

/** A published selection can still be played when the external provider is unavailable. */
@Component
@RequiredArgsConstructor
@Slf4j
class PublishedSegmentSource {
    private final JdbcTemplate db;
    private final ObjectStore store;

    byte[] available(String video, long startMs) {
        if (!store.configured()) return null;
        try {
            // Never substitute a short saved selection for the full ten-second preview.
            // Short files are complete only when the known source itself ends there.
            Published match = db.query("""
                    select id,title,source_ms from v2.video_segment
                    where not exists(select 1 from v2.withdrawn_catalog_media w where w.id=video_segment.id) and video_id=? and start_ms=? and
                      (duration_ms=10000 or source_ms=start_ms+duration_ms)
                    order by duration_ms desc limit 1
                    """,rs -> {
                if (!rs.next()) return null;
                String key = "segments/" + rs.getString(1) + ".mp4";
                String title = rs.getString(2);
                Integer length = rs.getObject(3,Integer.class);
                Long ms = length == null ? null : length.longValue();
                return new Published(key,title,ms);
            },video,startMs);
            return match == null ? null : bytes(match,video);
        } catch (RuntimeException error) {
            log.warn("Saved MP4 unavailable, using original source for {}",video);
            return null;
        }
    }

    private record Published(String key,String title,Long sourceMs) {}

    private byte[] bytes(Published match,String video) {
        byte[] file = store.get(match.key());
        if (file == null || file.length < 2048 || file.length > 24*1024*1024 ||
                file[4]!='f' || file[5]!='t' || file[6]!='y' || file[7]!='p') return null;
        SegmentShotHistory.remember(video,match.title(),match.sourceMs());
        return file;
    }
}
