package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.hothat.common.livekit.LiveKitClient;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;
import ru.hothat.service.game.GameRules;
import ru.hothat.util.Json;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Start the paid agent from turnIntro (role choice), stop as soon as this
 * AI team leaves active/intro. Default OFF until a worker has been deployed
 * and explicit budget + owner configuration are in place.
 */
@Slf4j @Component @RequiredArgsConstructor
public class AiVoiceDispatchScheduler {
    private final GetterRoom rooms;
    private final AiVoiceUsageService usage;
    private final LiveKitClient livekit;
    private final ObjectMapper mapper;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong lastBlockedWarningMs = new AtomicLong(0L);

    @Value("${hot-hat.gpt-live.enabled:false}")
    private boolean featureEnabled;

    @Value("${hot-hat.gpt-live.dispatch-enabled:false}")
    private boolean dispatchEnabled;

    @Value("${hot-hat.gpt-live.worker-secret:}")
    private String workerSecret;

    /** Report configuration issues once at startup, not silently every 3 seconds.
     * No credentials, token values, or model prompts are logged.
     */
    @jakarta.annotation.PostConstruct
    void logConfiguration() {
        boolean ready=featureEnabled && dispatchEnabled
                && workerSecret!=null && workerSecret.length()>=32;
        if(ready) log.info("GPT-Live dispatcher READY: enabled=true, named dispatch, 180s cap");
        else log.warn("GPT-Live dispatcher DISABLED: featureEnabled={}, dispatchEnabled={}, workerSecretReady={}",
                featureEnabled,dispatchEnabled,workerSecret!=null && workerSecret.length()>=32);
    }

    @Scheduled(fixedDelay=1500,initialDelay=10000)
    public void reconcile() {
        if(!featureEnabled || !dispatchEnabled || workerSecret==null ||
                workerSecret.length()<32 || !running.compareAndSet(false,true))return;
        try {
            stopInactive();
            // No GPT worker is needed in a room until the AI's own team
            // becomes current. The bot's mic is silent for all other teams.
            List<Room> possible=new ArrayList<>();
            possible.addAll(rooms.getByPhase("turnIntro",100));
            possible.addAll(rooms.getByPhase("active",100));
            for(Room room:possible) {
                if(!eligible(room))continue;
                try { launch(room); }
                catch(RuntimeException e) {
                    log.warn("GPT-Live not dispatched room {}: {}",room.getId(),e.getMessage());
                }
            }
        } finally {running.set(false);}
    }

    private boolean eligible(Room room) {
        return validTable(room) && !Boolean.TRUE.equals(room.getGamePaused());
    }

    // LiveKit may briefly miss a participant during screen acknowledgement.
    // The agent suspends both streams on isPaused and resumes on the next
    // context. Never spawn during a pause or stop an existing session for it.
    private boolean validTable(Room room) {
        return room!=null && !room.isClosed() && !Boolean.TRUE.equals(room.getRanked())
                && room.getGameNumber()!=null && room.getGameNumber()>0
                && room.getCurrentTeamId()!=null;
    }

    private List<String> aiUidsForActiveTeam(Room room) {
        List<String> roster=GameRules.rosterForTeam(room,room.getCurrentTeamId());
        if(roster.size()!=2)return List.of();
        // Frozen match rosters MUST agree with the actual room seat records.
        // Never dispatch a bot from another team because currentTeamId or
        // room.teamRosters lagged behind a team swap.
        String activeTeam=room.getCurrentTeamId();
        List<RoomPlayer> seats=new ArrayList<>(2);
        for(String uid:roster){
            Optional<RoomPlayer> row=rooms.getPlayer(room.getId(),uid);
            if(row.isEmpty() || !Objects.equals(activeTeam,row.get().getTeamId())){
                log.warn("AI voice dispatch blocked: mismatched roster room={} team={}",
                        room.getId(),activeTeam);
                return List.of();
            }
            seats.add(row.get());
        }
        List<String> bots=roster.stream().filter(AiVoiceSeatPolicy::isAi).toList();
        if(bots.size()==2){
            // Two AI seats only if BOTH actual seats belong to current team.
            return bots;
        }
        if(bots.size()!=1)return List.of();
        String human=roster.stream().filter(uid->!uid.equals(bots.get(0))).findFirst().orElse("");
        RoomPlayer row=seats.get(roster.indexOf(human));
        if(human.startsWith("testbot-")) {
            // The test-bot has no microphone. LiveKit worker uses muted-input
            // mode and the existing test runner generates the simulated guess.
            boolean scripted=Boolean.TRUE.equals(room.getIsTestRoom())
                    && room.getTestBotIds()!=null && room.getTestBotIds().contains(human)
                    && Boolean.TRUE.equals(row.getIsTestBot());
            return scripted ? bots : List.of();
        }
        if(!AiVoiceSeatPolicy.isHuman(row))return List.of();
        return bots;
    }

    private String aiUidForActiveTeam(Room room) {
        List<String> ids=aiUidsForActiveTeam(room);
        return ids.isEmpty()?null:ids.get(0);
    }

    private void launch(Room room) {
        if (ru.hothat.game.domain.MatchState.waitingForScreens(room.getSabotageLocks(), System.currentTimeMillis())) return;
        List<String> bots=aiUidsForActiveTeam(room);
        if(bots.isEmpty())return;
        boolean duet=bots.size()==2;
        Map<String,Object> prior=Json.map(room.getLastTurn());
        String previousId=Json.str(prior.get("turnId"));
        String roundKey=room.getCurrentTeamId()+":"+
                (previousId.isBlank() ? "first" : previousId);
        // If a GPT-Live duet deadlocks and the worker reports it as FAILED,
        // permit ONE new paid session per bot this SAME turn, only if enough
        // seconds remain. The usual monthly budget / global concurrency
        // checks still apply. Never restart unrelated teams or human sessions.
        List<AiVoiceSession> turnSessions=duet ? usage.gameSessions(room.getId(),room.getGameNumber())
                .stream().filter(s->bots.contains(s.getBotUid())
                        && s.getTurnKey()!=null
                        && s.getTurnKey().startsWith(roundKey+":")).toList()
                : List.of();
        boolean stalledDuet=duet && turnSessions.stream().anyMatch(s->
                "finished".equals(s.getStatus()) ||
                "failed".equals(s.getStatus()) && List.of(
                        "DUET_DEADLOCK","DUET_OPENING_FAILED","DUET_OPENING_SILENT",
                        "DUET_DISPATCH_FAILED","DUET_PARTNER_UNAVAILABLE","WORKER_REPORT_TIMEOUT"
                ).contains(Objects.toString(s.getErrorCode(),"")));
        long deadline=GameRules.currentTurnDeadline(room);
        boolean enoughTime="turnIntro".equals(room.getPhase())
                || ("active".equals(room.getPhase())
                    && deadline>System.currentTimeMillis()+16000L);
        boolean oneRecovery=stalledDuet && enoughTime;
        if(duet){
            // Reserve BOTH seats and BOTH budget holds atomically BEFORE
            // dispatching either. Never start a lone paid worker when the
            // second worker would exceed the monthly cap.
            List<AiVoiceSession> current=usage.activeSessions().stream().filter(s->AiVoiceUsageService.sameTable(s,room.getId())&&!AwardVoices.award(s)&&!AiVoiceUsageService.social(s)).toList();
            if(!current.isEmpty()){
                // Both seats were already launched on a prior reconcile.
                if(current.size()==2 && current.stream().allMatch(s->
                        "game".equals(s.getMode()) && room.getId().equals(s.getRoomId())
                        && Objects.equals(room.getGameNumber(),s.getGameNumber())
                        && room.getCurrentTeamId().equals(s.getTeamId())
                        && bots.contains(s.getBotUid())))return;
                // A surviving seat can hold the channel forever after the other
                // worker has stopped. Remove only an original seat of THIS turn.
                if(oneRecovery && current.size()==1){
                    var survivor=current.get(0);
                    if("running".equals(survivor.getStatus()) && "game".equals(survivor.getMode())
                            && room.getId().equals(survivor.getRoomId())
                            && Objects.equals(room.getGameNumber(),survivor.getGameNumber())
                            && bots.contains(survivor.getBotUid())
                            && (roundKey+":"+survivor.getBotUid()).equals(survivor.getTurnKey())
                            && survivor.getLivekitDispatchId()!=null){
                        usage.beginStopping(survivor.getSessionId());
                        livekit.deleteAiDispatch(room.getId(),survivor.getLivekitDispatchId());
                        usage.dispatchRemoved(survivor.getSessionId());
                        return;
                    }
                }
                warnBlocked("GPT-Live duet dispatch deferred: other or incomplete voice session");
                return;
            }
            List<String> keys=bots.stream().map(botUid->
                    roundKey+":"+botUid+(oneRecovery ? ":recovery1" : "")).toList();
            List<AiVoiceSession> pair=usage.reserveDuo(
                    room.getId(),room.getGameNumber(),room.getCurrentTeamId(),bots,keys);
            List<AiVoiceSession> dispatched=new ArrayList<>(2);
            for(AiVoiceSession allocated:pair){
                if(!"pending".equals(allocated.getStatus()))continue;
                if(oneRecovery)
                    log.warn("GPT-Live bounded duet recovery room={} team={} bot={} attempt=1",
                            room.getId(),room.getCurrentTeamId(),allocated.getBotUid());
                try {
                    String metadata=mapper.writeValueAsString(Map.of(
                        "sessionId",allocated.getSessionId(),
                        "roomId",room.getId(),
                        "botUid",allocated.getBotUid(),
                        "teamId",room.getCurrentTeamId(),
                        "gameNumber",room.getGameNumber(),
                        "shouldGreet",usage.shouldGreet(
                                room.getId(),room.getGameNumber(),allocated.getBotUid(),
                                allocated.getSessionId()),
                        "maxSessionSeconds",180));
                    Map<String,Object> dispatch=livekit.createAiDispatch(room.getId(),metadata);
                    String dispatchId=Json.str(dispatch.get("id"));
                    if(dispatchId.isBlank())throw new IllegalStateException("Missing LiveKit dispatch ID");
                    usage.markDispatched(allocated.getSessionId(),dispatchId);
                    allocated.setLivekitDispatchId(dispatchId);
                    dispatched.add(allocated);
                    log.info("GPT-Live duet voice dispatched room={} team={} bot={} session={}",
                            room.getId(),room.getCurrentTeamId(),allocated.getBotUid(),
                            allocated.getSessionId());
                }catch(Exception error){
                    usage.failDispatch(allocated.getSessionId(),"DUET_DISPATCH_FAILED");
                    // The partner is already reserved but not running.
                    for(AiVoiceSession other:pair){
                        if(!other.getSessionId().equals(allocated.getSessionId())
                                && dispatched.stream().noneMatch(s->
                                    s.getSessionId().equals(other.getSessionId())))
                            usage.failDispatch(other.getSessionId(),"DUET_PARTNER_UNAVAILABLE");
                    }
                    // If the first dispatch succeeded but the second failed,
                    // stop the first immediately rather than paying for silence.
                    for(AiVoiceSession started:dispatched){
                        try {
                            livekit.deleteAiDispatch(room.getId(),
                                    started.getLivekitDispatchId());
                        }catch(RuntimeException stopError){
                            log.warn("GPT-Live orphaned duet dispatch stop failed: {}",
                                    stopError.getClass().getSimpleName());
                        }
                        usage.beginStopping(started.getSessionId());
                    }
                    log.warn("GPT-Live duet pairing failed room={} bot={} cause={}",
                            room.getId(),allocated.getBotUid(),
                            error.getClass().getSimpleName());
                    return;
                }
            }
            return;
        }

        // Non-duet human+AI and scripted-pair sessions remain single-agent.
        for(String botUid:bots){
            List<AiVoiceSession> active=usage.activeSessions().stream().filter(s->AiVoiceUsageService.sameTable(s,room.getId())&&!AwardVoices.award(s)&&!AiVoiceUsageService.social(s)).toList();
            boolean alreadyRunning=active.stream().anyMatch(s->
                    room.getId().equals(s.getRoomId())
                    && Objects.equals(room.getGameNumber(),s.getGameNumber())
                    && botUid.equals(s.getBotUid()));
            if(alreadyRunning)continue;
            if(!active.isEmpty()){
                warnBlocked("GPT-Live dispatch blocked room="+room.getId()
                        +" by existing voice session status="+active.get(0).getStatus());
                return;
            }
            AiVoiceSession allocated=usage.reserve(
                    room.getId(),room.getGameNumber(),room.getCurrentTeamId(),
                    botUid,roundKey);
            // A human+AI session that died before the end of this round
            // formerly kept its terminal unique key forever. One separately
            // budgeted retry is allowed, and never during the last 16 seconds.
            if(("failed".equals(allocated.getStatus()) || "finished".equals(allocated.getStatus())) && enoughTime){
                allocated=usage.reserve(room.getId(),room.getGameNumber(),
                    room.getCurrentTeamId(),botUid,roundKey+":recovery1");
                if("pending".equals(allocated.getStatus()))
                    log.warn("GPT-Live bounded solo recovery room={} team={} bot={}",
                        room.getId(),room.getCurrentTeamId(),botUid);
            }
            if(!"pending".equals(allocated.getStatus()))continue;
            try {
                String metadata=mapper.writeValueAsString(Map.of(
                    "sessionId",allocated.getSessionId(),
                    "roomId",room.getId(),
                    "botUid",botUid,
                    "teamId",room.getCurrentTeamId(),
                    "gameNumber",room.getGameNumber(),
                    "shouldGreet",usage.shouldGreet(
                            room.getId(),room.getGameNumber(),botUid,allocated.getSessionId()),
                    "maxSessionSeconds",180));
                Map<String,Object> dispatch=livekit.createAiDispatch(room.getId(),metadata);
                String dispatchId=Json.str(dispatch.get("id"));
                usage.markDispatched(allocated.getSessionId(),dispatchId);
                log.info("GPT-Live voice dispatched room={} game={} team={} bot={} session={}",
                        room.getId(),room.getGameNumber(),room.getCurrentTeamId(),
                        botUid,allocated.getSessionId());
            }catch(Exception error){
                usage.failDispatch(allocated.getSessionId(),"DISPATCH_FAILED");
                log.warn("GPT-Live explicit dispatch failed for room {} bot {}: {}",
                        room.getId(),botUid,error.getMessage());
            }
        }
    }

    private void warnBlocked(String message) {
        long now=System.currentTimeMillis();
        long previous=lastBlockedWarningMs.get();
        if(now-previous>30_000 && lastBlockedWarningMs.compareAndSet(previous,now))
            log.warn("{}",message);
    }

    private void stopInactive() {
        for (AiVoiceSession past : usage.overdueReports()) {
            usage.report(past.getSessionId(),past.getVoiceSeconds().doubleValue(),
                past.getBackendInputTokens(),past.getBackendOutputTokens(),true,"WORKER_REPORT_TIMEOUT");
        }
        var running=usage.activeSessions();
        Instant nowCheck=Instant.now();
        var silentRooms=running.stream().filter(s->"game".equals(s.getMode()) && "running".equals(s.getStatus()))
                .filter(s->s.getLastUsageAt()!=null ? s.getLastUsageAt().isBefore(nowCheck.minusSeconds(16))
                        : s.getStartedAt()!=null && s.getStartedAt().isBefore(nowCheck.minusSeconds(26)))
                .map(AiVoiceSession::getRoomId).collect(java.util.stream.Collectors.toSet());
        for(AiVoiceSession session:running){
            if("game".equals(session.getMode()) && silentRooms.contains(session.getRoomId())){
                usage.beginStopping(session.getSessionId());
                try{livekit.deleteAiDispatch(session.getRoomId(),session.getLivekitDispatchId());}
                catch(RuntimeException e){log.warn("Lost LiveKit dispatch {}",session.getSessionId());}
                usage.report(session.getSessionId(),session.getVoiceSeconds()==null?0:session.getVoiceSeconds().doubleValue(),
                        session.getBackendInputTokens(),session.getBackendOutputTokens(),true,"WORKER_REPORT_TIMEOUT");
                continue;
            }
            if(MeetingVoice.live(session))continue;
            Room room=rooms.getById(session.getRoomId()).orElse(null);
            if(AwardVoices.award(session)){
                long now=System.currentTimeMillis();
                if(room!=null&&!room.isClosed()&&"finished".equals(room.getPhase())
                        &&Objects.equals(room.getGameNumber(),session.getGameNumber())
                        &&AwardVoices.live(session,now))continue;
                usage.beginStopping(session.getSessionId());
                try{livekit.deleteAiDispatch(session.getRoomId(),session.getLivekitDispatchId());}
                catch(RuntimeException e){log.warn("End award dispatch session={}",session.getSessionId());}
                if(now>AwardVoices.until(session)+5000)
                    usage.report(session.getSessionId(),session.getVoiceSeconds().doubleValue(),
                            session.getBackendInputTokens(),session.getBackendOutputTokens(),true,"AWARDS_TIMEOUT");
                continue;
            }
            boolean smalltalk="smalltalk".equals(session.getMode());
            if(AiVoiceUsageService.social(session)){
                // A dropped process may never deliver a final bill. Keep its
                // reservation until settlement, but free the LiveKit seat.
                boolean stale=session.getLastUsageAt()==null
                        ? session.getCreatedAt().isBefore(nowCheck.minusSeconds(14))
                        : session.getLastUsageAt().isBefore(nowCheck.minusSeconds(16));
                if(stale || "stopping".equals(session.getStatus()) || room==null ||
                        Objects.equals(session.getTeamId(),room.getCurrentTeamId()) || "finished".equals(room.getPhase())){
                    usage.beginStopping(session.getSessionId());
                    try{
                        if(session.getLivekitDispatchId()!=null&&!session.getLivekitDispatchId().isBlank())
                            livekit.deleteAiDispatch(session.getRoomId(),session.getLivekitDispatchId());
                    }catch(RuntimeException e){
                        if(!(e instanceof ru.hothat.config.ApiException api && api.getStatus()==404)){
                            log.warn("Will retry partner dispatch cleanup {}",session.getSessionId());
                            continue;
                        }
                    }
                    usage.dispatchRemoved(session.getSessionId());
                    continue;
                }
            }
            boolean keep=smalltalk
                    ? room!=null && !room.isClosed()
                        && Objects.equals(session.getGameNumber(),room.getGameNumber())
                        && rooms.getPlayer(room.getId(),session.getBotUid()).isPresent()
                        && rooms.getPlayer(room.getId(),session.getSpeakerUid()).isPresent()
                        && (AiVoiceUsageService.social(session)
                          ? !"finished".equals(room.getPhase()) && !"setup".equals(room.getPhase())
                            && !Objects.equals(session.getTeamId(),room.getCurrentTeamId())
                            && rooms.getPlayer(room.getId(),session.getBotUid()).filter(p->Objects.equals(p.getTeamId(),session.getTeamId())).isPresent()
                            && rooms.getPlayer(room.getId(),session.getSpeakerUid()).filter(p->Objects.equals(p.getTeamId(),session.getTeamId())).isPresent()
                          : "setup".equals(room.getPhase()))
                    : validTable(room) && List.of("turnIntro","active").contains(room.getPhase())
                        && aiUidsForActiveTeam(room).contains(session.getBotUid())
                        && Objects.equals(session.getTeamId(),room.getCurrentTeamId())
                        && Objects.equals(session.getGameNumber(),room.getGameNumber());
            // Only the owner-only preparation job waits for a cold RVC
            // container before opening the paid reference analysis. A regular
            // match or conversation keeps the existing hard deadline.
            boolean preparation=smalltalk && session.getTurnKey()!=null
                    && session.getTurnKey().startsWith("smalltalk:prepare:");
            if (preparation && keep && !"setup".equals(room.getPhase())) keep=false;
            long deadline=preparation?300:205;
            boolean expired=session.getStartedAt()!=null
                    && session.getStartedAt().isBefore(Instant.now().minusSeconds(deadline));
            if(keep && !expired && !"stopping".equals(session.getStatus()))continue;
            if(!"stopping".equals(session.getStatus())){
                usage.beginStopping(session.getSessionId());
                String dispatch=session.getLivekitDispatchId();
                if(dispatch!=null && !dispatch.isBlank()) {
                    boolean removed=false;
                    try {
                        livekit.deleteAiDispatch(session.getRoomId(),dispatch);
                        removed=true;
                    } catch(RuntimeException e) {
                        // A closed RTC room can remove its dispatch first.
                        if(e instanceof ru.hothat.config.ApiException api && api.getStatus()==404)removed=true;
                        else log.warn("GPT-Live dispatch stop failed: {}",e.getMessage());
                    }
                    if(removed) {
                        usage.dispatchRemoved(session.getSessionId());
                        continue;
                    }
                }
            }
            // Worker normally finishes and reports actual usage. Avoid a
            // permanent lock if the worker crashed before reporting.
            if("stopping".equals(session.getStatus()) &&
                ((session.getLastUsageAt()!=null &&
                   session.getLastUsageAt().isBefore(Instant.now().minusSeconds(45)))
                 || (Objects.requireNonNullElse(session.getStartedAt(),session.getCreatedAt())
                     .isBefore(Instant.now().minusSeconds(deadline+35))))) {
                usage.report(session.getSessionId(),
                    session.getVoiceSeconds().doubleValue(),
                    session.getBackendInputTokens(),
                    session.getBackendOutputTokens(),true,"WORKER_REPORT_TIMEOUT");
            }
        }
    }
}

