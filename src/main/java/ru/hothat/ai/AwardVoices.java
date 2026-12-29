package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.hothat.common.livekit.LiveKitClient;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.store.MatchStore;
import ru.hothat.repository.GetterRoom;
import java.util.*;
import ru.hothat.ai.AwardVoiceController.AwardBot;
import ru.hothat.ai.AwardVoiceController.AwardStatus;
import java.util.concurrent.ConcurrentHashMap;

/** One paid minute per match. Session rows survive refresh, host changes and worker restarts. */
@Service @Slf4j @RequiredArgsConstructor
public class AwardVoices {
    private final GetterRoom rooms;
    private final MatchStore matches;
    private final AiVoiceUsageService usage;
    private final LiveKitClient livekit;
    private final ObjectMapper mapper;
    @Value("${hot-hat.gpt-live.enabled:false}") private boolean enabled;
    @Value("${hot-hat.gpt-live.dispatch-enabled:false}") private boolean dispatch;
    @Value("${hot-hat.gpt-live.worker-secret:}") private String secret;

    static final String PREFIX="smalltalk:awards:";
    static boolean award(AiVoiceSession s){
        return "smalltalk".equals(s.getMode()) && s.getTurnKey()!=null && s.getTurnKey().startsWith(PREFIX);
    }
    static long until(AiVoiceSession s){return s.getCreatedAt().toEpochMilli()+60000L;}
    static boolean live(AiVoiceSession s,long now){
        return award(s)&&List.of("pending","running").contains(s.getStatus())&&now<until(s);
    }

    static boolean mayStop(MatchState game,String host,String player,String bot){
        if(!game.isPlayer(player)||game.isTestBot(player)||!AiVoiceSeatPolicy.isAi(bot))return false;
        for(var team:game.getRosters().values())if(team.contains(bot)){
            return team.stream().anyMatch(id->human(id)&&!game.isTestBot(id)) ? team.contains(player)&&human(player) : player.equals(host);
        }
        return false;
    }
    static boolean human(String id){return !AiVoiceSeatPolicy.isAi(id)&&!id.startsWith("testbot-");}
    static List<Map<String,Object>> scoreboard(MatchState g,List<ru.hothat.model.room.RoomTeam> teams){
        var rows=new ArrayList<Map<String,Object>>();
        for(var t:teams){
            var roster=g.rosterOf(t.getTeamId());
            if(roster.isEmpty())continue;
            int score=Objects.requireNonNullElse(t.getScore(),0);
            long place=1+teams.stream().filter(other->!g.rosterOf(other.getTeamId()).isEmpty()
                    &&Objects.requireNonNullElse(other.getScore(),0)>score).count();
            rows.add(Map.of("team",Objects.toString(t.getName(),"Команда"),"score",score,"place",place,
                    "members",roster.stream().map(id->Map.of("name",g.nameOf(id),"ai",AiVoiceSeatPolicy.isAi(id))).toList()));
        }
        return rows;
    }

    // UI sends only the numbered match and (on stop) the requested seat.
    // Never accept a roster, score, role or deadline supplied by the browser.
    synchronized AwardStatus controls(HotHatUser user,String id,int number,boolean start,String stop){
        var room=rooms.getById(id).orElseThrow(()->ApiException.of("ROOM_NOT_FOUND",404));
        if(room.isClosed()||!"finished".equals(room.getPhase())||!Objects.equals(number,room.getGameNumber())||number<=0)
            throw ApiException.of("AI_AWARDS_ENDED",409);
        var g=matches.read(id);
        if(g.isRanked()||g.getGameNumber()!=number||g.getPhase()!=MatchPhase.FINISHED||
                user==null||!g.isPlayer(user.uid())||!human(user.uid())||
                !rooms.getPlayer(id,user.uid()).map(AiVoiceSeatPolicy::isHuman).orElse(false))
            throw ApiException.of("AI_AWARDS_PLAYER_ONLY",403);
        var rows=usage.awards(id,number);
        if(stop!=null){
            if(!mayStop(g,room.getCreatedBy(),user.uid(),stop))throw ApiException.of("AI_AWARDS_WRONG_TEAM",403);
            for(var s:rows)if(stop.equals(s.getBotUid())&&live(s,System.currentTimeMillis())){
                usage.beginStopping(s.getSessionId());
                try{livekit.deleteAiDispatch(id,s.getLivekitDispatchId());}
                catch(RuntimeException e){log.warn("Award stop deferred session={}",s.getSessionId());}
            }
            rows=usage.awards(id,number);
        }
        if(start&&rows.isEmpty()&&enabled&&dispatch&&secret!=null&&secret.length()>=32){
            var seats=new LinkedHashMap<String,String>();
            for(var entry:g.getRosters().entrySet())for(var uid:entry.getValue())
                if(AiVoiceSeatPolicy.isAi(uid)&&rooms.getPlayer(id,uid).filter(p->Boolean.TRUE.equals(p.getIsTestBot())
                        &&entry.getKey().equals(p.getTeamId())).isPresent())seats.put(uid,entry.getKey());
            if(!seats.isEmpty()){
                // Wait for the last turn's LiveKit identities to leave before reusing them.
                if(usage.activeSessions().stream().anyMatch(s->!award(s)&&id.equals(s.getRoomId())))
                    return new AwardStatus(true,0,List.of());
                var reserved=usage.reserveAwards(id,number,seats,user.uid());
                for(var s:reserved){
                    try{
                        String metadata=mapper.writeValueAsString(Map.of("sessionId",s.getSessionId(),"roomId",id,
                            "gameNumber",number,"botUid",s.getBotUid(),"mode","awards","maxSessionSeconds",60));
                        String did=Objects.toString(livekit.createAiDispatch(id,metadata).get("id"),"");
                        if(did.isBlank())throw new IllegalStateException("Empty dispatch");
                        usage.markDispatched(s.getSessionId(),did);
                    }catch(Exception e){
                        usage.failDispatch(s.getSessionId(),"AWARDS_DISPATCH_FAILED");
                        log.warn("Award dispatch failed session={} type={}",s.getSessionId(),e.getClass().getSimpleName());
                    }
                }
                rows=usage.awards(id,number);
            }
        }
        long now=System.currentTimeMillis();
        return new AwardStatus(false,rows.stream().mapToLong(AwardVoices::until).max().orElse(0),
                rows.stream().filter(s->live(s,now)).map(s->new AwardBot(s.getBotUid(),
                g.nameOf(s.getBotUid()),mayStop(g,room.getCreatedBy(),user.uid(),s.getBotUid()))).toList());
    }

    // One speaker lease per room. No conversation transcripts travel to the game API.
    private final Map<String,Floor> floors=new ConcurrentHashMap<>();
    static final class Floor {
        volatile long expires;
        long until,quiet;
        String seat="";
        final Set<String> done=new HashSet<>();
        synchronized boolean take(String bot,String kind,long now,long deadline){
            return take(bot,kind,now,deadline,5);
        }
        synchronized boolean take(String bot,String kind,long now,long deadline,int count){
            expires=deadline;
            if(now>=deadline)return false;
            if("release".equals(kind)){
                if(seat.equals(bot)){seat="";until=0;quiet=now+380;}
                return false;
            }
            if("hold".equals(kind)){
                if(!seat.equals(bot)||until<=now)return false;
                until=Math.min(deadline,now+1900);return true;
            }
            if(now<until||now<quiet)return false;
            long left=deadline-now;
            long window=1500+3000L*Math.min(5,Math.max(1,count));
            if("bye".equals(kind)){
                if(left>window||!done.add("bye:"+bot))return false;
            }else{
                if(left<=window)return false;
                if("named".equals(kind)){
                    // Explicit follow-up, still subject to the shared quiet interval.
                }else if("reply".equals(kind)){
                    if(now<quiet+900)return false;
                }else if("hello".equals(kind)){
                    if(left<44000||!done.add("hello"))return false;
                }else if("clip".equals(kind)){
                    if(left>34000||left<20500||!done.add("clip"))return false;
                }else return false;
            }
            seat=bot;until=Math.min(deadline,now+1900);return true;
        }
    }
    Map<String,Object> floor(String session,String kind){
        var s=usage.byId(session).orElseThrow(()->ApiException.of("AI_SESSION_NOT_FOUND",404));
        long now=System.currentTimeMillis();
        if(!live(s,now))throw ApiException.of("AI_AWARDS_ENDED",409);
        String key=s.getRoomId()+":"+s.getGameNumber();
        floors.entrySet().removeIf(e->e.getValue().expires>0&&e.getValue().expires<now);
        var f=floors.computeIfAbsent(key,k->new Floor());
        int count=now>=until(s)-16500&&!"hold".equals(kind)&&!"release".equals(kind)?
                usage.awards(s.getRoomId(),s.getGameNumber()).size():5;
        return Map.of("granted",f.take(s.getBotUid(),kind,now,until(s),count),"until",until(s));
    }
}
