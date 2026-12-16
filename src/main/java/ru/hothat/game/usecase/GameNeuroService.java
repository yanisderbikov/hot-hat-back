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
    private final JdbcTemplate db;
    private final MatchStore matches;
    private final SabotageEngine sabotage;
    private final NeuroReplacementPilotService pilot;
    private final ObjectStore storage;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Value("${NEURO_GAME_ENABLED:false}") private boolean enabled;
    @Value("${NEURO_GAME_MAX_ORDERS_PER_DAY:0}") private int maxOrdersPerDay;
    // Explicitly requested, manual-only mixed bot rehearsal; regular matches retain their gate.
    @Value("${NEURO_GAME_MIXED_TEST_ENABLED:true}") private boolean mixedTestEnabled;
    @Value("${NEURO_GAME_ESTIMATED_SECONDS:180}") private int estimateSeconds;

    private boolean normalEnabled(){return enabled && maxOrdersPerDay>0;}
    private boolean available(MatchState s){
        return pilot.gamePhotoReady() && (s.neuroTestRoom()?mixedTestEnabled:normalEnabled());
    }
    private void requireAvailable(MatchState s){if(!available(s))throw ApiException.of("NEURO_GAME_DISABLED",503);}
    private static String validId(String id) {
        try {return UUID.fromString(id).toString();} catch(Exception e){throw ApiException.of("NEURO_GAME_ID_INVALID",400);}
    }
    private static void requirePlayer(MatchState s,String uid){
        if(!s.neuroAllowed()||!s.getPhase().live()||!s.isPlayer(uid)||s.isTestBot(uid))
            throw ApiException.of("WEAPON_NOT_ELIGIBLE",403);
    }
    private record Order(String id,String room,int game,String requester,String target,String targetName,
                         String preset,String scenario,String reference,String mime,String state,long created,long updated,
                         boolean testOrder,Long started,Long finished,Long observedElapsed,
                         Long applied,String appliedEvent,Long played){}
    private static Long millis(Timestamp time){return time==null?null:time.getTime();}
    private List<Order> query(String clause,Object... args){
        return db.query("SELECT * FROM neuro_game_order "+clause,(rs,n)->new Order(
            rs.getString("id"),rs.getString("room_id"),rs.getInt("game_number"),rs.getString("requester_uid"),
            rs.getString("target_uid"),rs.getString("target_name"),rs.getString("preset"),rs.getString("scenario"),
            rs.getString("reference_key"),rs.getString("reference_mime"),rs.getString("state"),
            rs.getTimestamp("created_at").getTime(),rs.getTimestamp("updated_at").getTime(),
            rs.getBoolean("test_order"),millis(rs.getTimestamp("generation_started_at")),millis(rs.getTimestamp("generation_finished_at")),rs.getObject("client_generation_elapsed_ms",Long.class),
            rs.getTimestamp("applied_at")==null?null:rs.getTimestamp("applied_at").getTime(),
            rs.getString("applied_event_id"),rs.getTimestamp("played_at")==null?null:rs.getTimestamp("played_at").getTime()),args);
    }
    private Order owned(String uid,String id){
        return query("WHERE id=? AND requester_uid=?",validId(id),uid).stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
    }
    private boolean hasReference(MatchState s,String uid){
        return Boolean.TRUE.equals(db.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM neuro_game_reference WHERE room_id=? AND game_number=? AND player_uid=?)",
            Boolean.class,s.getRoomId(),s.getGameNumber(),uid));
    }
    private boolean busy(Order o){return List.of("queued","starting","processing").contains(o.state());}
    private boolean participantBusy(String uid){
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM neuro_game_order WHERE requester_uid=? AND state IN ('queued','starting','processing'))",Boolean.class,uid));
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
        out.put("clientGenerationElapsedMs",o.observedElapsed());
        out.put("testOrder",o.testOrder());
        out.put("generationStartedAtMs",o.started());
        Long finished=o.finished()!=null?o.finished():busy(o)?null:o.updated();
        out.put("generationFinishedAtMs",finished);
        out.put("generationElapsedMs",Math.max(0,(finished==null?clock.millis():finished)-o.created()));
        out.put("queueElapsedMs",o.started()==null?null:Math.max(0,o.started()-o.created()));
        out.put("processingElapsedMs",o.started()==null?null:Math.max(0,(finished==null?clock.millis():finished)-o.started()));
        // Durable stage times are already recorded by the photo/audio pipeline.
        // Return only its owner-authorized timeline, no provider URLs or raw request bodies.
        Map<String,Object> pilotStatus=Map.of();
        if(!"queued".equals(o.state())){
            try{pilotStatus=pilot.statusByJob(o.requester(),o.id());}
            catch(ResponseStatusException ignored){}
        }
        out.put("timeline",pilotStatus.getOrDefault("timeline",List.of()));
        out.put("failureCode",failureCode(pilotStatus));
        boolean same=s!=null && Objects.equals(s.getRoomId(),o.room()) && s.getGameNumber()==o.game() && s.getPhase().live();
        out.put("expired",!same && o.applied()==null);
        out.put("canApply",same && "ready".equals(o.state()) && o.applied()==null
            && SabotageEngine.canApplyNeuro(s,uid,o.target(),clock.millis()));
        if(busy(o)){
            String stage="Подготовка в очереди";
            Object x=pilotStatus.get("stage");if(x!=null)stage=String.valueOf(x);
            out.put("stage",stage);
            out.put("etaSeconds",Math.max(0,estimateSeconds-(clock.millis()-o.created())/1000));
        }
        return out;
    }

    @Transactional(readOnly=true)
    public Map<String,Object> panel(HotHatUser user,String room){
        MatchSession session=matches.readSession(room);MatchState s=session.state();
        requirePlayer(s,user.uid());
        List<Map<String,Object>> targets=new ArrayList<>();
        for(String uid:s.activeRoster()){
            if(s.isTestBot(uid)||uid.equals(user.uid()))continue;
            targets.add(Map.of("uid",uid,"name",s.nameOf(uid),"available",hasReference(s,uid)));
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
        panel.put("hasReference",hasReference(s,user.uid()));
        panel.put("remainingMs",TurnRules.remainingMs(s,clock.millis()));
        panel.put("active",s.getPhase()==MatchPhase.ACTIVE);panel.put("serverNowMs",clock.millis());
        return panel;
    }

    /** A player grants consent and enrolls ONLY their own camera + microphone. */
    public void enroll(HotHatUser user,String room,boolean consent,MultipartFile file) throws IOException {
        if(user.guest())throw ApiException.of("NEURO_GAME_ACCOUNT_REQUIRED",403);
        MatchState s=matches.read(room);requirePlayer(s,user.uid());requireAvailable(s);
        if(!consent)throw ApiException.of("NEURO_GAME_CONSENT_REQUIRED",400);
        String mime=Objects.toString(file.getContentType(),"").split(";")[0];
        if(file.isEmpty()||file.getSize()>16*1024*1024||!Set.of("video/mp4","video/webm").contains(mime))
            throw ApiException.of("NEURO_GAME_REFERENCE_INVALID",400);
        if(hasReference(s,user.uid()))return;
        String key="neuro-game/references/"+UUID.randomUUID()+(mime.equals("video/mp4")?".mp4":".webm");
        storage.put(key,file.getBytes(),mime);
        int inserted=db.update("INSERT INTO neuro_game_reference(room_id,game_number,player_uid,object_key,content_type) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
            room,s.getGameNumber(),user.uid(),key,mime);
        if(inserted==0)storage.delete(key);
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
        if(s.getPhase()!=MatchPhase.ACTIVE||s.isPaused()||s.activeRoster().contains(user.uid())
            ||target==null||!s.activeRoster().contains(target)||s.isTestBot(target))
            throw ApiException.of("NEURO_GAME_TARGET_INVALID",409);
        MatchPlayer player=session.player(user.uid());
        if(!testOrder && player.ammo("replacement")<=0)throw ApiException.of("NO_AMMO",409);
        if(participantBusy(user.uid()))throw ApiException.of("NEURO_GAME_BUSY",409);
        if(!testOrder){
            Integer count=db.queryForObject("SELECT count(*) FROM neuro_game_order WHERE NOT test_order AND created_at >= now()-interval '24 hours'",Integer.class);
            if(count!=null && count>=maxOrdersPerDay)throw ApiException.of("NEURO_GAME_BUDGET_LIMIT",409);
        }
        List<Map<String,Object>> refs=db.queryForList("SELECT object_key,content_type FROM neuro_game_reference WHERE room_id=? AND game_number=? AND player_uid=?",
                room,s.getGameNumber(),target);
        if(refs.isEmpty())throw ApiException.of("NEURO_GAME_TARGET_CONSENT_REQUIRED",409);
        db.update("INSERT INTO neuro_game_order(id,room_id,game_number,requester_uid,target_uid,target_name,preset,scenario,reference_key,reference_mime,state,test_order) VALUES (?,?,?,?,?,?,?,?,?,?,'queued',?)",
            id,room,s.getGameNumber(),user.uid(),target,s.nameOf(target),preset,scenario,refs.get(0).get("object_key"),refs.get(0).get("content_type"),testOrder);
        if(!testOrder)player.spend("replacement",1);
        session.commit();
        Order accepted=owned(user.uid(),id);
        if(testOrder)log.info("NEURO_GAME_TEST_ORDER room={} game={} order={} preset={} createdAtMs={}",
            room,accepted.game(),accepted.id(),accepted.preset(),accepted.created());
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
    private void finish(Order o,String result,Map<String,Object> status){
        Timestamp finished=terminalTime(status,result,clock.millis(),o.created());
        int updated=db.update("UPDATE neuro_game_order SET state=?,generation_finished_at=?,updated_at=now() WHERE id=? AND state IN ('starting','processing')",
            result,finished,o.id());
        if(updated==1&&o.testOrder()){
            Order saved=owned(o.requester(),o.id());
            log.info("NEURO_GAME_TEST_REPORT room={} game={} order={} preset={} status={} createdAtMs={} startedAtMs={} finishedAtMs={} generationMs={} queueMs={} processingMs={} failureCode={} timeline={}",
                saved.room(),saved.game(),saved.id(),saved.preset(),result,saved.created(),saved.started(),finished.getTime(),
                Math.max(0,finished.getTime()-saved.created()),
                saved.started()==null?null:Math.max(0,saved.started()-saved.created()),
                saved.started()==null?null:Math.max(0,finished.getTime()-saved.started()),failureCode(status),
                status.getOrDefault("timeline",List.of()));
        }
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
    @Scheduled(fixedDelay=5000)
    public void work(){
        db.update("UPDATE neuro_game_order SET applied_at=NULL,applied_event_id=NULL WHERE applied_at < now()-interval '17 seconds' AND played_at IS NULL");
        for(Order o:query("WHERE state IN ('starting','processing') ORDER BY created_at LIMIT 100")){
            try{
                Map<String,Object> status=pilot.statusByJob(o.requester(),o.id());
                String result=String.valueOf(status.get("status"));
                if(Set.of("ready","failed").contains(result))
                    finish(o,result,status);
                else if("starting".equals(o.state()))
                    db.update("UPDATE neuro_game_order SET state='processing',updated_at=now() WHERE id=? AND state='starting'",o.id());
            }catch(ResponseStatusException e){
                if(e.getStatusCode().value()==404 && clock.millis()-o.updated()>120000)
                    finish(o,"failed",Map.of());
            }
        }
        if(!pilot.gamePhotoReady())return;
        for(Order o:query("WHERE state='queued' AND ((test_order AND ?) OR (NOT test_order AND ?)) ORDER BY created_at LIMIT 4",mixedTestEnabled,normalEnabled())){
            if(db.update("UPDATE neuro_game_order SET state='starting',generation_started_at=now(),updated_at=now() WHERE id=? AND state='queued'",o.id())!=1)continue;
            try{
                byte[] reference=storage.get(o.reference());
                pilot.startGamePhotoNative(o.requester(),o.id(),o.preset(),o.scenario(),reference,o.mime());
                db.update("UPDATE neuro_game_order SET state='processing',updated_at=now() WHERE id=? AND state='starting'",o.id());
            }catch(Exception ex){
                // If a pilot job was persisted, reconcile it rather than
                // sending another request or losing an already paid video.
                try{pilot.statusByJob(o.requester(),o.id());}
                catch(ResponseStatusException e){if(e.getStatusCode().value()==404)
                    finish(o,"failed",Map.of());}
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
        SabotageEvent event=sabotage.fireNeuro(s,session.player(user.uid()),o.id(),o.target());
        if(db.update("UPDATE neuro_game_order SET applied_at=now(),applied_event_id=? WHERE id=? AND state='ready' AND applied_at IS NULL",event.id(),o.id())!=1)
            throw ApiException.of("NEURO_GAME_ALREADY_USED",409);
        session.commit();events.publishEvent(new MatchEvents.SabotageApplied(room,event));
        Order applied=owned(user.uid(),id);
        if(applied.testOrder())log.info("NEURO_GAME_TEST_APPLY room={} game={} order={} event={} appliedAtMs={}",
            room,applied.game(),applied.id(),event.id(),applied.applied());
        return view(applied,s,user.uid());
    }

    /** Author only. No public URL or media is included in a preparation event. */
    public byte[] preview(HotHatUser user,String id){
        Order o=owned(user.uid(),id);if(!"ready".equals(o.state()))throw ApiException.of("NEURO_GAME_NOT_READY",409);
        return pilot.gamePhotoVideo(o.requester(),o.id());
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
    public void playbackResult(HotHatUser user,String room,String id,String eventId,boolean played){
        MatchSession session=matches.open(room);
        MatchState s=session.state();requirePlayer(s,user.uid());
        if(eventId==null)throw ApiException.of("NEURO_GAME_ID_INVALID",400);
        Order o=query("WHERE id=? AND room_id=? AND target_uid=?",validId(id),room,user.uid()).stream().findFirst()
            .orElseThrow(()->ApiException.of("NEURO_GAME_NOT_FOUND",404));
        if(!Objects.equals(o.appliedEvent(),eventId)||o.game()!=s.getGameNumber()||o.applied()==null)
            throw ApiException.of("NEURO_GAME_NOT_APPLICABLE",409);
        if(o.played()!=null)return;
        int changed;
        if(played) changed=db.update("UPDATE neuro_game_order SET played_at=now() WHERE id=? AND applied_event_id=? AND played_at IS NULL",o.id(),eventId);
        else changed=db.update("UPDATE neuro_game_order SET applied_at=NULL,applied_event_id=NULL WHERE id=? AND applied_event_id=? AND played_at IS NULL",o.id(),eventId);
        if(changed==1&&o.testOrder())log.info("NEURO_GAME_TEST_PLAYBACK room={} game={} order={} event={} played={} deliveryMs={}",
            room,o.game(),o.id(),eventId,played,Math.max(0,clock.millis()-o.applied()));
    }

    /** Post-match timing-only report for both real participants of the explicit mixed test.
     * No private scenario text, preview links, media or paid provider identifiers leave the owner. */
    @Transactional(readOnly=true)
    public List<Map<String,Object>> testReport(HotHatUser user,String room,int game){
        MatchState s=matches.read(room);
        if(!s.neuroTestRoom()||!s.isPlayer(user.uid())||s.isTestBot(user.uid())
            ||s.getGameNumber()!=game||s.getPhase()!=MatchPhase.FINISHED)
            throw ApiException.of("NEURO_TEST_REPORT_UNAVAILABLE",403);
        List<String> keys=List.of("id","gameNumber","requesterUid","targetUid","targetName","preset","status",
            "createdAtMs","generationStartedAtMs","generationFinishedAtMs","generationElapsedMs",
            "queueElapsedMs","processingElapsedMs","clientGenerationElapsedMs","applicationRequestedAtMs","appliedAtMs","deliveryElapsedMs","failureCode","timeline");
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
        return query("WHERE requester_uid=? ORDER BY created_at DESC LIMIT 200",user.uid()).stream()
            .map(o->view(o,null,user.uid())).toList();
    }
}


