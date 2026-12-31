package ru.hothat.media.usecase;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.ApiException;
import ru.hothat.media.spi.MemeLibraryPort.PlayableMeme;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Slf4j
public class SegmentLibrary {
    private final JdbcTemplate db;
    private final ObjectStore store;
    private final PrepareYoutubeMemeClipUseCase youtube;
    private final TransactionTemplate tx;
    private final Semaphore encoder = new Semaphore(1);
    private final java.util.concurrent.ConcurrentHashMap<String,java.util.concurrent.CompletableFuture<String>>
            saves = new java.util.concurrent.ConcurrentHashMap<>();
    public record Card(String id, String title, String videoId, int startMs, int durationMs, boolean picked,
            String url, String thumbnail, String ownerName, boolean mine, String language) {}

    @EventListener(ApplicationReadyEvent.class)
    public void verify() {
        log.info("Segment library ready: storage={}, registered admin delegates={}", store.configured(),
            db.queryForObject("""
                select count(*) from v2.account_role d join v2.account_role a using(player_id)
                join v2.user_account u using(player_id)
                where d.role='DELEGATE' and a.role='ADMIN' and u.kind='member'
                """, Integer.class));
    }

    String url(String id) {
        return store.presignGet("segments/" + id + ".mp4", Duration.ofHours(2),
                "video/mp4", "inline", "private, max-age=3600");
    }

    public Optional<PlayableMeme> playable(String id) {
        return db.query("select title,duration_ms from v2.meme_catalog where video_id is not null and id=?",
            (rs,i) -> new PlayableMeme(id,rs.getString(1),rs.getInt(2),url(id),null,null,null),id)
            .stream().findFirst();
    }

    private String signed(String key) {
        return key == null ? null : store.presignGet(key,Duration.ofHours(2),null,null,"private, max-age=3600");
    }

    public List<Card> list(String uid, boolean mine, String q, int offset) {
        return list(uid,mine,q,offset,"all");
    }

    public List<Card> list(String uid, boolean mine, String q, int offset, String division) {
        return db.query("""
            select * from (
                select distinct on (c.content_key) c.*, p.uid is not null as picked,
                       coalesce(p.alias,c.title) as display_title,p.added_at
                from v2.meme_catalog c left join v2.catalog_pick p on p.media_id=c.id and p.uid=?
                where (not ? or p.uid is not null) and (?='all' or c.language=? or c.language is null)
                order by c.content_key,(p.uid is not null) desc,p.added_at desc,
                         (c.video_id is not null) desc,c.created_at desc,c.id
            ) d where strpos(lower(concat_ws(' ',title,display_title,nickname,video_id)),lower(?))>0
            order by case when ? then added_at end desc,created_at desc,id limit 24 offset ?
            """,(rs,i) -> {
                String key=rs.getString("storage_key"), video=rs.getString("video_id");
                String base="/assets/memes/bmw-drugoy-ne-znayu";
                return new Card(rs.getString("id"),rs.getString("display_title"),video,rs.getInt("start_ms"),
                    rs.getInt("duration_ms"),rs.getBoolean("picked"),
                    key==null ? base+".mp4" : video==null ? signed(key) : url(rs.getString("id")),
                    key==null ? base+".webp" : signed(rs.getString("poster_key")),
                    rs.getString("nickname"),uid.equals(rs.getString("owner_uid")),rs.getString("language"));
            },uid,mine,division,division,q.strip(),mine,offset);
    }

    public boolean withdrawn(String id) {
        return Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from v2.withdrawn_catalog_media where id=?)",Boolean.class,id));
    }

    // The catalogue groups byte-identical uploads. Withdraw the whole displayed item
    // atomically so another alias cannot immediately replace it on the next page.
    public void withdraw(ru.hothat.config.HotHatUser user,String id) {
        if (user==null || !user.owner()) throw ApiException.of("OWNER_ONLY",403);
        tx.executeWithoutResult(status -> {
            var ids = db.queryForList("""
                select c.id from v2.meme_catalog c join v2.meme_catalog target using(content_key)
                where target.id=? order by c.id
                """,String.class,id);
            if (ids.isEmpty() && !withdrawn(id)) throw ApiException.of("SEGMENT_NOT_FOUND",404);
            for (String key : ids) {
                db.update("insert into v2.withdrawn_catalog_media(id,withdrawn_by) values(?,?) on conflict do nothing",key,user.uid());
                db.update("delete from v2.upload_pick where media_id=?",key);
                db.update("delete from v2.segment_pick where segment_id=?",key);
                db.update("update v2.meme set status='withdrawn',withdrawn_at=now(),version=version+1 where slug=? and status='active'",key);
            }
        });
    }

    public void pick(String uid,String id,String title,boolean enabled) {
        tx.executeWithoutResult(status -> {
            db.queryForObject("select pg_advisory_xact_lock(hashtext(?))",Object.class,"picks:"+uid);
            // Remove duplicate references too, otherwise un-starring reveals another starred copy.
            for (String table : List.of("segment_pick","upload_pick")) {
                String column=table.equals("segment_pick") ? "segment_id" : "media_id";
                db.update("""
                    delete from v2.%s where uid=? and %s in (
                        select c.id from v2.meme_catalog c join v2.meme_catalog target using(content_key)
                        where target.id=? and (not ? or c.id<>?))
                    """.formatted(table,column),uid,id,enabled,id);
            }
            if (!enabled) return;
            int count = id.startsWith("meme-cut-") ? db.update("""
                insert into v2.segment_pick(uid,segment_id,alias)
                select ?,id,coalesce(nullif(?,''),title) from v2.meme_catalog where video_id is not null and id=?
                on conflict(uid,segment_id) do update set alias=excluded.alias
                """,uid,title.strip(),id) : db.update("""
                insert into v2.upload_pick(uid,media_id,alias)
                select ?,id,coalesce(nullif(?,''),title) from v2.meme_catalog where id=? and video_id is null
                on conflict(uid,media_id) do update set alias=excluded.alias
                """,uid,title.strip(),id);
            if (count==0) throw ApiException.of("SEGMENT_NOT_FOUND",404);
        });
    }

    public String save(String uid, String video, int start, int duration, String title) {
        PrepareYoutubeMemeClipUseCase.validate(video, start / 1000d);
        if (duration < 400 || duration > 10000 || title.isBlank()) throw ApiException.of("INVALID_SEGMENT",400);
        if (!store.configured()) throw ApiException.of("STORAGE_NOT_READY",503);
        String id = "meme-cut-" + video + "-" + start + "-" + duration;
        if (exists(id)) {
            pick(uid,id,title,true);
            return id;
        }
        var pending = new java.util.concurrent.CompletableFuture<String>();
        var first = saves.putIfAbsent(id,pending);
        if (first != null) {
            try {
                first.join();
            } catch (java.util.concurrent.CompletionException ex) {
                if (ex.getCause() instanceof RuntimeException cause) throw cause;
                throw ex;
            }
            pick(uid,id,title,true);
            return id;
        }
        try {
            if (!encoder.tryAcquire()) throw ApiException.of("YOUTUBE_IMPORT_BUSY",429);
            try {
                if (db.queryForObject("select count(*) from v2.video_segment where author=? and created_at>now()-interval '1 day'",
                        Integer.class,uid)>=48) throw ApiException.of("SEGMENT_DAILY_LIMIT",429);
                byte[] source = youtube.run(video,start/1000d);
                byte[] bytes = duration == 10000 ? source : cut(source,duration);
                tx.executeWithoutResult(status -> {
                    db.queryForObject("select pg_advisory_xact_lock(hashtext(?))",Object.class,"segment:"+id);
                    int created = db.update("""
                        insert into v2.video_segment(id,video_id,start_ms,duration_ms,title,author,source_ms)
                        values(?,?,?,?,?,?,?) on conflict do nothing
                        """,id,video,start,duration,title.strip(),uid,SegmentShotHistory.duration(video));
                    // Both rows roll back on storage failure.
                    pick(uid,id,title,true);
                    if (created == 1) store.put("segments/" + id + ".mp4",bytes,"video/mp4");
                });
            } finally { encoder.release(); }
            pending.complete(id);
            return id;
        } catch (RuntimeException | Error error) {
            pending.completeExceptionally(error);
            throw error;
        } finally {
            saves.remove(id,pending);
        }
    }

    private boolean exists(String id) {
        return Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from v2.video_segment where id=?)",Boolean.class,id));
    }

    // The provider prepares ten seconds. Never store the unused part of a selection.
    static byte[] cut(byte[] source, int ms) {
        Path input=null, output=null;
        Process process=null;
        try {
            input=Files.createTempFile("segment-in-", ".mp4");
            output=Files.createTempFile("segment-out-", ".mp4");
            Files.write(input,source);
            process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-y","-threads","1","-i",input.toString(),
                    "-map","0:v:0","-map","0:a:0?","-t",Double.toString(ms/1000d),
                    "-vf","scale=trunc(iw/2)*2:trunc(ih/2)*2,fps=25","-c:v","libx264","-threads","1",
                    "-pix_fmt","yuv420p","-preset","veryfast","-crf","24","-maxrate","1300k","-bufsize","1600k",
                    "-c:a","aac","-b:a","96k","-movflags","+faststart",output.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if(!process.waitFor(25,TimeUnit.SECONDS) || process.exitValue()!=0 || Files.size(output)<512)
                throw ApiException.of("SEGMENT_CUT_FAILED",422);
            return Files.readAllBytes(output);
        } catch(IOException ex) {
            throw ApiException.of("SEGMENT_CUT_FAILED",503);
        } catch(InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ApiException.of("YOUTUBE_IMPORT_INTERRUPTED",503);
        } finally {
            if(process!=null && process.isAlive()) process.destroyForcibly();
            for(Path path:new Path[]{input,output}) if(path!=null) {
                try { Files.deleteIfExists(path); } catch(IOException ex) { log.warn("Segment cleanup failed"); }
            }
        }
    }
}
