package ru.hothat.game.usecase;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.*;
import ru.hothat.game.domain.weapon.SabotageEngine;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import ru.hothat.testbot.usecase.NeuroGamePreset;
import ru.hothat.testbot.usecase.NeuroGameCustomScene;
import ru.hothat.testbot.usecase.NeuroReplacementPilotService;

import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;
import java.io.IOException;

/** Separates paid generation and private review from the atomic match action. */
@Service
@RequiredArgsConstructor
@Slf4j
public class GameNeuroService {
    private final ru.hothat.profile.spi.MediaPermissions mediaPermissions;
    private final JdbcTemplate db;
    private final MatchStore matches;
    private final SabotageEngine sabotage;
    private final NeuroReplacementPilotService pilot;
    private final ObjectStore storage;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Value("${hot-hat.owner-email:}") private String primaryOwnerEmail = "";
    @Value("${NEURO_GAME_ENABLED:true}") private boolean enabled;
    @Value("${NEURO_GAME_MAX_ORDERS_PER_DAY:0}") private int maxOrdersPerDay;
    // Explicitly requested, manual-only mixed bot rehearsal; regular matches retain their gate.
    @Value("${NEURO_GAME_MIXED_TEST_ENABLED:true}") private boolean mixedTestEnabled;
    @Value("${NEURO_GAME_ESTIMATED_SECONDS:180}") private int estimateSeconds;

    // A positive optional site-wide cap is additional to normal arsenal charges.
    // Zero is no extra daily cap, not an implicit off switch.
    private boolean normalEnabled(){return enabled;}
    private boolean available(MatchState s){
        return pilot.gamePhotoReady() && (s.neuroTestRoom()?mixedTestEnabled:normalEnabled());
    }
    private void requireAvailable(MatchState s){if(!available(s))throw ApiException.of("NEURO_GAME_DISABLED",503);}
    private static String validId(String id) {
        try {return UUID.fromString(id).toString();} catch(Exception e){throw ApiException.of("NEURO_GAME_ID_INVALID",400);}
    }
    private static void requirePlayer(MatchState s,String uid){
        if(!s.getPhase().live()||!s.isPlayer(uid))
            throw ApiException.of("WEAPON_NOT_ELIGIBLE",403);
        if(!s.isNeuroHuman(uid))throw ApiException.of("NEURO_GAME_HUMAN_REQUIRED",403);
        if(!s.neuroAllowed())throw ApiException.of("NEURO_GAME_MODE_DISABLED",403);
    }
    private record Order(String id,String room,int game,String requester,String target,String targetName,
                         String preset,String scenario,String reference,String mime,String state,long created,long updated,
                         boolean testOrder,Long started,Long finished,Long observedElapsed,
                         Long applied,String appliedEvent,Long played,String captureTurn,Long captureDeadline,Long captureStarted,Long captureFinished,String failure,String playbackFailure,int playbackAttempts,boolean chargeReturned){}
    private static Long millis(Timestamp time){return time==null?null:time.getTime();}
    private List<Order> query(String clause,Object... args){
        return db.query("SELECT * FROM neuro_game_order "+clause,(rs,n)->new Order(
            rs.getString("id"),rs.getString("room_id"),rs.getInt("game_number"),rs.getString("requester_uid"),
            rs.getString("target_uid"),rs.getString("target_name"),rs.getString("preset"),rs.getString("scenario"),
            rs.getString("reference_key"),rs.getString("reference_mime"),rs.getString("state"),
            rs.getTimestamp("created_at").getTime(),rs.getTimestamp("updated_at").getTime(),
            rs.getBoolean("test_order"),millis(rs.getTimestamp("generation_started_at")),millis(rs.getTimestamp("generation_finished_at")),rs.getObject("client_generation_elapsed_ms",Long.class),
            rs.getTimestamp("applied_at")==null?null:rs.getTimestamp("applied_at").getTime(),
            rs.getString("applied_event_id"),rs.getTimestamp("played_at")==null?null:rs.getTimestamp("played_at").getTime(),
            rs.getString("capture_turn_id"),millis(rs.getTimestamp("capture_deadline_at")),
            millis(rs.getTimestamp("capture_started_at")),millis(rs.getTimestamp("capture_finished_at")),rs.getString("failure_code"),rs.getString("playback_failure_code"),rs.getInt("playback_attempts"),rs.getBoolean("charge_returned")),args);
    }
    private Order owned(String uid,String id){
        return query("WHERE id=? AND requester_uid=?",validId(id),uid).stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
    }
    private boolean busy(Order o){return List.of("capturing","queued","starting","processing").contains(o.state());}
    private boolean participantBusy(String uid){
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM neuro_game_order WHERE requester_uid=? AND state IN ('capturing','queued','starting','processing'))",Boolean.class,uid));
    }
    private boolean hasConsent(MatchState s,String uid){
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM neuro_game_consent WHERE room_id=? AND game_number=? AND player_uid=?)",
            Boolean.class,s.getRoomId(),s.getGameNumber(),uid));
    }
    private record Sample(String key,String mime){}
    private Sample sample(String room,int game,String uid){
        return db.query("""
            SELECT object_key,content_type FROM neuro_game_reference
            WHERE room_id=? AND game_number=? AND player_uid=? AND object_key LIKE 'neuro-replacements/game-samples/%'
            """,(rs,n)->new Sample(rs.getString(1),rs.getString(2)),room,game,uid).stream().findFirst().orElse(null);
    }
    private boolean preparing(String room,int game,String uid){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM neuro_game_consent
              WHERE room_id=? AND game_number=? AND player_uid=? AND prepare_at IS NOT NULL)
            """,Boolean.class,room,game,uid));
    }
    private void checkPreparation(HotHatUser user,MatchState s,int game){
        if(user.guest()||!s.isSabotageMode()||s.isTestBot(user.uid())||ru.hothat.ai.AiVoiceSeatPolicy.isAi(user.uid()))
            throw ApiException.of("NEURO_GAME_MODE_DISABLED",403);
        // Before team assignment, room membership is enforced by gameAuthz.
        boolean setup=s.getPhase()==MatchPhase.SETUP;
        if(!setup)requirePlayer(s,user.uid());
        if(game!=s.getGameNumber()+(setup?1:0))throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
        requireAvailable(s);
    }
    @Transactional
    public void releasePreparation(HotHatUser user,String room,int game,String claimId){
        // Serialize with publication. A pagehide from an older tab cannot revoke the new take.
        matches.open(room);
        db.update("""
            UPDATE neuro_game_consent SET prepare_claim=NULL,prepare_until=NULL
            WHERE room_id=? AND game_number=? AND player_uid=? AND prepare_claim=?
            """,room,game,user.uid(),validId(claimId));
    }

    @org.springframework.context.event.EventListener
    public void playerLeft(ru.hothat.room.spi.RoomPlayerLeft event){
        db.update("""
            UPDATE neuro_game_consent SET prepare_claim=NULL,prepare_until=NULL
            WHERE room_id=? AND player_uid=? AND prepare_claim IS NOT NULL
            """,event.roomId(),event.uid());
    }

    @Transactional
    public Map<String,Object> prepare(HotHatUser user,String room,int game,boolean allow,String claimId){
        return prepare(user,room,game,allow,claimId,false);
    }

    @Transactional
    public Map<String,Object> prepare(HotHatUser user,String room,int game,boolean allow,String claimId,boolean manualStart){
        MatchSession session=matches.open(room);
        MatchState s=session.state();
        checkPreparation(user,s,game);
        String uid=user.uid();
        // The controller check can precede a concurrent leave. Recheck under the room lock.
        if (s.getPhase()==MatchPhase.SETUP && session.findPlayer(uid).isEmpty())
            throw ApiException.of("ROOM_MEMBER_ONLY",403);
        if(s.isTestRoom() && user.owner() && !primaryOwnerEmail.isBlank()
                && primaryOwnerEmail.trim().equalsIgnoreCase(user.emailLower()) && !manualStart){
            return Map.of("manual",true,"ready",sample(room,game,uid)!=null,"consent",false,"claimed",false);
        }
        if(allow && !mediaPermissions.acceptedMedia(uid)) throw ApiException.of("NEURO_GAME_CONSENT_REQUIRED",403);
        if(allow)db.update("""
            INSERT INTO neuro_game_consent(room_id,game_number,player_uid,prepare_at) VALUES (?,?,?,now())
            ON CONFLICT (room_id,game_number,player_uid) DO UPDATE
            SET prepare_at=COALESCE(neuro_game_consent.prepare_at,now())
            """,room,game,uid);
        boolean consent=preparing(room,game,uid), ready=consent&&sample(room,game,uid)!=null;
        boolean claimed=consent&&!ready&&claimId!=null&&db.update("""
            UPDATE neuro_game_consent SET prepare_claim=?,prepare_until=now()+interval '65 seconds'
            WHERE room_id=? AND game_number=? AND player_uid=? AND
              (prepare_until IS NULL OR prepare_until<now() OR prepare_claim=?)
            """,validId(claimId),room,game,uid,claimId)==1;
        // Keep waiting only while the same target is collecting speech in this game.
        // A disconnected device cannot strand a charge and a completed timeout cannot be revived.
        if(claimed&&s.getPhase().live())db.update("""
            UPDATE neuro_game_order SET capture_deadline_at=now()+interval '90 seconds'
             WHERE room_id=? AND game_number=? AND target_uid=? AND state='capturing'
               AND capture_turn_id IS NULL AND capture_deadline_at>now()
               AND capture_deadline_at<now()+interval '70 seconds'
            """,room,game,uid);
        return Map.of("consent",consent,"ready",ready,"claimed",claimed,"splitVoice",true);
    }
    private boolean ownsClaim(String room,int game,String uid,String claim){
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM neuro_game_consent WHERE room_id=? AND game_number=?
              AND player_uid=? AND prepare_at IS NOT NULL AND prepare_claim=? AND prepare_until>now())
            """,Boolean.class,room,game,uid,claim));
    }
    public void saveSample(HotHatUser user,String room,int game,String claimId,MultipartFile file,MultipartFile voice)throws IOException{
        String uid=user.uid(),claim=validId(claimId);
        checkPreparation(user,matches.read(room),game);
        if(!ownsClaim(room,game,uid,claim))throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
        if(sample(room,game,uid)!=null)return;
        String mime=Objects.toString(file.getContentType(),"").split(";")[0];
        if(file.isEmpty()||file.getSize()>8*1024*1024||!Set.of("video/mp4","video/webm").contains(mime))
            throw ApiException.of("NEURO_GAME_REFERENCE_INVALID",400);
        // FFmpeg and S3 never run while holding the room lock. Publish only a complete bundle.
        String key="neuro-replacements/game-samples/"+UUID.randomUUID()+(mime.equals("video/mp4")?".mp4":".webm");
        if(voice!=null&&(voice.isEmpty()||voice.getSize()>3*1024*1024||!"audio/wav".equals(voice.getContentType())))
            throw ApiException.of("NEURO_GAME_REFERENCE_INVALID",400);
        try{pilot.prepareGameSample(key,file.getBytes(),mime,voice==null?null:voice.getBytes());}
        catch(ResponseStatusException problem){
            if(problem.getStatusCode().value()==422)
                throw ApiException.of("NEURO_GAME_REFERENCE_SILENT".equals(problem.getReason())?
                        "NEURO_GAME_REFERENCE_SILENT":"NEURO_GAME_REFERENCE_INVALID",422);
            throw problem;
        }
        boolean published;
        try{
            published=Boolean.TRUE.equals(new org.springframework.transaction.support.TransactionTemplate(transactions).execute(tx->{
                MatchState state=matches.open(room).state();
                checkPreparation(user,state,game);
                if(!ownsClaim(room,game,uid,claim))throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
                if(sample(room,game,uid)!=null)return false;
                db.update("""
                    INSERT INTO neuro_game_reference(room_id,game_number,player_uid,object_key,content_type)
                    VALUES(?,?,?,?,?) ON CONFLICT(room_id,game_number,player_uid)
                    DO UPDATE SET object_key=excluded.object_key,content_type=excluded.content_type,consent_at=now()
                    """,room,game,uid,key,mime);
                int waiting=db.update("""
                    UPDATE neuro_game_order SET reference_key=?,reference_mime=?,capture_finished_at=now(),state='queued',updated_at=now()
                    WHERE room_id=? AND game_number=? AND target_uid=? AND state='capturing' AND capture_deadline_at>now()
                    """,key,mime,room,game,uid);
                if(waiting>0)events.publishEvent(new OrdersQueued());
                return true;
            }));
        }catch(ApiException e){pilot.discardGameSample(key);throw e;}
        if(!published)pilot.discardGameSample(key);
        else log.info("NEURO_SAMPLE room={} game={} actor={} splitVoice={}",room,game,NeuroTrace.ref(room,uid),voice!=null);
    }

    // Remove unused recordings from abandoned rooms, never the input of a paid job.
    @Scheduled(fixedDelay=3600000,initialDelay=60000)
    public void expireUnusedSamples(){
        for(String key:db.queryForList("""
            DELETE FROM neuro_game_reference r WHERE object_key LIKE 'neuro-replacements/game-samples/%'
              AND consent_at<now()-interval '24 hours'
              AND NOT EXISTS(SELECT FROM neuro_game_order o WHERE o.reference_key=r.object_key)
              AND NOT EXISTS(SELECT FROM room m WHERE m.id=r.room_id AND ((m.phase='setup' AND m.game_number+1=r.game_number) OR (m.phase IN ('turnIntro','active','appeal','between') AND m.game_number=r.game_number)))
              RETURNING object_key
            """,String.class))pilot.discardGameSample(key);
    }

    static boolean captureTargetAllowed(MatchState s,String requester,String target){
        return s.neuroAllowed()&&s.getPhase()==MatchPhase.ACTIVE&&!s.isPaused()
            &&s.isNeuroHuman(requester)&&s.isNeuroHuman(target)
            &&s.activeRoster().contains(target)&&!s.activeRoster().contains(requester);
    }
    static int availableGameSlots(int running){return Math.max(0,MAX_ROOM_PREPARATIONS-running);}
    private static boolean sameCaptureTurn(MatchState s,Order o,long now){
        return captureTargetAllowed(s,o.requester(),o.target())&&s.getGameNumber()==o.game()
            &&Objects.equals(s.getTurnId(),o.captureTurn())&&o.captureDeadline()!=null&&now<o.captureDeadline();
    }
    private Order targetCapture(String uid,String room,String id){
        return query("WHERE id=? AND room_id=? AND target_uid=? AND capture_turn_id IS NOT NULL",
            validId(id),room,uid).stream().findFirst().orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
    }
    @Transactional
    public void consent(HotHatUser user,String room){
        MatchState s=matches.read(room);requirePlayer(s,user.uid());requireAvailable(s);
        if(user.guest() || !mediaPermissions.acceptedMedia(user.uid()))throw ApiException.of("NEURO_GAME_CONSENT_REQUIRED",403);
        db.update("INSERT INTO neuro_game_consent(room_id,game_number,player_uid) VALUES (?,?,?) ON CONFLICT DO NOTHING",
            room,s.getGameNumber(),user.uid());
    }
    // Up to eight opposing players can prepare one job each. Application is
    // still serialized by the authoritative match lock and sabotage engine.
    static final int MAX_ROOM_PREPARATIONS=8;
    static List<String> captureIds(String first,List<String> additional){
        LinkedHashSet<String> ids=new LinkedHashSet<>();
        ids.add(validId(first));
        if(additional!=null)for(String id:additional)ids.add(validId(id));
        if(ids.size()>MAX_ROOM_PREPARATIONS)throw ApiException.of("NEURO_GAME_CAPTURE_BATCH_LIMIT",400);
        return List.copyOf(ids);
    }
    /** One physical recording for orders already accepted on this target/turn.
     * Distinct capture groups can overlap if a later opponent orders mid-recording. */
    @Transactional
    public List<String> captureStartGroup(HotHatUser user,String room,String first,List<String> additional,String captureId){
        // A lost acknowledgement must not strand a paid order. Only the
        // original device can retry this batch with the same random token.
        String claim=captureId==null?null:validId(captureId);
        MatchState s=matches.read(room);requirePlayer(s,user.uid());requireAvailable(s);
        if(!hasConsent(s,user.uid())||TurnRules.remainingMs(s,clock.millis())<13000)return List.of();
        List<String> accepted=new ArrayList<>();
        for(String id:captureIds(first,additional)){
            Order o=targetCapture(user.uid(),room,id);
            if(!"capturing".equals(o.state())||!sameCaptureTurn(s,o,clock.millis()))continue;
            // PostgreSQL now() is constant throughout this transaction and
            // identifies the single batch of requests present BEFORE recording.
            int changed=db.update("""
                UPDATE neuro_game_order
                   SET capture_started_at=COALESCE(capture_started_at,now()),capture_claim=?,updated_at=now()
                 WHERE id=? AND state='capturing' AND capture_deadline_at>now()
                   AND (capture_started_at IS NULL OR capture_claim=?)
                """,claim,o.id(),claim);
            if(changed==1){
                accepted.add(o.id());
                if(o.testOrder())log.info("NEURO_GAME_TEST_CAPTURE_STARTED room={} game={} order={}",room,o.game(),o.id());
            }
        }
        return List.copyOf(accepted);
    }
    public void captureUpload(HotHatUser user,String room,String id,List<String> additional,MultipartFile file)throws IOException{
        MatchState s=matches.read(room);requirePlayer(s,user.uid());requireAvailable(s);
        Order anchor=targetCapture(user.uid(),room,id);
        if(anchor.captureStarted()==null||!hasConsent(s,user.uid()))
            throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
        List<Order> eligible=new ArrayList<>();
        boolean alreadyUploaded=false;
        for(String orderId:captureIds(id,additional)){
            Order o=targetCapture(user.uid(),room,orderId);
            if(!Objects.equals(anchor.captureStarted(),o.captureStarted())||!Objects.equals(anchor.captureTurn(),o.captureTurn())
                    ||o.game()!=anchor.game())throw ApiException.of("NEURO_GAME_CAPTURE_BATCH_INVALID",409);
            if(o.reference()!=null&&!"capturing".equals(o.state())){alreadyUploaded=true;continue;}
            if("capturing".equals(o.state())&&sameCaptureTurn(s,o,clock.millis()))eligible.add(o);
        }
        if(eligible.isEmpty()){
            if(alreadyUploaded)return; // a lost upload ACK never triggers a new generation
            throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
        }
        String mime=Objects.toString(file.getContentType(),"").split(";")[0];
        if(file.isEmpty()||file.getSize()>8*1024*1024||!Set.of("video/mp4","video/webm").contains(mime))
            throw ApiException.of("NEURO_GAME_REFERENCE_INVALID",400);
        String key="neuro-game/references/"+UUID.randomUUID()+(mime.equals("video/mp4")?".mp4":".webm");
        storage.put(key,file.getBytes(),mime);
        int completed=0;
        MatchState current=matches.read(room);
        for(Order o:eligible){
            if(!sameCaptureTurn(current,o,clock.millis()))continue;
            int changed=db.update("UPDATE neuro_game_order SET reference_key=?,reference_mime=?,capture_finished_at=now(),state='queued',updated_at=now() WHERE id=? AND state='capturing' AND capture_started_at IS NOT NULL AND capture_deadline_at>now()",key,mime,o.id());
            if(changed==1){
                completed++;
                if(o.testOrder())log.info("NEURO_GAME_TEST_CAPTURE_READY room={} game={} order={} captureElapsedMs={}",room,o.game(),o.id(),Math.max(0,clock.millis()-o.captureStarted()));
            }
        }
        if(completed==0){
            storage.delete(key);
            if(!alreadyUploaded)throw ApiException.of("NEURO_GAME_CAPTURE_EXPIRED",409);
        }
    }
    public void captureAbort(HotHatUser user,String room,String id,String code){
        Order o=targetCapture(user.uid(),room,id);
        if("capturing".equals(o.state())){
            String failure=Set.of("NEURO_GAME_CAPTURE_MEDIA_DISABLED","NEURO_GAME_CAPTURE_DEVICE_UNAVAILABLE",
                "NEURO_GAME_CAPTURE_PERMISSION","NEURO_GAME_CAPTURE_CAMERA_MISSING","NEURO_GAME_CAPTURE_MIC_MISSING",
                "NEURO_GAME_CAPTURE_RECORDER","NEURO_GAME_CAPTURE_EMPTY","NEURO_GAME_CAPTURE_UPLOAD_FAILED",
                "NEURO_GAME_CAPTURE_EXPIRED").contains(Objects.toString(code,""))
                ?code:"NEURO_GAME_CAPTURE_ABORTED";
            finish(o,"failed",Map.of("error",failure));
        }
    }
    private Map<String,Object> view(Order o,MatchState s,String uid){
        var out=new LinkedHashMap<String,Object>();
        out.put("id",o.id());out.put("roomId",o.room());out.put("gameNumber",o.game());
        out.put("requesterUid",o.requester());out.put("targetUid",o.target());out.put("targetName",o.targetName());
        out.put("preset",o.preset());out.put("scenario",o.scenario());out.put("title",NeuroGamePreset.of(o.preset()).title());
        out.put("status",o.played()!=null?"applied":o.applied()!=null?"applying":o.state());out.put("createdAtMs",o.created());
        out.put("appliedAtMs",o.played());
        out.put("applicationRequestedAtMs",o.applied());
        out.put("deliveryElapsedMs",o.applied()==null||o.played()==null?null:Math.max(0,o.played()-o.applied()));
        out.put("playbackFailureCode",o.playbackFailure());
        out.put("playbackAttempts",o.playbackAttempts());
        out.put("clientGenerationElapsedMs",o.observedElapsed());
        out.put("testOrder",o.testOrder());
        out.put("chargeReturned",o.chargeReturned());
        out.put("generationStartedAtMs",o.started());
        Long finished=o.finished()!=null?o.finished():busy(o)?null:o.updated();
        out.put("generationFinishedAtMs",finished);
        out.put("generationElapsedMs",Math.max(0,(finished==null?clock.millis():finished)-o.created()));
        out.put("captureStartedAtMs",o.captureStarted());
        out.put("captureFinishedAtMs",o.captureFinished());
        out.put("captureWaitingMs",o.captureStarted()==null?null:Math.max(0,o.captureStarted()-o.created()));
        out.put("captureElapsedMs",o.captureStarted()==null||o.captureFinished()==null?null:Math.max(0,o.captureFinished()-o.captureStarted()));
        out.put("queueElapsedMs",o.started()==null?null:Math.max(0,o.started()-(o.captureFinished()==null?o.created():o.captureFinished())));
        out.put("processingElapsedMs",o.started()==null?null:Math.max(0,(finished==null?clock.millis():finished)-o.started()));
        // Durable stage times are already recorded by the photo/audio pipeline.
        // Return only its owner-authorized timeline, no provider URLs or raw request bodies.
        Map<String,Object> pilotStatus=Map.of();
        if((s==null||busy(o)) &&
                !Set.of("capturing","queued").contains(o.state()) && o.started()!=null){
            try{pilotStatus=pilot.statusByJob(o.requester(),o.id());}
            catch(ResponseStatusException ignored){}
        }
        out.put("timeline",pilotStatus.getOrDefault("timeline",List.of()));
        out.put("failureCode",o.failure()!=null?o.failure():failureCode(pilotStatus));
        boolean same=s!=null && Objects.equals(s.getRoomId(),o.room()) && s.getGameNumber()==o.game() && s.getPhase().live();
        out.put("expired",!same && o.applied()==null);
        out.put("canApply",same && "ready".equals(o.state()) && o.applied()==null
            && SabotageEngine.canApplyNeuro(s,uid,o.target(),clock.millis()));
        if(busy(o)){
            boolean waiting="capturing".equals(o.state())&&o.captureTurn()==null;
            String stage=waiting?"Ждём голос и видео игрока": "capturing".equals(o.state())?
                (o.captureStarted()==null?"Ожидание выбранного игрока":"Захват лица и голоса выбранного игрока"):"Подготовка в очереди";
            if(waiting)out.put("waitingForReference",true);
            Object x=pilotStatus.get("stage");if(x!=null)stage=String.valueOf(x);
            boolean delayed=clock.millis()-o.created()>=360000L;
            out.put("delayed",delayed);
            out.put("stage",stage); // Keep the real stage visible even beyond the estimate.
            out.put("etaSeconds",waiting||delayed?0:Math.max(0,estimateSeconds-(clock.millis()-o.created())/1000));
        }
        return out;
    }

    record Availability(String uid,boolean shared,boolean ready){}
    @Transactional(readOnly=true)
    public Map<String,Object> panel(HotHatUser user,String room){
        MatchSession session=matches.readSession(room);MatchState s=session.state();
        requirePlayer(s,user.uid());
        // One snapshot for the entire dock regardless of how many players are in view.
        Map<String,Availability> references=new HashMap<>();
        for(Availability row:db.query("""
            SELECT c.player_uid,c.prepare_at IS NOT NULL,
                   c.prepare_at IS NOT NULL AND r.object_key IS NOT NULL
              FROM neuro_game_consent c LEFT JOIN neuro_game_reference r
                ON r.room_id=c.room_id AND r.game_number=c.game_number AND r.player_uid=c.player_uid
                   AND r.object_key LIKE 'neuro-replacements/game-samples/%'
             WHERE c.room_id=? AND c.game_number=?
            """,(rs,n)->new Availability(rs.getString(1),rs.getBoolean(2),rs.getBoolean(3)),room,s.getGameNumber()))
            references.put(row.uid(),row);
        Availability own=references.get(user.uid());
        List<Map<String,Object>> targets=new ArrayList<>();
        for(String uid:s.activeRoster()){
            if(!s.isNeuroHuman(uid)||uid.equals(user.uid()))continue;
            Availability ref=references.get(uid);
            targets.add(Map.of("uid",uid,"name",s.nameOf(uid),"available",ref!=null,
                "referenceReady",ref!=null&&ref.ready(),"preparing",ref!=null&&ref.shared()&&!ref.ready()));
        }
        boolean canOrder=s.getPhase()==MatchPhase.ACTIVE&&!s.isPaused()&&!s.activeRoster().contains(user.uid());
        List<Map<String,Object>> jobs=query("WHERE room_id=? AND game_number=? AND requester_uid=? ORDER BY created_at DESC",
            room,s.getGameNumber(),user.uid()).stream().map(o->view(o,s,user.uid())).toList();
        List<Map<String,Object>> presets=Arrays.stream(NeuroGamePreset.values())
            .map(p->Map.<String,Object>of("id",p.id(),"title",p.title(),"words",p.words(),"maxChars",p==NeuroGamePreset.CUSTOM?NeuroGameCustomScene.MAX_CHARS:0)).toList();
        var panel=new LinkedHashMap<String,Object>();
        panel.put("enabled",available(s));panel.put("ammo",session.player(user.uid()).ammo("replacement"));
        panel.put("unlimited",s.neuroTestRoom());panel.put("paidTest",s.neuroTestRoom());
        panel.put("busy",participantBusy(user.uid()));panel.put("canOrder",canOrder);
        panel.put("targets",targets);panel.put("jobs",jobs);panel.put("presets",presets);
        panel.put("hasReference",own!=null&&own.ready());
        panel.put("preparing",own!=null&&own.shared()&&!own.ready());
        // Only the target needs this hint. Do not reveal the sender, count or script.
        panel.put("referenceRequested",own!=null&&own.shared()&&!own.ready()&&Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM neuro_game_order WHERE room_id=? AND game_number=? AND target_uid=?
                 AND state='capturing' AND capture_turn_id IS NULL AND capture_deadline_at>now())
            """,Boolean.class,room,s.getGameNumber(),user.uid())));
        panel.put("onDemandCapture",true);
        panel.put("hasConsent",own!=null);
        panel.put("captureRequests",own==null||own.shared()?List.of():query("WHERE room_id=? AND game_number=? AND target_uid=? AND state='capturing' AND capture_started_at IS NULL AND capture_deadline_at>now() ORDER BY created_at",
            room,s.getGameNumber(),user.uid()).stream().filter(o->sameCaptureTurn(s,o,clock.millis()))
            .map(o->Map.of("id",o.id(),"turnId",o.captureTurn())).toList());
        panel.put("remainingMs",TurnRules.remainingMs(s,clock.millis()));
        panel.put("active",s.getPhase()==MatchPhase.ACTIVE);panel.put("serverNowMs",clock.millis());
        return panel;
    }

    /** Old clients cannot collect a sample without an opponent order. */
    public void enroll(HotHatUser user,String room,boolean consent,MultipartFile file) throws IOException {
        throw ApiException.of("NEURO_GAME_CAPTURE_REQUEST_REQUIRED",409);
    }

    @Transactional
    public Map<String,Object> order(HotHatUser user,String room,String rawId,String preset,String target,String rawScenario){
        String id=validId(rawId);NeuroGamePreset choice=NeuroGamePreset.of(preset);
        ru.hothat.testbot.usecase.NeuroScenePlan plan;
        try{plan=choice.scene(rawScenario);}catch(ResponseStatusException e){throw ApiException.of(e.getReason(),400);}
        String scenario=choice==NeuroGamePreset.CUSTOM?plan.assignment():null;
        if(user.guest())throw ApiException.of("NEURO_GAME_ACCOUNT_REQUIRED",403);
        MatchSession session=matches.open(room);MatchState s=session.state();requirePlayer(s,user.uid());requireAvailable(s);
        boolean testOrder=s.neuroTestRoom();
        // Match lock serializes gameplay; advisory lock serializes the global
        // configurable paid budget and duplicate account requests across rooms.
        db.execute("SELECT pg_advisory_xact_lock(72490183)");
        List<Order> prior=query("WHERE id=?",id);
        if(!prior.isEmpty()){
            Order o=prior.get(0);
            if(!o.requester().equals(user.uid())||!o.room().equals(room)||o.game()!=s.getGameNumber()
                ||!o.preset().equals(preset)||!Objects.equals(o.scenario(),scenario)||!o.target().equals(target))throw ApiException.of("NEURO_GAME_ID_INVALID",409);
            return view(o,s,user.uid());
        }
        if(!captureTargetAllowed(s,user.uid(),target))
            throw ApiException.of("NEURO_GAME_TARGET_INVALID",409);
        MatchPlayer player=session.player(user.uid());
        if(!testOrder && player.ammo("replacement")<=0)throw ApiException.of("NO_AMMO",409);
        if(participantBusy(user.uid()))throw ApiException.of("NEURO_GAME_BUSY",409);
        Integer roomPreparing=db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE room_id=? AND game_number=? AND state IN ('capturing','queued','starting','processing')",Integer.class,room,s.getGameNumber());
        if(roomPreparing!=null&&roomPreparing>=MAX_ROOM_PREPARATIONS)throw ApiException.of("NEURO_GAME_ROOM_BUSY",409);
        if(!testOrder&&maxOrdersPerDay>0){
            Integer count=db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE NOT test_order AND created_at >= now()-interval '24 hours'",Integer.class);
            if(count!=null && count>=maxOrdersPerDay)throw ApiException.of("NEURO_GAME_BUDGET_LIMIT",409);
        }
        if(!hasConsent(s,target))throw ApiException.of("NEURO_GAME_TARGET_CONSENT_REQUIRED",409);
        boolean sharing=preparing(room,s.getGameNumber(),target);
        Sample ready=sharing?sample(room,s.getGameNumber(),target):null;
        if(ready!=null){
            db.update("""
                INSERT INTO neuro_game_order(id,room_id,game_number,requester_uid,target_uid,target_name,preset,scenario,
                    state,test_order,reference_key,reference_mime)
                VALUES (?,?,?,?,?,?,?,?,'queued',?,?,?)
                """,id,room,s.getGameNumber(),user.uid(),target,s.nameOf(target),preset,scenario,testOrder,ready.key(),ready.mime());
        }else{
            boolean pending=sharing;
            long remaining=TurnRules.remainingMs(s,clock.millis());
            if(!pending&&(remaining<18000||s.getTurnId()==null))throw ApiException.of("NEURO_GAME_CAPTURE_TIME_REQUIRED",409);
            Timestamp deadline=new Timestamp(clock.millis()+(pending?90000L:Math.min(remaining,35000L)));
            db.update("INSERT INTO neuro_game_order(id,room_id,game_number,requester_uid,target_uid,target_name,preset,scenario,state,test_order,capture_turn_id,capture_deadline_at) VALUES (?,?,?,?,?,?,?,?,'capturing',?,?,?)",
                id,room,s.getGameNumber(),user.uid(),target,s.nameOf(target),preset,scenario,testOrder,pending?null:s.getTurnId(),deadline);
        }
        if(!testOrder)player.spend("replacement",1);
        session.commit();
        if(ready!=null)events.publishEvent(new OrdersQueued());
        Order accepted=owned(user.uid(),id);
        log.info("NEURO_ACCEPT room={} game={} order={} test={} preset={} requester={} target={} sample={}",
            room,accepted.game(),accepted.id(),testOrder,accepted.preset(),NeuroTrace.ref(room,user.uid()),
            NeuroTrace.ref(room,target),ready!=null?"ready":sharing?"collecting":"turn");
        if(testOrder)log.info("NEURO_GAME_TEST_ORDER room={} game={} order={} preset={} createdAtMs={}",room,accepted.game(),accepted.id(),accepted.preset(),accepted.created());
        return view(accepted,s,user.uid());
    }

    /** Use the pipeline's actual terminal checkpoint, not the later status poll. */
    static Timestamp terminalTime(Map<String,Object> status,String result,long fallbackMs,long notBeforeMs){
        Instant latest=null;
        Object raw=status.get("timeline");
        if(raw instanceof List<?> rows)for(Object row:rows){
            if(!(row instanceof Map<?,?> entry)||!result.equals(entry.get("status")))continue;
            try{
                Instant at=Instant.parse(String.valueOf(entry.get("at")));
                if(latest==null||at.isAfter(latest))latest=at;
            }catch(java.time.format.DateTimeParseException ignored){}
        }
        long ms=latest==null?fallbackMs:latest.toEpochMilli();
        return new Timestamp(Math.max(notBeforeMs,ms));
    }
    /** Only the stable provider error code, never media paths, text or credentials. */
    static String failureCode(Map<String,Object> status){
        Object raw=status.get("error");
        if(raw==null)return null;
        var matcher=java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])NEURO_[A-Z0-9_]{1,100}(?![A-Za-z0-9_])").matcher(String.valueOf(raw));
        return matcher.find()?matcher.group():"NEURO_GENERATION_ERROR";
    }
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;

    private void finish(Order o,String result,Map<String,Object> status){
        if ("failed".equals(result) && !o.testOrder()) {
            new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx -> {
                // Same lock ordering as order(). Roll back both the state transition and the refund together.
                MatchSession session;
                try { session=matches.open(o.room()); }
                catch(ApiException missing) {
                    if(missing.getStatus()!=404) throw missing;
                    complete(o,result,status);
                    return;
                }
                if(complete(o,result,status)==1 && session.state().getGameNumber()==o.game()
                        && session.state().getPhase().live()) {
                    session.findPlayer(o.requester()).ifPresent(player -> {
                        player.grant("replacement",1);
                        db.update("UPDATE neuro_game_order SET charge_returned=true WHERE id=?",o.id());
                        session.commit();
                    });
                }
            });
        } else complete(o,result,status);
    }
    private int complete(Order o,String result,Map<String,Object> status){
        Timestamp finished=terminalTime(status,result,clock.millis(),o.created());
        // A capture timeout may never overwrite a successfully queued order.
        // The worker may still hold the pre-claim queued snapshot after advancing it to starting.
        String finishable="capturing".equals(o.state())?"state='capturing'":"state IN ('starting','processing')";
        int updated=db.update("UPDATE neuro_game_order SET state=?,generation_finished_at=?,failure_code=?,updated_at=now() WHERE id=? AND "+finishable,
            result,finished,failureCode(status),o.id());
        if(updated==1){
            long base=o.captureFinished()==null?o.created():o.captureFinished();
            log.info("NEURO_GAME_TIMING room={} game={} order={} failure={} test={} state={} readyOnOrder={} waitForSampleMs={} queueMs={} generationMs={} orderToResultMs={}",
                o.room(),o.game(),o.id(),failureCode(status),o.testOrder(),result,o.captureDeadline()==null,
                o.captureFinished()==null&&o.captureDeadline()!=null?null:Math.max(0L,base-o.created()),
                o.started()==null?null:Math.max(0,o.started()-base),
                o.started()==null?null:Math.max(0,finished.getTime()-o.started()),Math.max(0,finished.getTime()-o.created()));
        }
        if(updated==1&&o.testOrder()){
            Order saved=owned(o.requester(),o.id());
            log.info("NEURO_GAME_TEST_REPORT room={} game={} order={} preset={} status={} createdAtMs={} startedAtMs={} finishedAtMs={} generationMs={} captureWaitMs={} captureMs={} queueMs={} processingMs={} failureCode={} timeline={}",
                saved.room(),saved.game(),saved.id(),saved.preset(),result,saved.created(),saved.started(),finished.getTime(),
                Math.max(0,finished.getTime()-saved.created()),
                saved.captureStarted()==null?null:Math.max(0,saved.captureStarted()-saved.created()),
                saved.captureStarted()==null||saved.captureFinished()==null?null:Math.max(0,saved.captureFinished()-saved.captureStarted()),
                saved.started()==null?null:Math.max(0,saved.started()-(saved.captureFinished()==null?saved.created():saved.captureFinished())),
                saved.started()==null?null:Math.max(0,finished.getTime()-saved.started()),failureCode(status),
                status.getOrDefault("timeline",List.of()));
        }
        return updated;
    }

    /** Browser click-to-observed duration, supplementary to authoritative server timing.
     * Only the requester may set it once, even if the match has already finished. */
    @Transactional
    public void generationObserved(HotHatUser user,String room,String id,Long elapsedMs){
        Order o=owned(user.uid(),id);
        if(!o.testOrder()||!o.room().equals(room)||o.finished()==null)
            throw ApiException.of("NEURO_TEST_REPORT_UNAVAILABLE",403);
        if(elapsedMs==null||elapsedMs<0||elapsedMs>86400000L)
            throw ApiException.of("NEURO_GAME_TIMING_INVALID",400);
        int changed=db.update("UPDATE neuro_game_order SET client_generation_elapsed_ms=? WHERE id=? AND client_generation_elapsed_ms IS NULL",
            elapsedMs,o.id());
        if(changed==1)log.info("NEURO_GAME_TEST_OBSERVED room={} game={} order={} clientClickToObservedMs={}",
            room,o.game(),o.id(),elapsedMs);
    }

    /** Atomic, idempotent claim; never automatically repeat an ambiguous paid POST. */
    private final java.util.concurrent.ExecutorService neuroWorker =
        java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            Thread t=new Thread(task,"neuro-game-queue");t.setDaemon(true);return t;
        });
    private final java.util.concurrent.atomic.AtomicBoolean neuroWorkRunning =
        new java.util.concurrent.atomic.AtomicBoolean();
    public record OrdersQueued() {}
    // Only a committed order may start a paid task. Coalesce a burst into one pending
    // dispatch on the same worker as the regular poll, never a parallel queue scan.
    private final java.util.concurrent.atomic.AtomicBoolean dispatchPending =
        new java.util.concurrent.atomic.AtomicBoolean();
    @org.springframework.transaction.event.TransactionalEventListener(phase=org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT)
    public void dispatchAfterCommit(OrdersQueued event){
        if(!dispatchPending.compareAndSet(false,true))return;
        try{
            neuroWorker.execute(()->{
                dispatchPending.set(false);
                try{dispatchQueued();}
                catch(RuntimeException ex){log.warn("Neuro dispatch deferred to regular poll",ex);}
            });
        }catch(java.util.concurrent.RejectedExecutionException stopped){
            dispatchPending.set(false); // the next instance reads the same durable queue
        }
    }

    @Scheduled(fixedDelay=1500)
    public void scheduleWork(){
        if(!neuroWorkRunning.compareAndSet(false,true))return;
        neuroWorker.execute(()->{
            try{work();}
            catch(Exception e){log.warn("Neuro game queue iteration failed",e);}
            finally{neuroWorkRunning.set(false);}
        });
    }
    @jakarta.annotation.PreDestroy
    void shutdownNeuroWorker(){neuroWorker.shutdownNow();}
    public void work(){
        // A previously unknown Wan ID may have arrived after the waiting window.
        // Only expose a finalized local clip belonging to the original requester.
        db.update("""
            UPDATE neuro_game_order o SET state='ready',failure_code=NULL,
                   generation_finished_at=now(),updated_at=now()
             WHERE o.state='failed' AND o.failure_code='NEURO_GAME_PROVIDER_STATUS_UNCERTAIN'
               AND o.updated_at>now()-interval '2 days' AND EXISTS (
                   SELECT 1 FROM neuro_replacement_job j WHERE j.job_id=o.id AND j.owner_uid=o.requester_uid
                     AND j.state='ready' AND j.final_video_key IS NOT NULL)
            """);
        // Completion is reported after the full clip, with room for a delayed/retried ACK.
        for(String timedOut:db.queryForList("""
            UPDATE neuro_game_order SET applied_at=NULL,applied_event_id=NULL,playback_failure_code='NEURO_PLAYBACK_NO_ACK'
             WHERE applied_at < now()-interval '30 seconds' AND played_at IS NULL RETURNING id
            """,String.class))
            log.warn("NEURO_NO_ACK order={} timeoutMs=30000",timedOut);
        for(Order o:query("WHERE state='capturing' AND capture_deadline_at<=now() ORDER BY created_at LIMIT 100"))
            finish(o,"failed",Map.of("error","NEURO_GAME_CAPTURE_TIMEOUT"));
        for(Order o:query("WHERE state IN ('starting','processing') ORDER BY created_at LIMIT 100")){
            try{
                Map<String,Object> status=pilot.statusByJob(o.requester(),o.id());
                String result=String.valueOf(status.get("status"));
                if(Set.of("ready","failed").contains(result))
                    finish(o,result,status);
                else if(Set.of("interrupted","review").contains(result))
                    finish(o,"failed",Map.of("error","NEURO_GAME_PROVIDER_STATUS_UNCERTAIN"));
                else if("starting".equals(o.state()))
                    db.update("UPDATE neuro_game_order SET state='processing',updated_at=now() WHERE id=? AND state='starting'",o.id());
            }catch(ResponseStatusException e){
                if(e.getStatusCode().value()==404 && clock.millis()-o.updated()>120000)
                    finish(o,"failed",Map.of("error","NEURO_GAME_PROVIDER_JOB_MISSING"));
            }catch(RuntimeException transientFailure){
                // Keep this paid job for the next poll without blocking every other player.
                log.warn("Neuro status poll deferred order={} cause={}",o.id(),transientFailure.getClass().getSimpleName());
            }
        }
        dispatchQueued();
    }
    private void dispatchQueued(){
        if(!pilot.gamePhotoReady())return;
        Integer running=db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE state IN ('starting','processing')",Integer.class);
        int availableSlots=availableGameSlots(Objects.requireNonNullElse(running,0));
        if(availableSlots==0)return;
        // A batch can share the same camera upload. Retain at most one reference
        // for this pass, never a cache of private videos across rooms or polls.
        String lastKey=null;
        byte[] lastReference=null;
        for(Order o:query("WHERE state='queued' AND ((test_order AND ?) OR (NOT test_order AND ?)) ORDER BY created_at,id LIMIT ?",mixedTestEnabled,normalEnabled(),availableSlots)){
            if(db.update("UPDATE neuro_game_order SET state='starting',generation_started_at=now(),updated_at=now() WHERE id=? AND state='queued'",o.id())!=1)continue;
            try{
                if(NeuroReplacementPilotService.preparedSample(o.reference())){
                    // The billing owner is not the source of either media track.
                    // Bind the immutable bundle back to the target before a paid request.
                    Sample chosen=sample(o.room(),o.game(),o.target());
                    if(chosen==null || !Objects.equals(chosen.key(),o.reference()) || !Objects.equals(chosen.mime(),o.mime())
                            || o.requester().equals(o.target())){
                        finish(o,"failed",Map.of("error","NEURO_GAME_REFERENCE_TARGET_MISMATCH"));
                        continue;
                    }
                    pilot.startPreparedGamePhoto(o.requester(),o.id(),o.preset(),o.scenario(),o.reference(),o.mime());
                }else{
                    if(lastReference==null || !Objects.equals(lastKey,o.reference())){
                        lastReference=storage.get(o.reference());
                        lastKey=o.reference();
                    }
                    pilot.startGamePhotoNative(o.requester(),o.id(),o.preset(),o.scenario(),lastReference,o.mime());
                }
                db.update("UPDATE neuro_game_order SET state='processing',updated_at=now() WHERE id=? AND state='starting'",o.id());
            }catch(Exception ex){
                // If a pilot job was persisted, reconcile it rather than
                // sending another request or losing an already paid video.
                try{pilot.statusByJob(o.requester(),o.id());}
                catch(ResponseStatusException e){if(e.getStatusCode().value()==404)
                    finish(o,"failed",Map.of("error",ex instanceof ResponseStatusException rs
                        ? Objects.toString(rs.getReason(),"NEURO_GAME_START_FAILED") : "NEURO_GAME_START_FAILED"));}
                catch(RuntimeException unavailable){
                    log.warn("Neuro start reconciliation deferred order={} cause={}",o.id(),unavailable.getClass().getSimpleName());
                }
            }
        }
    }

    @Transactional
    public Map<String,Object> apply(HotHatUser user,String room,String id){
        MatchSession session=matches.open(room);MatchState s=session.state();requirePlayer(s,user.uid());
        Order o=owned(user.uid(),id);
        if(!o.room().equals(room)||o.game()!=s.getGameNumber())throw ApiException.of("NEURO_GAME_EXPIRED",409);
        if(o.applied()!=null)return view(o,s,user.uid());
        if(!"ready".equals(o.state()))throw ApiException.of("NEURO_GAME_NOT_READY",409);
        SabotageEvent event;
        try{event=sabotage.fireNeuro(s,session.player(user.uid()),o.id(),o.target());}
        catch(ApiException rejected){
            long now=clock.millis();
            log.info("NEURO_BLOCK order={} phase={} paused={} targetActive={} requesterActive={} turnMs={} conflict={}",
                o.id(),s.getPhase(),s.isPaused(),s.activeRoster().contains(o.target()),s.activeRoster().contains(o.requester()),
                TurnRules.remainingMs(s,now),SabotageEngine.hasConflictingEffect(s,now));
            throw rejected;
        }
        if(db.update("UPDATE neuro_game_order SET applied_at=now(),applied_event_id=?,playback_attempts=playback_attempts+1,playback_failure_code=NULL WHERE id=? AND state='ready' AND applied_at IS NULL",event.id(),o.id())!=1)
            throw ApiException.of("NEURO_GAME_ALREADY_USED",409);
        session.commit();events.publishEvent(new MatchEvents.SabotageApplied(room,event));
        Order applied=owned(user.uid(),id);
        log.info("NEURO_SHOT room={} game={} order={} event={} turnMs={} attempt={}",room,o.game(),o.id(),event.id(),
            TurnRules.remainingMs(s,clock.millis()),applied.playbackAttempts());
        if(applied.testOrder())log.info("NEURO_GAME_TEST_APPLY room={} game={} order={} event={} appliedAtMs={}",
            room,applied.game(),applied.id(),event.id(),applied.applied());
        return view(applied,s,user.uid());
    }

    /** The two participants and the site owner can view the finished clip. */
    public byte[] preview(HotHatUser user,String id){
        Order o=query("WHERE id=? AND (requester_uid=? OR ((target_uid=? OR ?) AND state='ready'))",validId(id),user.uid(),user.uid(),user.owner()).stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
        if(!"ready".equals(o.state()))throw ApiException.of("NEURO_GAME_NOT_READY",409);
        return pilot.gamePhotoVideo(o.requester(),o.id());
    }

    // Room members can fetch a shot only during its live turn. Preview and
    // history remain private, and the storage key never reaches the browser.
    public byte[] scene(String room,String id,String eventId){return scene(room,id,eventId,null);}
    public byte[] scene(String room,String id,String eventId,String viewer){
        long started=System.nanoTime();
        MatchState s=matches.read(room);
        Order o=query("WHERE id=? AND room_id=? AND applied_event_id=? AND applied_at IS NOT NULL",
            validId(id),room,eventId).stream().findFirst().orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
        long now=clock.millis();
        if(s.getPhase()!=MatchPhase.ACTIVE||s.isPaused()||o.game()!=s.getGameNumber()
            ||s.getRecentEvents().stream().noneMatch(e->"neuro_replacement".equals(e.type())
                &&Objects.equals(eventId,e.id())&&Objects.equals(id,e.clipId())&&e.gameNumber()==o.game()
                &&Objects.equals(o.target(),e.targetUid())&&Objects.equals(o.requester(),e.attackerUid())
                &&Objects.equals(s.getTurnId(),e.recordedTurnId())
                &&e.createdAtMs()<=now&&now<e.createdAtMs()+e.durationMs()))
            throw ApiException.of("NEURO_GAME_NOT_APPLICABLE",409);
        byte[] body=pilot.gamePhotoVideo(o.requester(),o.id());
        if(viewer!=null)log.info("NEURO_SCENE order={} event={} actor={} role={} bytes={} readMs={}",
            o.id(),NeuroTrace.event(eventId),NeuroTrace.ref(room,viewer),
            o.target().equals(viewer)?"target":o.requester().equals(viewer)?"requester":"viewer",
            body==null?0:body.length,(System.nanoTime()-started)/1000000L);
        return body;
    }

    /** Only the selected, consenting target publishes the clip via existing LiveKit replacement. */
    public byte[] playback(HotHatUser user,String room,String id){
        MatchState s=matches.read(room);requirePlayer(s,user.uid());
        Order o=query("WHERE id=? AND room_id=? AND target_uid=?",validId(id),room,user.uid()).stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
        if(o.applied()==null||o.game()!=s.getGameNumber()||!s.activeRoster().contains(user.uid())
            ||s.getRecentEvents().stream().noneMatch(e->Objects.equals(e.id(),o.appliedEvent())&&e.createdAtMs()+e.durationMs()>clock.millis()))
            throw ApiException.of("NEURO_GAME_NOT_APPLICABLE",409);
        return pilot.gamePhotoVideo(o.requester(),o.id());
    }
    /** Confirm playback only from the actual target. Failed deliveries keep
     * the already generated clip available, never trigger another paid job. */
    @Transactional
    public void playbackResult(HotHatUser user,String room,String id,String eventId,boolean played,String errorCode){
        recordResult(user,room,id,eventId,played,errorCode,false);
    }
    @Transactional
    public void sceneResult(HotHatUser user,String room,String id,String eventId,boolean played,String errorCode){
        recordResult(user,room,id,eventId,played,errorCode,true);
    }
    private void recordResult(HotHatUser user,String room,String id,String eventId,boolean played,String errorCode,boolean shared){
        MatchSession session=matches.open(room);
        MatchState s=session.state();requirePlayer(s,user.uid());
        if(eventId==null)throw ApiException.of("NEURO_GAME_ID_INVALID",400);
        Order o=query("WHERE id=? AND room_id=? AND (target_uid=? OR requester_uid=?)",
            validId(id),room,user.uid(),shared?user.uid():"").stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
        if(!Objects.equals(o.appliedEvent(),eventId)||o.game()!=s.getGameNumber()||o.applied()==null)
            throw ApiException.of("NEURO_GAME_NOT_APPLICABLE",409);
        log.info("NEURO_ACK order={} event={} role={} played={} code={} elapsedMs={} alreadyDone={}",o.id(),
            NeuroTrace.event(eventId),o.target().equals(user.uid())?"target":"requester",played,NeuroTrace.code(errorCode),
            Math.max(0,clock.millis()-o.applied()),o.played()!=null);
        if(o.played()!=null)return;
        if(shared && played){
            // The match row serializes both ACKs. Repeated requests cannot
            // count twice or complete an earlier attempt of the same order.
            String role=o.target().equals(user.uid())?"target":"requester";
            db.update("UPDATE neuro_game_order SET "+role+"_seen_event=? WHERE id=? AND applied_event_id=?",eventId,o.id(),eventId);
            Integer both=db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE id=? AND requester_seen_event=? AND target_seen_event=?",
                Integer.class,o.id(),eventId,eventId);
            if(!Integer.valueOf(1).equals(both))return;
        }
        String failure=played?null:(errorCode!=null&&errorCode.matches("[A-Z0-9_]{1,96}")?errorCode:"NEURO_PLAYBACK_UNKNOWN");
        int changed;
        if(played) changed=db.update("UPDATE neuro_game_order SET played_at=now(),playback_failure_code=NULL WHERE id=? AND applied_event_id=? AND played_at IS NULL",o.id(),eventId);
        else changed=db.update("UPDATE neuro_game_order SET applied_at=NULL,applied_event_id=NULL,playback_failure_code=? WHERE id=? AND applied_event_id=? AND played_at IS NULL",failure,o.id(),eventId);
        if(changed==1&&!played){
            var live=s.getRecentEvents().stream().filter(e->eventId.equals(e.id())&&"neuro_replacement".equals(e.type())).findFirst();
            if(live.isPresent()){
                var event=live.get();
                s.setRecentEvents(new ArrayList<>(s.getRecentEvents().stream().filter(e->!eventId.equals(e.id())).toList()));
                if(s.getLastEvent()!=null&&eventId.equals(s.getLastEvent().id()))s.setLastEvent(null);
                if(s.getLocks().replacementUntil()==event.createdAtMs()+event.durationMs())s.getLocks().setReplacementUntil(0);
                session.commit();
            }
        }
        if(changed==1)log.info("NEURO_GAME_TEST_PLAYBACK room={} game={} order={} event={} played={} deliveryMs={} failureCode={}",
            room,o.game(),o.id(),eventId,played,Math.max(0,clock.millis()-o.applied()),failure);
    }

    /** Post-match timing-only report for both real participants of the explicit mixed test.
     * No private scenario text, preview links, media or paid provider identifiers leave the owner. */
    @Transactional(readOnly=true)
    public List<Map<String,Object>> testReport(HotHatUser user,String room,int game){
        MatchState s=matches.read(room);
        if(!s.neuroTestRoom()||!s.isNeuroHuman(user.uid())
            ||s.getGameNumber()!=game||s.getPhase()!=MatchPhase.FINISHED)
            throw ApiException.of("NEURO_TEST_REPORT_UNAVAILABLE",403);
        List<String> keys=List.of("id","gameNumber","requesterUid","targetUid","targetName","preset","status",
            "createdAtMs","generationStartedAtMs","generationFinishedAtMs","generationElapsedMs",
            "captureStartedAtMs","captureFinishedAtMs","captureWaitingMs","captureElapsedMs","queueElapsedMs","processingElapsedMs","clientGenerationElapsedMs","applicationRequestedAtMs","appliedAtMs","deliveryElapsedMs","failureCode","playbackFailureCode","playbackAttempts","timeline");
        return query("WHERE room_id=? AND game_number=? AND test_order ORDER BY created_at",room,game)
            .stream().map(o->{
                Map<String,Object> source=view(o,null,o.requester());
                Map<String,Object> row=new LinkedHashMap<>();
                for(String key:keys)row.put(key,source.get(key));
                return row;
            }).toList();
    }

    @Transactional(readOnly=true)
    public List<Map<String,Object>> history(HotHatUser user){
        return query("WHERE requester_uid=? OR (target_uid=? AND state='ready') ORDER BY created_at DESC LIMIT 200",user.uid(),user.uid()).stream()
            .map(o->o.requester().equals(user.uid())?view(o,null,user.uid()):archiveCard(o,user.uid())).toList();
    }

    // Author and owner can review the submitted brief. Keep it out of target history.
    private Map<String,Object> archiveCard(Order o,String uid){
        var card=new LinkedHashMap<String,Object>();
        card.put("id",o.id());card.put("title",NeuroGamePreset.of(o.preset()).title());
        card.put("createdAtMs",o.created());card.put("targetName",o.targetName());
        if(uid.equals(o.requester())&&"custom".equals(o.preset())&&o.scenario()!=null)card.put("scenario",o.scenario());
        card.put("role",uid.equals(o.requester())?"requester":uid.equals(o.target())?"target":"owner");
        card.put("status",o.played()!=null?"applied":o.state());card.put("testOrder",o.testOrder());
        if(busy(o))card.put("delayed",clock.millis()-o.created()>=360000L);
        if(o.failure()!=null)card.put("failureCode",o.failure());
        return card;
    }
    public Map<String,Object> arsenal(HotHatUser user,boolean all,int offset){
        if(user.guest()||all&&!user.owner())throw ApiException.of("NEURO_GAME_FORBIDDEN",403);
        if(offset<0)throw ApiException.of("NEURO_GAME_PAGE_INVALID",400);
        List<Order> page=query("""
            WHERE (? OR requester_uid=? OR (target_uid=? AND state='ready'))
            ORDER BY created_at DESC,id DESC LIMIT 25 OFFSET ?
            """,all,user.uid(),user.uid(),offset);
        return Map.of("canViewAll",user.owner(),"more",page.size()>24,
            "items",page.stream().limit(24).map(o->{
                var card=archiveCard(o,user.uid());
                if(all&&user.owner()&&"custom".equals(o.preset())&&o.scenario()!=null)
                    card.put("scenario",o.scenario());
                return card;
            }).toList());
    }
}





