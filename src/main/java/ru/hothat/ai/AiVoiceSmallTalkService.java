package ru.hothat.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.hothat.common.livekit.LiveKitClient;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Owner-triggered, short, metered voice chat independent of turn order.
 * Each session is tied to one authenticated room member and a real AI seat.
 */
@Slf4j @Service @RequiredArgsConstructor
public class AiVoiceSmallTalkService {
    private final GetterRoom rooms;
    private final AiVoiceUsageService usage;
    private final LiveKitClient livekit;
    private final ObjectMapper mapper;

    @Value("${hot-hat.gpt-live.enabled:false}") private boolean featureEnabled;
    @Value("${hot-hat.gpt-live.dispatch-enabled:false}") private boolean dispatchEnabled;
    @Value("${hot-hat.gpt-live.worker-secret:}") private String workerSecret;

    private Room requireAccess(HotHatUser owner,String roomId,String botUid) {
        if(owner==null)throw ApiException.of("AI_SMALLTALK_OWNER_ONLY",403);
        Room room=rooms.getById(roomId).orElseThrow(()->ApiException.of("ROOM_NOT_FOUND",404));
        if(room.isClosed())throw ApiException.of("ROOM_CLOSED",409);
        if(!AiVoiceSeatPolicy.isAi(botUid) ||
                rooms.getPlayer(roomId,botUid).isEmpty())throw ApiException.of("AI_NOT_IN_ROOM",404);
        RoomPlayer speaker=rooms.getPlayer(roomId,owner.uid()).orElseThrow(
                ()->ApiException.of("AI_SMALLTALK_REQUIRES_PLAYER_MIC",403));
        if(Boolean.TRUE.equals(speaker.getIsTestBot()))
            throw ApiException.of("AI_SMALLTALK_REQUIRES_PLAYER_MIC",403);
        if(!partner(room,owner.uid(),botUid) && !(owner.owner() && Boolean.TRUE.equals(room.getIsTestRoom()) && "setup".equals(room.getPhase())))
            throw ApiException.of("AI_PARTNER_ONLY",403);
        return room;
    }

    private boolean partner(Room room,String uid,String bot){
        String team=rooms.getPlayer(room.getId(),uid).map(RoomPlayer::getTeamId).orElse("");
        return !team.isBlank()&&rooms.getPlayer(room.getId(),bot).filter(p->team.equals(p.getTeamId())).isPresent();
    }

    public Map<String,Object> status(HotHatUser user,String roomId,String botUid) {
        requireAccess(user,roomId,botUid);
        Map<String,Object> result=new java.util.LinkedHashMap<>(usage.activeSessions().stream()
                .filter(s->!AwardVoices.award(s)&&"smalltalk".equals(s.getMode())
                        && s.getRoomId().equals(roomId) && s.getBotUid().equals(botUid)
                        && user.uid().equals(s.getSpeakerUid()))
                .findFirst().map(s->Map.<String,Object>of("active",
                        !"stopping".equals(s.getStatus()),"status",s.getStatus(),
                        "sessionId",s.getSessionId(),"mode","smalltalk"))
                .orElseGet(()->Map.of("active",false,"status","idle","mode","smalltalk")));
        var prep=ZhirikPreparation.get(roomId,botUid);
        if(!prep.session().isBlank()&&!prep.ready()){
            var row=usage.byId(prep.session()).orElse(null);
            if(row!=null && List.of("finished","failed").contains(row.getStatus()) && !"failed".equals(prep.stage())){
                ZhirikPreparation.update(roomId,botUid,prep.session(),prep.percent(),"failed","");
                prep=ZhirikPreparation.get(roomId,botUid);
            }
        }
        boolean preparing=Boolean.TRUE.equals(result.get("active")) && prep.session().equals(result.get("sessionId"));
        result.put("preparing",preparing);
        result.put("preparationPercent",prep.percent());
        result.put("preparationStage",prep.stage());
        result.put("preparationError","failed".equals(prep.stage())?prep.notes():"");
        result.put("preparationReady",prep.ready()&&!preparing);
        return result;
    }

    public Map<String,Object> start(HotHatUser owner,String roomId,String botUid) {
        return start(owner,roomId,botUid,false);
    }

    public Map<String,Object> prepare(HotHatUser owner,String roomId,String botUid){
        return start(owner,roomId,botUid,true);
    }

    private Map<String,Object> start(HotHatUser owner,String roomId,String botUid,boolean prepare){
        Room room=requireAccess(owner,roomId,botUid);
        if(!prepare && !partner(room,owner.uid(),botUid)) throw ApiException.of("AI_PARTNER_ONLY",403);
        if(prepare){
            if(!owner.owner())throw ApiException.of("AI_PREPARATION_NOT_ALLOWED",403);
            var bot=rooms.getPlayer(roomId,botUid).orElseThrow();
            // Preparation reads only the fixed reference with the microphone
            // disabled. The owner must be a real player in this test room, but
            // the selected bot can be partnered with another player or bot.
            if(!"setup".equals(room.getPhase())||!Boolean.TRUE.equals(room.getIsTestRoom())
                    ||!"zhirik".equals(AiVoiceCharacters.byName(bot.getName()).id())
                    ||Boolean.TRUE.equals(room.getRanked())||!Boolean.TRUE.equals(bot.getIsTestBot())
                    ||bot.getTeamId()==null||bot.getTeamId().isBlank())
                throw ApiException.of("AI_PREPARATION_NOT_ALLOWED",403);
            if(ZhirikPreparation.get(roomId,botUid).ready())return status(owner,roomId,botUid);
        }
        String team=rooms.getPlayer(roomId,botUid).map(RoomPlayer::getTeamId).orElse("");
        boolean table=!prepare && !"setup".equals(room.getPhase());
        if("finished".equals(room.getPhase()) || (table && team.equals(room.getCurrentTeamId())))
            throw ApiException.of("AI_SMALLTALK_BLOCKED_DURING_MATCH",409);
        if(!featureEnabled || !dispatchEnabled || workerSecret==null || workerSecret.length()<32)
            throw ApiException.of("AI_VOICE_NOT_READY",503);
        List<AiVoiceSession> pending=usage.activeSessions().stream().filter(s->AiVoiceUsageService.sameTable(s,roomId)&&!AwardVoices.award(s))
                .filter(s->!table||!roomId.equals(s.getRoomId())||botUid.equals(s.getBotUid())).toList();
        if(!pending.isEmpty()) {
            AiVoiceSession active=pending.get(0);
            if("smalltalk".equals(active.getMode()) && roomId.equals(active.getRoomId())
                    && botUid.equals(active.getBotUid()) && owner.uid().equals(active.getSpeakerUid()))
                return status(owner,roomId,botUid);
            throw ApiException.of("AI_VOICE_SESSION_ALREADY_RUNNING",409);
        }
        int gameNumber=room.getGameNumber()==null?0:room.getGameNumber();
        String key=(prepare?"smalltalk:prepare:":table?"smalltalk:table:":"smalltalk:")+UUID.randomUUID().toString().replace("-","");
        AiVoiceSession created=usage.reserve(roomId,gameNumber,
                rooms.getPlayer(roomId,botUid).map(RoomPlayer::getTeamId).orElse(""),
                botUid,key,owner.uid());
        if(prepare)ZhirikPreparation.begin(roomId,botUid,created.getSessionId());
        try {
            boolean greet=usage.shouldGreet(roomId,gameNumber,botUid,created.getSessionId());
            String metadata=mapper.writeValueAsString(Map.of(
                    "sessionId",created.getSessionId(),"roomId",roomId,
                    "botUid",botUid,"mode",table?"table":"smalltalk","speakerUid",owner.uid(),
                    "gameNumber",gameNumber,"shouldGreet",greet,"maxSessionSeconds",prepare?45:180,
                    "prepareOnly",prepare));
            Map<String,Object> result=livekit.createAiDispatch(roomId,metadata);
            usage.markDispatched(created.getSessionId(),String.valueOf(result.getOrDefault("id","")));
            log.info("Rublisha owner smalltalk dispatched room={} session={}",roomId,created.getSessionId());
        }catch(Exception e){
            usage.failDispatch(created.getSessionId(),"DISPATCH_FAILED");
            if(prepare)ZhirikPreparation.update(roomId,botUid,created.getSessionId(),5,"failed","");
            log.warn("Rublisha smalltalk dispatch failed room={}: {}",roomId,e.getMessage());
            throw ApiException.of("AI_SMALLTALK_DISPATCH_FAILED",502);
        }
        return status(owner,roomId,botUid);
    }

    public Map<String,Object> stop(HotHatUser owner,String roomId,String botUid) {
        requireAccess(owner,roomId,botUid);
        for(AiVoiceSession session:usage.activeSessions()){
            if(AwardVoices.award(session)||!"smalltalk".equals(session.getMode()) ||
                    !roomId.equals(session.getRoomId()) ||
                    !botUid.equals(session.getBotUid()) ||
                    !owner.uid().equals(session.getSpeakerUid()))continue;
            usage.beginStopping(session.getSessionId());
            try{
                livekit.deleteAiDispatch(roomId,session.getLivekitDispatchId());
                usage.dispatchRemoved(session.getSessionId());
            }
            catch(ApiException e){
                if(e.getStatus()==404)usage.dispatchRemoved(session.getSessionId());
                else log.warn("Partner dispatch cleanup pending {}",session.getSessionId());
            }
            catch(RuntimeException e){log.warn("Rublisha smalltalk stop failed: {}",e.getMessage());}
        }
        return Map.of("active",false,"status","stopping","mode","smalltalk");
    }
}
