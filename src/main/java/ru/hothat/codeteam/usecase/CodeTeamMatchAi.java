package ru.hothat.codeteam.usecase;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.hothat.codeteam.api.dto.CodeTeamPilotRequestDTO;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.room.usecase.RoomAccessGuard;
import java.util.*;
import java.util.concurrent.*;

@Service
public class CodeTeamMatchAi {
    private final JdbcTemplate db;
    private final RoomAccessGuard guard;
    private final RunCodeTeamPilotUseCase pilot;
    private final ExecutorService executor=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"code-team-event-analysis");t.setDaemon(true);return t;});
    @Value("${CODE_TEAM_MATCH_AI_ENABLED:false}") private boolean enabled;
    public CodeTeamMatchAi(JdbcTemplate db,RoomAccessGuard guard,RunCodeTeamPilotUseCase pilot){this.db=db;this.guard=guard;this.pilot=pilot;}
    public Map<String,Object> status(String room,int game,String team,String uid){
        if(!enabled)return Map.of("available",false);
        Map<String,Object> status=new LinkedHashMap<>();
        status.put("available",true);
        status.put("consented",Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM hh_code_team_consent WHERE room_id=? AND game_number=? AND team_id=? AND uid=?)",Boolean.class,room,game,team,uid)));
        db.queryForList("SELECT status,analysis FROM hh_code_team_ai WHERE room_id=? AND game_number=? AND team_id=?",room,game,team).stream().findFirst().ifPresent(status::putAll);
        return status;
    }
    /** Only current, frozen two-human teams and server-produced settled turns. */
    public Map<String,Object> consent(HotHatUser user,String roomId,int game){
        if(!enabled)throw ApiException.of("CODE_TEAM_MATCH_AI_DISABLED",403);
        Room room=guard.requireRoom(roomId);guard.requireMember(user,roomId);
        if(!"finished".equals(room.getPhase())||!Objects.equals(room.getGameNumber(),game)||Boolean.TRUE.equals(room.getIsTestRoom())||room.getTechnicalTermination()!=null)
            throw ApiException.of("CODE_TEAM_MATCH_NOT_ELIGIBLE",409);
        String team=room.getTeamRosters().entrySet().stream()
                .filter(e->e.getValue() instanceof List<?> l&&l.size()==2&&l.contains(user.uid())).map(Map.Entry::getKey).findFirst()
                .orElseThrow(()->ApiException.of("ROOM_MEMBER_ONLY",403));
        List<?> roster=(List<?>)room.getTeamRosters().get(team);
        if(!(roster.get(0) instanceof String one)||!(roster.get(1) instanceof String two)||one.equals(two)||room.getTestBotIds().contains(one)||room.getTestBotIds().contains(two))
            throw ApiException.of("CODE_TEAM_MATCH_NOT_ELIGIBLE",409);
        List<Map<String,Object>> turns=db.queryForList("""
            SELECT explainer_uid,guesser_uid,score,rejected FROM hh_code_team_turn
            WHERE room_id=? AND game_number=? AND team_id=? ORDER BY created_at DESC LIMIT 15
            """,roomId,game,team);
        if(turns.isEmpty())throw ApiException.of("CODE_TEAM_NOT_ENOUGH_REAL_EVIDENCE",422);
        db.update("INSERT INTO hh_code_team_consent(room_id,game_number,team_id,uid) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",roomId,game,team,user.uid());
        int count=db.queryForObject("SELECT COUNT(*)::int FROM hh_code_team_consent WHERE room_id=? AND game_number=? AND team_id=? AND uid IN (?,?)",Integer.class,roomId,game,team,one,two);
        if(count==2){
            List<CodeTeamPilotRequestDTO.Evidence> evidence=new ArrayList<>();
            Collections.reverse(turns);
            int n=0;
            for(Map<String,Object> turn:turns){
                String explainer=one.equals(turn.get("explainer_uid"))?"p1":"p2";
                String guesser=one.equals(turn.get("guesser_uid"))?"p1":"p2";
                if(explainer.equals(guesser))continue;
                String points="Совместный итог хода: "+turn.get("score")+" подтверждённых слов, отменено "+turn.get("rejected")+".";
                evidence.add(new CodeTeamPilotRequestDTO.Evidence("turn"+(++n)+"e",explainer,"turn","Объясняющий. "+points,"human",false));
                evidence.add(new CodeTeamPilotRequestDTO.Evidence("turn"+n+"g",guesser,"turn","Угадывающий. "+points,"human",false));
            }
            if(evidence.size()<2)throw ApiException.of("CODE_TEAM_NOT_ENOUGH_REAL_EVIDENCE",422);
            // Claim exactly once before making a request. The manual pilot
            // retains its own feature gate, minute cooldown and token budget.
            if(db.update("INSERT INTO hh_code_team_ai(room_id,game_number,team_id) VALUES(?,?,?) ON CONFLICT DO NOTHING",roomId,game,team)==1){
                var request=new CodeTeamPilotRequestDTO("game",List.of(new CodeTeamPilotRequestDTO.Player("p1","Игрок 1",true),new CodeTeamPilotRequestDTO.Player("p2","Игрок 2",true)),evidence,true);
                executor.submit(()->{
                    try{
                        var result=pilot.run(request);
                        db.update("UPDATE hh_code_team_ai SET status='ready',analysis=? WHERE room_id=? AND game_number=? AND team_id=?",result.analysis(),roomId,game,team);
                    }catch(Exception e){db.update("UPDATE hh_code_team_ai SET status='failed' WHERE room_id=? AND game_number=? AND team_id=?",roomId,game,team);}
                });
            }
        }
        return status(roomId,game,team,user.uid());
    }
    @Scheduled(cron="0 20 4 * * *")
    public void expire(){
        db.update("DELETE FROM hh_code_team_consent WHERE created_at<now()-interval '2 days'");
        db.update("DELETE FROM hh_code_team_ai WHERE created_at<now()-interval '2 days'");
        db.update("UPDATE hh_code_team_ai SET status='failed' WHERE status='pending' AND created_at<now()-interval '5 minutes'");
    }
}
