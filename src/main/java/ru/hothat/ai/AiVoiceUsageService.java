package ru.hothat.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Bill estimate, bounded allocation and history (the OpenAI model's true
 * invoice is owned by LiveKit; this is an explicitly labelled estimate).
 * No transcript/audio/secret word is persisted here.
 */
@Service @RequiredArgsConstructor
public class AiVoiceUsageService {
    // Fail closed for legacy sessions with no room. A meeting or a different
    // table cannot reserve this table's microphone. Accounting stays global.
    static boolean sameTable(AiVoiceSession s,String room){
        return s.getRoomId()==null || s.getRoomId().isBlank() || s.getRoomId().equals(room);
    }
    static boolean social(AiVoiceSession s){
        return "smalltalk".equals(s.getMode()) && tableKey(s.getTurnKey());
    }
    private static boolean tableKey(String key){return key!=null && key.startsWith("smalltalk:table:");}

    private static final BigDecimal ZERO=BigDecimal.ZERO;
    private static final BigDecimal VOICE_USD_PER_SECOND=new BigDecimal("0.000833333333");
    // A session is capped at 180s: at $0.000833/s that is $0.15 of voice.
    // Reserve $0.20 with a buffer, rather than $0.50 (10x a 60s turn),
    // without changing the operator's actual monthly spend ceiling.
    private static final BigDecimal SESSION_RESERVATION_USD=new BigDecimal("0.20");

    private final AiVoiceSessionRepository sessions;

    @Value("${HOT_HAT_GPT_LIVE_MONTHLY_BUDGET_USD:${hot-hat.gpt-live.monthly-budget-usd:5.00}}")
    private BigDecimal monthlyBudget;

    @jakarta.annotation.PostConstruct
    void reportBudget() {
        org.slf4j.LoggerFactory.getLogger(AiVoiceUsageService.class)
            .info("GPT-Live monthly internal budget USD {}",monthlyBudget);
    }
    @Value("${hot-hat.gpt-live.input-usd-per-million:0}")
    private BigDecimal inputRate;
    @Value("${hot-hat.gpt-live.output-usd-per-million:0}")
    private BigDecimal outputRate;

    public static Instant monthStart(Instant time){
        ZonedDateTime day=time.atZone(ZoneOffset.UTC);
        return day.withDayOfMonth(1).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private BigDecimal cost(AiVoiceSession s){
        BigDecimal voice=s.getVoiceSeconds().multiply(VOICE_USD_PER_SECOND);
        BigDecimal input=BigDecimal.valueOf(s.getBackendInputTokens())
                .multiply(inputRate).divide(BigDecimal.valueOf(1_000_000),9,RoundingMode.HALF_UP);
        BigDecimal output=BigDecimal.valueOf(s.getBackendOutputTokens())
                .multiply(outputRate).divide(BigDecimal.valueOf(1_000_000),9,RoundingMode.HALF_UP);
        return voice.add(input).add(output).setScale(6,RoundingMode.HALF_UP);
    }

    private boolean pending(AiVoiceSession s){
        return "pending".equals(s.getStatus()) || "running".equals(s.getStatus())
                || "stopping".equals(s.getStatus()) || "settling".equals(s.getStatus());
    }

    private List<AiVoiceSession> monthRows(){
        return sessions.findByCreatedAtGreaterThanEqualOrderByCreatedAtDesc(monthStart(Instant.now()));
    }

    private BigDecimal reservedPlusSpent(List<AiVoiceSession> rows){
        return rows.stream().map(s->s.getEstimatedCostUsd().add(
                pending(s)?SESSION_RESERVATION_USD:ZERO))
                .reduce(ZERO,BigDecimal::add);
    }

    public Map<String,Object> budget(){
        List<AiVoiceSession> rows=monthRows();
        BigDecimal spent=rows.stream().map(AiVoiceSession::getEstimatedCostUsd)
                .reduce(ZERO,BigDecimal::add);
        BigDecimal reserved=reservedPlusSpent(rows).subtract(spent);
        BigDecimal remaining=monthlyBudget.subtract(spent).subtract(reserved).max(ZERO);
        return Map.of("month",monthStart(Instant.now()).toString(),
                "budgetUsd",monthlyBudget,"estimatedSpentUsd",spent,
                "reservedUsd",reserved,"estimatedRemainingUsd",remaining,
                "isEstimate",true,"providerBalanceVerified",false,
                "unpricedBackendTokens",inputRate.signum()==0 || outputRate.signum()==0);
    }

    @Transactional
    public AiVoiceSession reserve(String roomId,int gameNumber,String teamId,String botUid,String turnKey) {
        return reserve(roomId,gameNumber,teamId,botUid,turnKey,null);
    }

    @Transactional
    public AiVoiceSession reserve(String roomId,int gameNumber,String teamId,String botUid,String turnKey,String ownerSpeakerUid) {
        return reserve(roomId,gameNumber,teamId,botUid,turnKey,ownerSpeakerUid,false);
    }

    /**
     * One active gameplay seat per room. A validated
     * AI-only team may launch a second simultaneous agent.
     * Retain the same monthly budget reservation for EACH agent.
     */
    @Transactional
    public synchronized AiVoiceSession reserve(String roomId,int gameNumber,String teamId,
                String botUid,String turnKey,String ownerSpeakerUid,boolean ownerAiDuo) {
        Optional<AiVoiceSession> existing=sessions.findByRoomIdAndGameNumberAndTurnKey(roomId,gameNumber,turnKey);
        if(existing.isPresent())return existing.get();
        List<AiVoiceSession> rows=monthRows();
        List<AiVoiceSession> running=activeSessions().stream().filter(s->sameTable(s,roomId)&&!AwardVoices.award(s))
                .filter(s->roomId.equals(s.getRoomId()) && (tableKey(turnKey) || social(s))
                        ? botUid.equals(s.getBotUid()) : true).toList();
        boolean secondForDuo=ownerAiDuo && ownerSpeakerUid==null && running.size()==1
            && "game".equals(running.get(0).getMode())
            && !"stopping".equals(running.get(0).getStatus())
            && roomId.equals(running.get(0).getRoomId())
            && teamId.equals(running.get(0).getTeamId())
            && gameNumber==running.get(0).getGameNumber()
            && !botUid.equals(running.get(0).getBotUid());
        if(!running.isEmpty() && !secondForDuo)
            throw ApiException.of("AI_VOICE_SESSION_ALREADY_RUNNING",409);
        if(reservedPlusSpent(rows).add(SESSION_RESERVATION_USD).compareTo(monthlyBudget)>0)
            throw ApiException.of("AI_MONTHLY_BUDGET_EXHAUSTED",402);
        AiVoiceSession session=AiVoiceSession.builder()
                .sessionId("ai_"+UUID.randomUUID().toString().replace("-",""))
                .roomId(roomId).gameNumber(gameNumber).teamId(teamId)
                .botUid(botUid).turnKey(turnKey)
                .mode(ownerSpeakerUid==null?"game":"smalltalk").speakerUid(ownerSpeakerUid)
                .status("pending").createdAt(Instant.now()).build();
        return sessions.save(session);
    }

    /**
     * Reserve an owner-only AI duet AS A PAIR before dispatching EITHER agent.
     *
     * Previously the scheduler reserved and launched bot #1, then discovered
     * that bot #2 exceeded the monthly cap. The first paid worker had no
     * teammate and died after a 12-second wait, with no way to play.
     *
     * One synchronized, transactional check books both independent cost
     * reservations or neither. This method never bypasses the monthly cap.
     */
    @Transactional
    public synchronized List<AiVoiceSession> reserveDuo(
            String roomId,int gameNumber,String teamId,
            List<String> botUids,List<String> turnKeys) {
        if(botUids==null || turnKeys==null || botUids.size()!=2 || turnKeys.size()!=2
                || botUids.get(0)==null || botUids.get(1)==null
                || Objects.equals(botUids.get(0),botUids.get(1))
                || Objects.equals(turnKeys.get(0),turnKeys.get(1)))
            throw ApiException.of("AI_DUET_PAIR_INVALID",400);
        List<Optional<AiVoiceSession>> prior=new ArrayList<>(2);
        for(String key:turnKeys)
            prior.add(sessions.findByRoomIdAndGameNumberAndTurnKey(
                    roomId,gameNumber,key));
        if(prior.get(0).isPresent() && prior.get(1).isPresent())
            return List.of(prior.get(0).get(),prior.get(1).get());
        if(prior.get(0).isPresent() || prior.get(1).isPresent())
            throw ApiException.of("AI_DUET_PAIR_INCOMPLETE",409);
        if(activeSessions().stream().anyMatch(s->sameTable(s,roomId)&&!AwardVoices.award(s) && !(social(s) && roomId.equals(s.getRoomId()) && !botUids.contains(s.getBotUid()))))
            throw ApiException.of("AI_VOICE_SESSION_ALREADY_RUNNING",409);
        BigDecimal pairHold=SESSION_RESERVATION_USD.multiply(BigDecimal.valueOf(2));
        if(reservedPlusSpent(monthRows()).add(pairHold).compareTo(monthlyBudget)>0)
            throw ApiException.of("AI_MONTHLY_BUDGET_EXHAUSTED",402);
        List<AiVoiceSession> result=new ArrayList<>(2);
        for(int i=0;i<2;i++){
            AiVoiceSession session=AiVoiceSession.builder()
                    .sessionId("ai_"+UUID.randomUUID().toString().replace("-",""))
                    .roomId(roomId).gameNumber(gameNumber).teamId(teamId)
                    .botUid(botUids.get(i)).turnKey(turnKeys.get(i))
                    .mode("game").status("pending").createdAt(Instant.now())
                    .build();
            result.add(sessions.save(session));
        }
        return List.copyOf(result);
    }

    @Transactional
    public void markDispatched(String id,String dispatchId){
        AiVoiceSession s=sessions.findOneBySessionId(id)
                .orElseThrow(()->ApiException.of("AI_SESSION_NOT_FOUND",404));
        if(!"pending".equals(s.getStatus()))return;
        s.setLivekitDispatchId(dispatchId);
        s.setStatus("running");
        s.setStartedAt(Instant.now());
        sessions.save(s);
    }

    @Transactional
    public void beginStopping(String id) {
        sessions.findOneBySessionId(id).ifPresent(s -> {
            if (List.of("running","pending").contains(s.getStatus())) {
                s.setStatus("stopping");
                sessions.save(s);
            }
        });
    }

    // LiveKit has acknowledged removal. Keep the budget hold and allow the
    // final usage callback, but never block another turn waiting for billing.
    @Transactional
    public void dispatchRemoved(String id) {
        sessions.findOneBySessionId(id).ifPresent(s -> {
            if ("stopping".equals(s.getStatus())) {
                s.setStatus("settling");
                sessions.save(s);
            }
        });
    }

    public List<AiVoiceSession> overdueReports() {
        Instant cutoff=Instant.now().minusSeconds(300);
        return sessions.findByStatusIn(List.of("settling")).stream()
            .filter(s->s.getCreatedAt().isBefore(cutoff)).toList();
    }

    @Transactional
    public void failDispatch(String id, String reason) {
        sessions.findOneBySessionId(id).ifPresent(s -> {
            if ("pending".equals(s.getStatus())) {
                s.setStatus("failed");
                s.setFinishedAt(Instant.now());
                s.setErrorCode(reason.length()>120?reason.substring(0,120):reason);
                sessions.save(s);
            }
        });
    }

    public List<AiVoiceSession> awards(String room,int number){
        return sessions.findByRoomIdAndGameNumberOrderByCreatedAtDesc(room,number).stream()
                .filter(AwardVoices::award).sorted(Comparator.comparing(AiVoiceSession::getBotUid)).toList();
    }
    @Transactional
    public synchronized List<AiVoiceSession> reserveAwards(String room,int number,Map<String,String> seats,String speaker){
        if(seats.isEmpty()||seats.size()>AiVoiceSeatPolicy.MAX_AI_PER_ROOM||
                !seats.keySet().stream().allMatch(AiVoiceSeatPolicy::isAi))
            throw ApiException.of("AI_AWARDS_INVALID",400);
        if(!awards(room,number).isEmpty())return List.of();
        if(reservedPlusSpent(monthRows()).add(SESSION_RESERVATION_USD.multiply(BigDecimal.valueOf(seats.size())))
                .compareTo(monthlyBudget)>0)throw ApiException.of("AI_MONTHLY_BUDGET_EXHAUSTED",402);
        Instant epoch=Instant.now();
        List<AiVoiceSession> rows=new ArrayList<>();
        seats.forEach((bot,team)->rows.add(AiVoiceSession.builder()
                .sessionId("ai_"+UUID.randomUUID().toString().replace("-",""))
                .roomId(room).gameNumber(number).teamId(team).botUid(bot).speakerUid(speaker)
                .turnKey(AwardVoices.PREFIX+bot).mode("smalltalk").status("pending").createdAt(epoch).build()));
        return sessions.saveAllAndFlush(rows);
    }
    public List<AiVoiceSession> activeSessions() {
        return sessions.findByStatusIn(List.of("pending","running","stopping"));
    }

    /** A new model process is created on every turn; this durable game-scoped
     * check ensures Rublisha greets at most once across the whole match.
     * Failed dispatches did not reach the voice provider and do not count.
     */
    public boolean shouldGreet(String roomId,int gameNumber,String currentSessionId) {
        return shouldGreet(roomId,gameNumber,null,currentSessionId);
    }

    /** A greeting is remembered PER PERSONA, not per room: five characters
     * each introduce themselves once in a game, irrespective of session restarts.
     */
    public boolean shouldGreet(String roomId,int gameNumber,String botUid,String currentSessionId) {
        return sessions.findByRoomIdAndGameNumberOrderByCreatedAtDesc(roomId,gameNumber).stream()
                .noneMatch(s -> !Objects.equals(currentSessionId,s.getSessionId())
                        && (botUid==null || Objects.equals(botUid,s.getBotUid()))
                        && (s.getTurnKey()==null||!s.getTurnKey().startsWith("smalltalk:prepare:"))
                        && s.getStartedAt()!=null);
    }

    @Transactional
    public Map<String,Object> report(String id,double seconds,long input,long output,boolean finished,String errorCode){
        AiVoiceSession s=sessions.findOneBySessionId(id)
                .orElseThrow(()->ApiException.of("AI_SESSION_NOT_FOUND",404));
        if(!"finished".equals(s.getStatus()) && !"failed".equals(s.getStatus())){
            BigDecimal time=BigDecimal.valueOf(Math.max(0,Math.min(180.0,seconds)));
            s.setVoiceSeconds(s.getVoiceSeconds().max(time));
            s.setBackendInputTokens(Math.max(s.getBackendInputTokens(),Math.max(0,input)));
            s.setBackendOutputTokens(Math.max(s.getBackendOutputTokens(),Math.max(0,output)));
            s.setEstimatedCostUsd(cost(s));
            s.setLastUsageAt(Instant.now());
            if(finished){
                s.setStatus(errorCode==null || errorCode.isBlank()?"finished":"failed");
                s.setFinishedAt(Instant.now());
                s.setErrorCode(errorCode==null?null:errorCode.substring(0,Math.min(120,errorCode.length())));
            }
            sessions.save(s);
        }
        return summary(s);
    }

    public Optional<AiVoiceSession> byId(String id){return sessions.findById(id);}

    /** Read-only for a bounded OWNER duet recovery after a failed voice
     * generation. Never revive a human session or an old game's turn.
     */
    @Transactional(readOnly=true)
    public List<AiVoiceSession> gameSessions(String roomId,int gameNumber){
        return sessions.findByRoomIdAndGameNumberOrderByCreatedAtDesc(roomId,gameNumber)
                .stream().filter(s->"game".equals(s.getMode())).toList();
    }

    public Map<String,Object> summary(AiVoiceSession s){
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("sessionId",s.getSessionId());m.put("roomId",s.getRoomId());
        m.put("gameNumber",s.getGameNumber());m.put("teamId",s.getTeamId());
        m.put("botUid",s.getBotUid());m.put("status",s.getStatus());
        m.put("mode",s.getMode());
        m.put("voiceSeconds",s.getVoiceSeconds());
        m.put("backendInputTokens",s.getBackendInputTokens());
        m.put("backendOutputTokens",s.getBackendOutputTokens());
        m.put("estimatedCostUsd",s.getEstimatedCostUsd());
        m.put("createdAt",s.getCreatedAt());
        m.put("finishedAt",s.getFinishedAt());
        m.put("isEstimate",true);
        return m;
    }

    @Transactional(readOnly=true)
    public Map<String,Object> ownerHistory(HotHatUser user){
        if(user==null || !user.owner())throw ApiException.of("AI_OWNER_ONLY",403);
        List<AiVoiceSession> all=sessions.findTop500ByOrderByCreatedAtDesc();
        Map<String,List<AiVoiceSession>> games=all.stream().collect(Collectors.groupingBy(
            s->s.getRoomId()+":"+s.getGameNumber(),LinkedHashMap::new,Collectors.toList()));
        List<Map<String,Object>> history=new ArrayList<>();
        games.forEach((id,rows)->{
            Map<String,Object> game=new LinkedHashMap<>();
            game.put("roomId",rows.get(0).getRoomId());
            game.put("gameNumber",rows.get(0).getGameNumber());
            game.put("createdAt",rows.get(0).getCreatedAt());
            game.put("voiceSeconds",rows.stream().map(AiVoiceSession::getVoiceSeconds).reduce(ZERO,BigDecimal::add));
            game.put("estimatedCostUsd",rows.stream().map(AiVoiceSession::getEstimatedCostUsd).reduce(ZERO,BigDecimal::add));
            game.put("sessions",rows.stream().map(this::summary).toList());
            history.add(game);
        });
        return Map.of("budget",budget(),"games",history,"isEstimate",true);
    }

    @Transactional(readOnly=true)
    public Map<String,Object> ownerGame(HotHatUser user,String roomId,int gameNumber){
        if(user==null || !user.owner())throw ApiException.of("AI_OWNER_ONLY",403);
        List<AiVoiceSession> rows=sessions.findByRoomIdAndGameNumberOrderByCreatedAtDesc(roomId,gameNumber);
        BigDecimal sum=rows.stream().map(AiVoiceSession::getEstimatedCostUsd)
                .reduce(ZERO,BigDecimal::add);
        return Map.of("roomId",roomId,"gameNumber",gameNumber,
                "estimatedCostUsd",sum,"sessions",rows.stream().map(this::summary).toList(),
                "budget",budget(),"isEstimate",true);
    }
}
