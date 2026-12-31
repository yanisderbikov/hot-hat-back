package ru.hothat.highlight;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;
import ru.hothat.room.usecase.RoomAccessGuard;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@RequiredArgsConstructor
public class GameHighlights {
    private static final Logger log = LoggerFactory.getLogger(GameHighlights.class);
    private static final Set<String> LIVE = Set.of("turnIntro","active","appeal","between");
    private final ru.hothat.profile.spi.MediaPermissions mediaPermissions;
    private final JdbcTemplate db;
    private final ObjectStore store;
    private final GetterRoom rooms;
    private final RoomAccessGuard guard;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r,"hot-hat-highlights"); t.setDaemon(true); return t; });
    // Bounded ceremony-only cache. Never persist a second copy in S3.
    private record Preview(long expires, CompletableFuture<byte[]> file) {}
    private final Map<String,Preview> previews = new ConcurrentHashMap<>();
    private final ExecutorService screening = Executors.newSingleThreadExecutor(r -> {Thread t=new Thread(r,"hot-hat-screening");t.setDaemon(true);return t;});
    private CompletableFuture<byte[]> preparePreview(String id,Path dir,Path video) {
        if(previews.size()>=4)previews.entrySet().stream().min(Comparator.comparingLong(e->e.getValue().expires()))
            .ifPresent(e->previews.remove(e.getKey(),e.getValue()));
        var job=CompletableFuture.supplyAsync(()->{
            try{return HighlightMontage.screening(dir,video);}
            catch(Exception e){log.warn("Screening copy unavailable for {}",id);return (byte[])null;}
        },screening);
        var entry=new Preview(System.currentTimeMillis()+300_000,job);
        previews.put(id,entry);
        job.whenComplete((data,error)->{if(data==null)previews.remove(id,entry);});
        return job;
    }
    @Scheduled(fixedDelay=60000)
    void expirePreviews(){previews.values().removeIf(p->p.expires()<System.currentTimeMillis());}
    private byte[] cached(String id){
        Preview p=previews.get(id);
        return p==null||p.expires()<System.currentTimeMillis()||p.file().isCompletedExceptionally()?null:p.file().getNow(null);
    }
    public byte[] preview(HotHatUser user,String id) {
        var game=authorized(user,id);
        byte[] data=cached(id);
        if(data==null||!Set.of("processing","ready").contains(str(game.get("status"))))throw bad("HIGHLIGHT_PREVIEW_UNAVAILABLE",404);
        return data;
    }
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Semaphore encoder = new Semaphore(1);
    private final Object lock = new Object();
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static String str(Object x) { return x == null ? "" : x.toString(); }
    private static double decimal(Object x){return x instanceof Number n?n.doubleValue():0;}
    private static long num(Object x) { return x instanceof Number n ? n.longValue() : 0; }
    private static ApiException bad(String code,int status) { return ApiException.of(code,status); }
    private void registered(HotHatUser u) { if (u==null||u.guest()) throw bad("HIGHLIGHT_PLAYER_ONLY",403); }
    private Map<String,Object> row(String id) {
        return db.queryForList("SELECT * FROM hh_highlight_game WHERE id=?",id).stream().findFirst().orElseThrow(()->bad("HIGHLIGHT_NOT_FOUND",404));
    }
    private boolean member(String id,String uid) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM hh_highlight_player WHERE game_id=? AND uid=? AND NOT bot)",Boolean.class,id,uid));
    }
    private Map<String,Object> authorized(HotHatUser u,String id) {
        if(u==null)throw bad("HIGHLIGHT_PLAYER_ONLY",403);
        Map<String,Object> g=row(id);
        if(u.guest()&&!Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM hh_highlight_player WHERE game_id=? AND uid=? AND consent AND NOT bot)",
                Boolean.class,id,u.uid())))throw bad("HIGHLIGHT_PLAYER_ONLY",403);
        if(!u.owner()&&!member(id,u.uid())) throw bad("HIGHLIGHT_PLAYER_ONLY",403); return g;
    }
    public Map<String,Object> session(HotHatUser user,String roomId,int game,Boolean consent,boolean capture,boolean viewerOnly) {
        capture=capture&&!viewerOnly;
        if(user==null)throw bad("HIGHLIGHT_PLAYER_ONLY",403);
        Room room=guard.requireRoom(roomId);
        if(user.guest() && (!("guest-solo".equals(room.getPracticeKind()) || "guest-quick".equals(room.getPracticeKind()))
                || (!viewerOnly && LIVE.contains(room.getPhase()) && !Boolean.TRUE.equals(consent)))) throw bad("HIGHLIGHT_PLAYER_ONLY",403);
        RoomPlayer player=guard.requireMember(user,roomId);
        if(Boolean.TRUE.equals(player.getIsTestBot()) || room.getGameNumber()==null || room.getGameNumber()!=game) throw bad("HIGHLIGHT_WRONG_GAME",409);
        if(!room.allowsHighlights(game)) return Map.of("status","disabled","capture",false);
        if(!store.configured()) throw bad("HIGHLIGHT_STORAGE_UNAVAILABLE",503);
        synchronized(lock) {
            List<Map<String,Object>> found=db.queryForList("SELECT * FROM hh_highlight_game WHERE room_id=? AND game_number=?",roomId,game);
            if(found.isEmpty()) {
                // A viewer waits for a recorder. Phones can volunteer after desktop discovery.
                if(!capture)return Map.of("status","no_recorder","capture",false);
                if(!LIVE.contains(room.getPhase())) throw bad("HIGHLIGHT_GAME_NOT_ACTIVE",409);
                db.update("INSERT INTO hh_highlight_game(id,room_id,game_number,room_name,host_uid,test_room,city_id,broadcast_mode,broadcast_ranked) VALUES(?,?,?,?,?,?,(SELECT city_id FROM v2.broadcast_city WHERE uid=?),?,?) ON CONFLICT(room_id,game_number) DO NOTHING",
                        uuid(),roomId,game,str(room.getName()),str(room.getCreatedBy()),Boolean.TRUE.equals(room.getIsTestRoom()),str(room.getCreatedBy()),str(room.getGameMode()),Boolean.TRUE.equals(room.getRanked()));
                found=db.queryForList("SELECT * FROM hh_highlight_game WHERE room_id=? AND game_number=?",roomId,game);
                for(RoomPlayer p:rooms.getPlayers(roomId)) addPlayer(str(found.get(0).get("id")),p);
            }
            Map<String,Object> g=found.get(0); String id=str(g.get("id"));
            addPlayer(id,player);
            boolean live=LIVE.contains(room.getPhase());
            if(user.guest() && (!live || !Boolean.TRUE.equals(consent)))authorized(user,id);
            if(!viewerOnly && user.owner() && Boolean.TRUE.equals(room.getIsTestRoom()) && live) {

                if(capture)db.update("UPDATE hh_highlight_player SET auto_test_profile=true WHERE game_id=? AND uid=? AND NOT auto_test_profile",id,user.uid());
            }
            if (live && !user.guest() && Boolean.TRUE.equals(consent) && !mediaPermissions.acceptedMedia(user.uid())) {
                consent = false;
            }
            if(consent!=null && LIVE.contains(room.getPhase())) db.update("UPDATE hh_highlight_player SET consent=? WHERE game_id=? AND uid=?",consent,id,user.uid());
            // A phone can participate without touching a desktop's lease, even
            // when both devices are signed into the same account.
            if(!viewerOnly && "capture".equals(g.get("status"))) {
                if(!live) {
                    db.update("UPDATE hh_highlight_game SET ready_after=COALESCE(ready_after,now()+interval '10 seconds') WHERE id=?",id);
                } else {
                    db.update("UPDATE hh_highlight_game SET last_seen=now() WHERE id=? AND status='capture'",id);
                    if(!capture) db.update("UPDATE hh_highlight_game SET lease_until=now(),recorder_uid=NULL WHERE id=? AND recorder_uid=?",id,user.uid());
                    if(capture) db.update("""
                        UPDATE hh_highlight_game SET recorder_uid=?,lease_until=now()+interval '18 seconds'
                        WHERE id=? AND status='capture' AND ready_after IS NULL
                        AND (recorder_uid=? OR lease_until IS NULL OR lease_until<now())
                        """,user.uid(),id,user.uid());
                }
            }
            g=row(id);
            boolean recorder=capture&&"capture".equals(g.get("status"))&&user.uid().equals(g.get("recorder_uid"))&&g.get("ready_after")==null;
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("id",id); result.put("status",g.get("status")); result.put("capture",recorder);
            result.put("now",System.currentTimeMillis());
            result.put("myConsent",Boolean.TRUE.equals(db.queryForObject("SELECT consent FROM hh_highlight_player WHERE game_id=? AND uid=?",Boolean.class,id,user.uid())));
            result.put("consented",db.queryForList("SELECT uid FROM hh_highlight_player WHERE game_id=? AND consent AND NOT bot",String.class,id));
            result.put("marks",db.queryForList("SELECT uid,at_ms FROM hh_highlight_mark WHERE game_id=? AND at_ms>? ORDER BY at_ms",id,System.currentTimeMillis()-45000));
            return result;
        }
    }
    private void addPlayer(String id,RoomPlayer p) {
        db.update("INSERT INTO hh_highlight_player(game_id,uid,name,team_id,bot) VALUES(?,?,?,?,?) ON CONFLICT(game_id,uid) DO NOTHING",
            id,p.getUid(),str(p.getName()),p.getTeamId(),Boolean.TRUE.equals(p.getIsTestBot()));
    }
    public void mark(HotHatUser u,String id) {
        Map<String,Object> g=authorized(u,id);
        if(!member(id,u.uid())||!"capture".equals(g.get("status"))) throw bad("HIGHLIGHT_GAME_NOT_ACTIVE",409);
        guard.requireMember(u,str(g.get("room_id")));
        long now=System.currentTimeMillis();
        db.update("INSERT INTO hh_highlight_mark(game_id,uid,at_ms,bucket) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",id,u.uid(),now,now/3000);
    }
    public void finish(HotHatUser u,String id,boolean leaving) {
        finish(u,id,leaving,null,null);
    }

    private void storeFinale(String id,String uid,String awards,List<String> cameraUids) {
        if(awards==null||cameraUids==null||cameraUids.size()>10)return;
        byte[] bytes=HighlightFinale.jpeg(awards);
        if(bytes==null)return;
        // A revocation can race the desktop's last heartbeat. Fail closed.
        var allowed=db.queryForList("SELECT uid FROM hh_highlight_player WHERE game_id=? AND consent AND NOT bot",String.class,id);
        if(!allowed.containsAll(cameraUids))return;
        String key="highlights/"+id+"/tmp/"+uuid()+".jpg";
        store.put(key,bytes,"image/jpeg");
        try {
            int stored=db.update("""
                INSERT INTO hh_highlight_segment(game_id,segment_id,start_ms,duration_ms,score,object_key)
                SELECT id,?,0,?,0,? FROM hh_highlight_game WHERE id=? AND status='capture' AND recorder_uid=?
                ON CONFLICT(game_id,segment_id) DO NOTHING
                """,HighlightFinale.SEGMENT,HighlightFinale.MS,key,id,uid);
            if(stored==0)safeDelete(key);
        }catch(RuntimeException failure){safeDelete(key);throw failure;}
    }

    public void finish(HotHatUser u,String id,boolean leaving,String awards,List<String> cameraUids) {
        Map<String,Object> g=authorized(u,id);
        if(!member(id,u.uid())) throw bad("HIGHLIGHT_PLAYER_ONLY",403);
        Optional<Room> r=rooms.getById(str(g.get("room_id")));
        boolean ended=r.isEmpty()||!LIVE.contains(r.get().getPhase())|| !Objects.equals(r.get().getGameNumber(),((Number)g.get("game_number")).intValue());
        if(ended || leaving && Boolean.TRUE.equals(g.get("test_room")) && u.owner() && u.uid().equals(g.get("recorder_uid"))) {
            // Capture the actual scoreboard before the room is reset, including unrated games.
            if (r.isPresent() && "finished".equals(r.get().getPhase()) && r.get().getTechnicalTermination()==null
                    && Objects.equals(r.get().getGameNumber(),((Number)g.get("game_number")).intValue())) {
                db.update("""
                    WITH standings AS (
                        SELECT t.team_id,t.name,t.score,rank() OVER (ORDER BY t.score DESC)::int AS place
                        FROM room_team t JOIN room r ON r.id=t.room_id
                        WHERE r.id=? AND r.game_number=? AND r.phase='finished' AND r.technical_termination IS NULL
                          AND EXISTS (SELECT FROM hh_highlight_player x WHERE x.game_id=? AND x.team_id=t.team_id)
                    )
                    UPDATE hh_highlight_player p SET final_place=s.place,final_score=s.score,final_team_name=s.name
                      FROM standings s WHERE p.team_id=s.team_id AND p.game_id=? AND p.final_place IS NULL
                    """,g.get("room_id"),g.get("game_number"),id,id);
            }
            db.update("UPDATE hh_highlight_game SET ready_after=COALESCE(ready_after,now()+interval '12 seconds') WHERE id=? AND status='capture'",id);
            // The elected recorder calls finish only after flushing its segments.
            // Other clients cannot prematurely close the upload window.
            if(u.uid().equals(g.get("recorder_uid"))) {
                if(!leaving && awards!=null && "capture".equals(g.get("status")) && r.isPresent()
                    && "finished".equals(r.get().getPhase()) && Objects.equals(r.get().getGameNumber(),((Number)g.get("game_number")).intValue())){
                    try{storeFinale(id,u.uid(),awards,cameraUids);}
                    catch(Exception e){log.warn("Optional award still unavailable for {}",id);}
                }
                db.update("UPDATE hh_highlight_game SET ready_after=now() WHERE id=? AND status='capture' AND recorder_uid=?",id,u.uid());
                tick();
            }
        } else if(leaving) {
            db.update("UPDATE hh_highlight_game SET lease_until=now() WHERE id=? AND recorder_uid=?",id,u.uid());
        }
    }
    private static final String SCORED = """
        SELECT s.*, (s.score + s.hook_score * 0.12 + COALESCE((SELECT
            CASE WHEN count(DISTINCT m.uid)=0 THEN 0 ELSE 4 END FROM hh_highlight_mark m
        WHERE m.game_id=s.game_id AND m.at_ms BETWEEN s.start_ms+s.peak_ms-3500 AND s.start_ms+s.peak_ms+12000),0)) AS rank
        FROM hh_highlight_segment s WHERE s.game_id=? AND s.segment_id<>'awards' ORDER BY rank DESC, s.start_ms DESC
        """;
    public void segment(HotHatUser u,String id,String sid,long start,int duration,double score,byte[] bytes) {segment(u,id,sid,start,duration,score,bytes,false);}
    public void segment(HotHatUser u,String id,String sid,long start,int duration,double score,byte[] bytes,boolean branded){segment(u,id,sid,start,duration,score,bytes,branded,0,"");}
    public void segment(HotHatUser u,String id,String sid,long start,int duration,double score,byte[] bytes,boolean branded,double hookScore,String focusTrack) {segment(u,id,sid,start,duration,score,bytes,branded,hookScore,focusTrack,0);}
    public void segment(HotHatUser u,String id,String sid,long start,int duration,double score,byte[] bytes,boolean branded,double hookScore,String focusTrack,int peakMs) {
        segment(u,id,sid,start,duration,score,bytes,branded,hookScore,focusTrack,peakMs,"");
    }
    public void segment(HotHatUser u,String id,String sid,long start,int duration,double score,byte[] bytes,boolean branded,double hookScore,String focusTrack,int peakMs,String story) {
        authorized(u,id);
        boolean scene=story!=null&&story.matches("scene:(?:sab_|test-sab-)[a-f0-9]{8,40}");
        if(!sid.matches("[0-9a-fA-F-]{36}")||duration<500||duration>(scene?12500:7000)||!Double.isFinite(score)||bytes.length<100||bytes.length>(scene?8_000_000:4_000_000))
            throw bad("HIGHLIGHT_INVALID_SEGMENT",400);
        boolean webm=bytes[0]==0x1a && bytes[1]==0x45 && (bytes[2]&255)==0xdf && (bytes[3]&255)==0xa3;
        boolean mp4=bytes[4]=='f' && bytes[5]=='t' && bytes[6]=='y' && bytes[7]=='p';
        if(!webm&&!mp4)throw bad("HIGHLIGHT_INVALID_SEGMENT",400);
        synchronized(lock) {
            Map<String,Object> g=row(id);
            long now=System.currentTimeMillis();
            if(!"capture".equals(g.get("status"))||!u.uid().equals(g.get("recorder_uid"))||!member(id,u.uid())
                || start<now-90000||start>now+5000) throw bad("HIGHLIGHT_CAPTURE_LEASE",409);
            if(!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM hh_highlight_game WHERE id=? AND lease_until>now()-interval '5 seconds')",Boolean.class,id))) throw bad("HIGHLIGHT_CAPTURE_LEASE",409);
            if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM hh_highlight_segment WHERE game_id=? AND segment_id=?)",Boolean.class,id,sid))) return;
            // Reject low-ranked candidates before putting bytes into S3. Keep a little
            // chronological spread; client also buffers recent pieces for late votes.
            double base=Math.max(0,Math.min(score,100));
            double hook=Double.isFinite(hookScore)?Math.max(0,Math.min(100,hookScore)):0;
            String focus=HighlightEdit.sanitize(focusTrack,duration);
            int peak=Math.max(0,Math.min(duration,peakMs));
            if(scene&&!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM hh_highlight_game g JOIN neuro_game_order o
                    ON o.room_id=g.room_id AND o.game_number=g.game_number
                    JOIN hh_highlight_player p ON p.game_id=g.id AND p.uid=o.target_uid AND p.consent
                    WHERE g.id=? AND o.applied_event_id=? AND o.applied_at IS NOT NULL
                      AND abs(extract(epoch from o.applied_at)*1000+4200-?)<4500)
                """,Boolean.class,id,story.substring(6),start)))throw bad("HIGHLIGHT_INVALID_SEGMENT",400);
            String features=HighlightStory.clean(story,duration,"");
            boolean action=!features.isBlank()&&Integer.parseInt(features.split(":")[0])>=4;
            // Inspect the actual audio while the match is still running, so
            // finalization only downloads the selected footage. The per-player
            // score remains primary; public SFX alone cannot claim to be laughter.
            double audioScore=0;
            Path probeDir=null;
            try{
                probeDir=Files.createTempDirectory("hh-audio-check-");
                Path input=probeDir.resolve(mp4?"capture.mp4":"capture.webm");
                Files.write(input,bytes);
                var evidence=HighlightAudioEvidence.inspect(input);
                audioScore=evidence.score();
                double original=base;
                features=HighlightStory.clean(features,duration,evidence.cells());
                if(!evidence.cells().isEmpty()){
                    base=Math.max(action?base*.83:0,Math.min(100,evidence.combine(base)*.65+base*.35));
                    hook=Math.min(base,hook*.78+audioScore*.22);
                }
                if(original<22&&audioScore>30)peak=Math.max(0,Math.min(duration,evidence.peakMs()));
            }catch(Exception e){log.warn("Highlight audio verification unavailable");}
            finally{if(probeDir!=null){try(var paths=Files.walk(probeDir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}catch(Exception ignored){}}}
            String key="highlights/"+id+"/parts/"+sid+(branded&&mp4?".branded.mp4":"");
            if(scene)features=story;
            List<Map<String,Object>> ranked=db.queryForList(SCORED,id);
            if(ranked.size()>=16){
                var candidate=Map.<String,Object>of("start_ms",start,"duration_ms",duration,"rank",base+hook*.12,"score",base,"hook_score",hook,"story",features);
                var pool=new ArrayList<>(ranked);pool.add(candidate);
                if(!HighlightStory.retain(pool).contains(candidate))return;
            }
            store.put(key,bytes,webm?"video/webm":"video/mp4");
            try {db.update("INSERT INTO hh_highlight_segment(game_id,segment_id,start_ms,duration_ms,score,object_key,hook_score,focus_track,peak_ms,audio_score,story) VALUES(?,?,?,?,?,?,?,?,?,?,?)",id,sid,start,duration,base,key,hook,focus,peak,audioScore,features);}
            catch(RuntimeException e){safeDelete(key);throw e;}
            ranked=db.queryForList(SCORED,id);
            var keep=HighlightStory.retain(ranked);
            for(Map<String,Object> excess:ranked)if(!keep.contains(excess)){
                db.update("DELETE FROM hh_highlight_segment WHERE game_id=? AND segment_id=?",id,excess.get("segment_id"));safeDelete(str(excess.get("object_key")));
            }
        }
    }
    private void safeDelete(String key){try{store.delete(key);}catch(Exception e){log.warn("Highlight temporary object cleanup failed: {}",key);}}
    @Scheduled(fixedDelay=2000)
    public void tick() {
        if(!store.configured()||!busy.compareAndSet(false,true))return;
        worker.submit(()->{try{processOne();}catch(Exception e){log.warn("Highlight worker",e);}finally{busy.set(false);}});
    }
    private void processOne() throws Exception {
        if(!encoder.tryAcquire()) return;
        String id=null;Path dir=null;
        try {
            synchronized(lock) {
                for(Map<String,Object> stale:db.queryForList("SELECT s.game_id,s.segment_id,s.object_key FROM hh_highlight_segment s JOIN hh_highlight_game g ON g.id=s.game_id WHERE g.status IN ('failed','ready') LIMIT 20")) { safeDelete(str(stale.get("object_key"))); db.update("DELETE FROM hh_highlight_segment WHERE game_id=? AND segment_id=?",stale.get("game_id"),stale.get("segment_id")); }
                List<String> candidates=db.queryForList("""
                    SELECT id FROM hh_highlight_game WHERE
                    (status='capture' AND (ready_after<=now() OR last_seen<now()-interval '75 seconds'))
                    OR (status='processing' AND last_seen<now()-interval '15 minutes')
                    ORDER BY created_at LIMIT 1
                    """,String.class);
                if(candidates.isEmpty())return;
                id=candidates.get(0);
                int claimed=db.update("UPDATE hh_highlight_game SET status='processing',attempts=attempts+1,last_seen=now() WHERE id=? AND (status='capture' OR (status='processing' AND last_seen<now()-interval '15 minutes'))",id);
                if(claimed==0){id=null;return;}
            }
            List<Map<String,Object>> ranked=db.queryForList(SCORED,id);
            if(ranked.isEmpty()){db.update("UPDATE hh_highlight_game SET status='failed',failure='NO_FOOTAGE' WHERE id=?",id);return;}
            List<Map<String,Object>> marks=db.queryForList("SELECT uid,at_ms FROM hh_highlight_mark WHERE game_id=? ORDER BY at_ms",id);

            var photos=db.queryForList("SELECT object_key FROM hh_highlight_segment WHERE game_id=? AND segment_id=?",String.class,id,HighlightFinale.SEGMENT);
            var ranking=db.queryForList("""
                SELECT DISTINCT s.place,s.team_id,s.team_name,s.score FROM hh_match_seat s
                JOIN hh_highlight_game g ON g.room_id=s.room_id AND g.game_number=s.game_number
                WHERE g.id=? ORDER BY s.place,s.team_id LIMIT 5
                """,id);
            dir=Files.createTempDirectory("hh-highlight-");
            final Path work=dir;
            // Rank only acknowledged, played scenes in this game. Never import
            // a private order, a failed shot, or a non-consenting target.
            var scenes=db.queryForList("""
                SELECT DISTINCT ON (o.id) s.*, CAST(EXTRACT(EPOCH FROM o.played_at)*1000 AS bigint) AS end_ms
                  FROM hh_highlight_game g JOIN neuro_game_order o
                    ON o.room_id=g.room_id AND o.game_number=g.game_number
                  JOIN hh_highlight_segment s ON s.game_id=g.id AND s.story='scene:'||o.applied_event_id
                  JOIN hh_highlight_player p ON p.game_id=g.id AND p.uid=o.target_uid AND p.consent
                 WHERE g.id=? AND o.state='ready' AND o.applied_at IS NOT NULL AND o.played_at IS NOT NULL
                 ORDER BY o.id,s.duration_ms DESC
                """,id);
            var feature=HighlightStory.bestScene(scenes,ranked,marks);
            HighlightEdit.Source full=null;
            var footage=ranked.stream().filter(r->!str(r.get("story")).startsWith("scene:")).toList();
            if(feature!=null){
                String object=str(feature.get("object_key"));
                Path path=Files.write(dir.resolve(object.endsWith(".mp4")?"game.branded.mp4":"game.webm"),store.get(object));
                full=new HighlightEdit.Source(path,str(feature.get("focus_track")),0,0,0,0,HighlightStory.length(feature),true);
            }
            List<HighlightStory.Cut> chosen=footage.isEmpty()?List.of():HighlightStory.edit(footage,marks,HighlightEdit.TOTAL-(full==null?0:full.takeMs())
                -(photos.isEmpty()&&ranking.isEmpty()?0:HighlightFinale.MS));
            var pool=java.util.concurrent.Executors.newFixedThreadPool(3);
            List<java.util.concurrent.Future<HighlightEdit.Source>> pending=new ArrayList<>();
            int index=0;
            for(var cut:chosen){
                var row=cut.row();
                final int number=index++;
                pending.add(pool.submit(()->{
                    Path path=work.resolve("source-"+number+(str(row.get("object_key")).endsWith(".branded.mp4")?".branded.mp4":".webm"));
                    try{Files.write(path,store.get(str(row.get("object_key"))));
                        return new HighlightEdit.Source(path,str(row.get("focus_track")),decimal(row.get("hook_score")),decimal(row.get("score")),(int)HighlightSelection.n(row,"peak_ms"),cut.from(),cut.until()-cut.from());
                    }catch(Exception e){log.warn("Unavailable highlight source");return null;}
                }));
            }
            Path photo=null;
            if(!photos.isEmpty())try{
                photo=Files.write(work.resolve("awards.jpg"),store.get(photos.get(0)));
            }catch(Exception e){log.warn("No award still available for {}",id);}
            if(photo==null&&!ranking.isEmpty())try{
                photo=Files.write(work.resolve("results.jpg"),HighlightFinale.board(ranking));
            }catch(Exception e){log.warn("Could not render standings {}",id,e);}
            List<HighlightEdit.Source> files=new ArrayList<>();
            try{for(var job:pending){try{var source=job.get(12,java.util.concurrent.TimeUnit.SECONDS);if(source!=null)files.add(source);}catch(Exception e){job.cancel(true);}}}
            finally{pool.shutdownNow();}
            if(files.isEmpty()&&full==null)throw new java.io.IOException("No usable gameplay");
            if(full!=null){
                int opening=(int)chosen.stream().takeWhile(HighlightStory.Cut::opening).count();
                files.add(Math.min(opening,files.size()),full);
                log.info("HIGHLIGHT_FULL_SCENE game={} playedCandidates={} durationMs={}",id,scenes.size(),full.takeMs());
            }
            HighlightEdit.Result edit;
            if(photo!=null)try {
                edit=HighlightMontage.createEdited(dir,files,photo);
            }catch(Exception e){
                log.warn("Retrying montage without optional final photo for {}",id);
                Files.deleteIfExists(dir.resolve("screening.mp4"));
                photo=null;
                edit=HighlightMontage.createEdited(dir,files);
            }else edit=HighlightMontage.createEdited(dir,files);
            String base="highlights/"+id+"/v45"+(photo==null?"/":"/podium/");
            // Overlap the temporary preview with upload. Publishing the
            // master and enabling all controls is independent of its success.
            var previewJob=preparePreview(id,dir,edit.video());
            try {
                Path movie=edit.video();String key=base+"clip.mp4";
                try{
                    movie=HighlightMontage.cover(dir,movie,((Number)row(id).get("game_number")).intValue(),false);
                    store.put(base+"cover.jpg",Files.readAllBytes(dir.resolve("cover.jpg")),"image/jpeg");
                    key=base+"feature.mp4";
                }catch(Exception e){log.warn("Highlight cover unavailable for {}",id,e);}
                byte[] bytes=Files.readAllBytes(movie);
                store.put(key,bytes,"video/mp4");
                db.update("UPDATE hh_highlight_game SET status='ready',output_key=?,output_bytes=?,focus_track=?,failure=NULL WHERE id=?",key,bytes.length,edit.focusTrack(),id);
            } finally {
                // The worker must finish using the temporary input before cleanup.
                previewJob.handle((data,error)->null).join();
            }
            photos.forEach(this::safeDelete);
            for(Map<String,Object> s:ranked)safeDelete(str(s.get("object_key")));
            db.update("DELETE FROM hh_highlight_segment WHERE game_id=?",id);
        } catch(Exception e) {
            if(id!=null) {
                previews.remove(id);log.warn("Highlight montage {} failed",id,e);
                db.update("UPDATE hh_highlight_game SET status=CASE WHEN attempts<2 THEN 'capture' ELSE 'failed' END,ready_after=now()+interval '15 seconds',failure='ENCODE_FAILED' WHERE id=?",id);
            }
        } finally {clean(dir);encoder.release();}
    }
    private static void clean(Path dir){if(dir==null)return;try(var walk=Files.walk(dir)){for(Path p:walk.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}catch(Exception ignored){}}
    @PreDestroy void shutdown(){worker.shutdownNow();screening.shutdownNow();previews.clear();}
    private Map<String,Object> dto(Map<String,Object> g,HotHatUser u,boolean urls) {
        String id=str(g.get("id"));
        var d=summary(g);
        var players=participants(List.of(id)).getOrDefault(id,List.of());
        d.put("participants",players);
        int number=((Number)g.get("game_number")).intValue();
        if(urls){
            d.put("screening",cached(id)!=null);
            d.put("preparingScreening",previews.containsKey(id)&&cached(id)==null);
        }
        d.put("savedCount",db.queryForObject("SELECT count(*) FROM hh_highlight_save WHERE game_id=?",Long.class,id));
        d.put("saved",u!=null&&!u.guest()&&Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM hh_highlight_save WHERE game_id=? AND uid=?)
                OR EXISTS(SELECT 1 FROM hh_highlight_player WHERE game_id=? AND uid=? AND NOT bot)
            """,Boolean.class,id,u.uid(),id,u.uid())));
        if(urls&&"ready".equals(g.get("status"))) {
            String key=str(g.get("output_key"));

            d.put("video",store.presignGet(key,Duration.ofHours(1),"video/mp4","inline","private, max-age=300"));
            d.put("download",store.presignGet(key,Duration.ofHours(1),"video/mp4",HighlightTitle.disposition(number,players,false),"private, max-age=300"));
        }
        return d;
    }
    private Map<String,Object> summary(Map<String,Object> g) {
        Map<String,Object> d=new LinkedHashMap<>();
        for(String key:List.of("id","room_id","room_name","game_number","test_room","city_id","broadcast_mode","broadcast_ranked","status","created_at","output_bytes","failure","view_count","host_name","host_avatar"))d.put(key,g.get(key));
        d.put("duration",duration(str(g.get("output_key"))));
        String cover=coverUrl(str(g.get("output_key")));
        if(!cover.isEmpty())d.put("cover",cover);
        return d;
    }
    private String coverUrl(String key){
        if(!key.endsWith("/feature.mp4"))return "";
        return store.presignGet(key.replace("/feature.mp4","/cover.jpg"),Duration.ofHours(1),"image/jpeg","inline","private,max-age=3600");
    }
    public String portraitTitle(HotHatUser user,String id){
        var g=authorized(user,id);
        return HighlightTitle.disposition(((Number)g.get("game_number")).intValue(),db.queryForList("SELECT name,bot FROM hh_highlight_player WHERE game_id=? ORDER BY bot,name",id),true);
    }
    public record HostAvatar(String type, byte[] data) {}

    public HostAvatar hostAvatar(String key) {
        if (!key.matches("[a-f0-9]{64}")) throw bad("PLAYER_NOT_FOUND",404);
        return db.query("SELECT media_type,bytes FROM v2.player_avatar WHERE sha256=decode(?,'hex') LIMIT 1",
                (rs,i) -> new HostAvatar(rs.getString(1),rs.getBytes(2)),key)
                .stream().findFirst().orElseThrow(() -> bad("PLAYER_NOT_FOUND",404));
    }

    public long recordView(HotHatUser user,String id) {
        var game=authorized(user,id);
        if (!"ready".equals(game.get("status")) && cached(id)==null) throw bad("HIGHLIGHT_NOT_READY",409);
        return countView(id,"user:"+user.uid());
    }

    public void sharedView(String token,UUID visitor) {
        countView(str(sharedRow(token).get("id")),"browser:"+visitor);
    }

    private long countView(String id,String viewer) {
        // The unique row arbitrates simultaneous previews in tabs and in the full player.
        var counted=db.queryForList("""
            WITH accepted AS (
                INSERT INTO hh_highlight_view(game_id,viewer) VALUES (?,?)
                ON CONFLICT (game_id,viewer) DO UPDATE SET seen_at=now()
                WHERE hh_highlight_view.seen_at<=now()-interval '30 minutes'
                RETURNING game_id
            )
            UPDATE hh_highlight_game g SET view_count=g.view_count+1
              FROM accepted a WHERE g.id=a.game_id RETURNING g.view_count
            """,Long.class,id,viewer);
        return counted.isEmpty()
                ? db.queryForObject("SELECT view_count FROM hh_highlight_game WHERE id=?",Long.class,id)
                : counted.get(0);
    }

    @Scheduled(fixedDelay=3_600_000,initialDelay=60_000)
    public void purgeOldViews() {
        db.update("DELETE FROM hh_highlight_view WHERE seen_at<now()-interval '1 day'");
    }

    public Map<String,Object> info(HotHatUser u,String id){return dto(authorized(u,id),u,true);}
    public List<Map<String,Object>> games(HotHatUser u,int offset) {
        return games(u,offset,null);
    }
    public List<Map<String,Object>> games(HotHatUser u,int offset,String partner) {
        registered(u);
        return db.queryForList("""
            WITH mine AS (
                SELECT room_id,game_number FROM hh_match_seat a WHERE uid=?
                  AND (CAST(? AS text) IS NULL OR EXISTS (
                      SELECT 1 FROM hh_match_seat b WHERE b.room_id=a.room_id AND b.game_number=a.game_number
                        AND b.team_id=a.team_id AND b.bot AND b.uid LIKE 'ai-gpt-live-%' AND b.nickname=?))
                ORDER BY finished_at DESC,room_id,game_number DESC LIMIT 40 OFFSET ?
            )
            SELECT s.*,s.uid=? AS me,
                (SELECT g.id FROM hh_highlight_game g WHERE g.room_id=s.room_id AND g.game_number=s.game_number
                   AND g.status='ready' AND EXISTS (SELECT 1 FROM hh_highlight_player p
                       WHERE p.game_id=g.id AND p.uid=? AND NOT p.bot) LIMIT 1) AS clip_id,
                (SELECT string_agg(o.preset, ', ' ORDER BY o.applied_at) FROM neuro_game_order o
                 WHERE o.room_id=s.room_id AND o.game_number=s.game_number AND o.target_uid=s.uid
                   AND o.applied_at IS NOT NULL) AS scenes,
                (SELECT string_agg(CAST(o.id AS text), ',' ORDER BY o.applied_at) FROM neuro_game_order o
                 WHERE o.room_id=s.room_id AND o.game_number=s.game_number AND o.target_uid=s.uid
                   AND o.applied_at IS NOT NULL AND ? IN (o.target_uid,o.requester_uid)) AS my_scenes
            FROM mine JOIN hh_match_seat s USING(room_id,game_number)
            ORDER BY finished_at DESC,room_id,game_number DESC,place,team_id,uid
            """,u.uid(),partner,partner,Math.max(0,offset),u.uid(),u.uid(),u.uid());
    }
    public List<Map<String,Object>> library(HotHatUser u,boolean archive,int offset) {
        registered(u); if(archive&&!u.owner())throw bad("OWNER_ONLY",403);
        // One page and one roster query, regardless of the number of clips on the page.
        var games=db.queryForList("""
            SELECT g.*,
                   COALESCE(NULLIF((SELECT h.name FROM hh_highlight_player h
                       WHERE h.game_id=g.id AND h.uid=g.host_uid),''),profile.nickname) AS host_name,
                   encode(avatar.sha256,'hex') AS host_avatar,
                   (SELECT count(*) FROM hh_highlight_save s WHERE s.game_id=g.id) AS saves,
                   EXISTS (SELECT FROM hh_highlight_player p WHERE p.game_id=g.id AND p.uid=? AND NOT p.bot) AS member,
                   EXISTS (SELECT FROM hh_highlight_save s WHERE s.game_id=g.id AND s.uid=?) AS mine
              FROM hh_highlight_game g
              LEFT JOIN v2.legacy_id_bridge bridge ON bridge.kind='player' AND bridge.legacy_id=g.host_uid
              LEFT JOIN v2.player_profile profile ON profile.player_id=bridge.v2_id
              LEFT JOIN v2.player_avatar avatar ON avatar.player_id=bridge.v2_id
             WHERE ? OR EXISTS (SELECT FROM hh_highlight_player p WHERE p.game_id=g.id AND p.uid=? AND NOT p.bot)
                     OR EXISTS (SELECT FROM hh_highlight_save s WHERE s.game_id=g.id AND s.uid=?)
             ORDER BY g.created_at DESC,g.id DESC LIMIT 30 OFFSET ?
            """,u.uid(),u.uid(),archive,u.uid(),u.uid(),Math.max(0,offset));
        if(games.isEmpty())return List.of();
        var rosters=participants(games.stream().map(g->str(g.get("id"))).toList());
        return games.stream().map(g->{
            var d=summary(g);
            d.put("participants",rosters.getOrDefault(str(g.get("id")),List.of()));
            boolean member=Boolean.TRUE.equals(g.get("member"));
            d.put("savedCount",g.get("saves"));
            d.put("saved",member||Boolean.TRUE.equals(g.get("mine")));
            if((member||u.owner())&&"ready".equals(g.get("status"))&&g.get("output_key")!=null)
                d.put("preview_url",store.presignGet(str(g.get("output_key")),Duration.ofHours(1),
                        "video/mp4","inline","private, max-age=300"));
            return d;
        }).toList();
    }
    private Map<String,List<Map<String,Object>>> participants(List<String> ids) {
        String params=String.join(",",Collections.nCopies(ids.size(),"?"));
        var rows=db.queryForList("""
            SELECT p.game_id,COALESCE(NULLIF(p.name,''),s.nickname,'') AS name,
                   COALESCE(s.team_id,p.team_id) AS team_id,p.bot,
                   COALESCE(s.place,p.final_place) AS place,COALESCE(s.score,p.final_score) AS score,
                   COALESCE(s.team_name,p.final_team_name) AS team_name
              FROM hh_highlight_player p JOIN hh_highlight_game g ON g.id=p.game_id
              LEFT JOIN hh_match_seat s ON s.room_id=g.room_id AND s.game_number=g.game_number AND s.uid=p.uid
             WHERE p.game_id IN (%s)
             ORDER BY p.game_id,p.bot,p.name,p.uid
            """.formatted(params),ids.toArray());
        Map<String,List<Map<String,Object>>> result=new HashMap<>();
        for(var row:rows) result.computeIfAbsent(str(row.remove("game_id")),k->new ArrayList<>()).add(row);
        return result;
    }
    public Map<String,Object> save(HotHatUser u,String id) {
        registered(u);
        Map<String,Object> g=authorized(u,id);
        if(!"ready".equals(g.get("status")))throw bad("HIGHLIGHT_NOT_READY",409);
        db.update("INSERT INTO hh_highlight_save(game_id,uid) VALUES(?,?) ON CONFLICT DO NOTHING",id,u.uid());
        return dto(g,u,true);
    }
    public Map<String,Object> share(HotHatUser u,String id) {
        Map<String,Object> g=authorized(u,id);
        if(!"ready".equals(g.get("status")))throw bad("HIGHLIGHT_NOT_READY",409);
        db.update("UPDATE hh_highlight_game SET share_token=COALESCE(share_token,?) WHERE id=?",java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new java.security.SecureRandom().generateSeed(18)),id);
        return Map.of("token",str(row(id).get("share_token")));
    }
    private static int duration(String key){
        return key==null||key.isBlank()||key.contains("/v45/")?HighlightMontage.LENGTH:30;
    }
    private Map<String,Object> sharedRow(String token) {
        if(!token.matches("(?:[0-9a-f-]{72}|[A-Za-z0-9_-]{24})"))throw bad("HIGHLIGHT_NOT_FOUND",404);
        Map<String,Object> g=db.queryForList("SELECT * FROM hh_highlight_game WHERE share_token=? AND status='ready'",token).stream().findFirst().orElseThrow(()->bad("HIGHLIGHT_NOT_FOUND",404));
        return g;
    }
    public org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody sharedMovie(String token){
        String key=str(sharedRow(token).get("output_key"));
        return output->store.copyTo(key,output);
    }
    public Map<String,Object> publicClip(String token) {
        Map<String,Object> g=sharedRow(token);
        // Public responses deliberately omit room, roster, user IDs and saved counts.
        String key=str(g.get("output_key"));
        int number=((Number)g.get("game_number")).intValue();
        return Map.of("duration",duration(key),"game_number",number,"cover",coverUrl(key),"video",store.presignGet(key,Duration.ofHours(1),"video/mp4","inline","private,max-age=300"),"download",store.presignGet(key,Duration.ofHours(1),"video/mp4",HighlightTitle.disposition(number,List.of(),false),"private,max-age=300"));
    }
    public org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody original(HotHatUser u,String id) {
        Map<String,Object> g=authorized(u,id);
        if(!"ready".equals(g.get("status")))throw bad("HIGHLIGHT_NOT_READY",409);
        String key=str(g.get("output_key"));
        return output -> store.copyTo(key,output);
    }
    public byte[] portrait(HotHatUser u,String id) throws Exception {
        Map<String,Object> g=authorized(u,id);
        if(!"ready".equals(g.get("status")))throw bad("HIGHLIGHT_NOT_READY",409);
        if(!encoder.tryAcquire())throw bad("HIGHLIGHT_ENCODER_BUSY",429);
        Path dir=null;
        try {dir=Files.createTempDirectory("hh-portrait-");Path in=dir.resolve("input.mp4");Files.write(in,store.get(str(g.get("output_key"))));Path movie=HighlightMontage.vertical(dir,in,str(g.get("focus_track")),str(g.get("output_key")).contains("/podium/"),duration(str(g.get("output_key"))));
            try{movie=HighlightMontage.cover(dir,movie,((Number)g.get("game_number")).intValue(),true);}
            catch(Exception e){log.warn("Portrait cover unavailable for {}",id,e);}
            return Files.readAllBytes(movie);}
        finally{clean(dir);encoder.release();}
    }
}
