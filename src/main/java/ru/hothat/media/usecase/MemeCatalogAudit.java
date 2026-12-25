package ru.hothat.media.usecase;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.hothat.common.storage.ObjectStore;

@Component
@RequiredArgsConstructor
@Slf4j
public class MemeCatalogAudit {
    private final JdbcTemplate db;
    private final ObjectStore store;
    private final AtomicBoolean running = new AtomicBoolean();

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay=120000, fixedDelay=300000)
    public void refresh() {
        if (!store.configured() || !running.compareAndSet(false,true)) return;
        Thread worker = new Thread(() -> {
            try { index(); }
            catch (RuntimeException ex) { log.warn("MEME_CATALOG_AUDIT unavailable {}",ex.getClass().getSimpleName()); }
            finally { running.set(false); }
        }, "meme-catalog-audit");
        worker.setDaemon(true);
        worker.start();
    }

    // At most one published clip in memory. No drafts, recordings, source videos or account data.
    void index() {
        record Asset(String key,String stamp) {}
        var pending = db.query("""
            select storage_key,stamp from v2.meme_catalog where digest is null and storage_key is not null
            order by created_at limit 1000
            """,(rs,i)->new Asset(rs.getString(1),rs.getString(2)));
        int indexed=0;
        for (Asset asset:pending) {
            try {
                long size=store.contentLength(asset.key()).orElse(0L);
                if (size<=0 || size>24L*1024*1024) continue;
                byte[] bytes=store.get(asset.key());
                if (bytes.length!=size) continue;
                String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                db.update("""
                    insert into v2.meme_digest(storage_key,stamp,digest) values(?,?,?)
                    on conflict(storage_key) do update set stamp=excluded.stamp,digest=excluded.digest
                    """,asset.key(),asset.stamp(),digest);
                indexed++;
            } catch (Exception ex) { log.warn("MEME_CATALOG_AUDIT deferred {}",ex.getClass().getSimpleName()); }
        }
        var counts=db.queryForMap("""
            select count(*) as published, count(digest) as checked, count(*)-count(distinct content_key) as duplicates,
                   count(distinct content_key) as visible, count(video_id) as cuts, count(storage_key)-count(video_id) as uploads
            from v2.meme_catalog
            """);
        log.info("MEME_CATALOG_AUDIT indexed={} counts={}",indexed,counts);
    }
}
