package ru.hothat.codeteam.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.LastTurn;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.GetterRoom;
import ru.hothat.room.usecase.RoomAccessGuard;
import ru.hothat.team.store.TeamStore;

import java.util.*;

/** Factual post-match report. Only server-settled turns and frozen rosters;
 * never transmits speech, uses test bots as human evidence, or triggers a paid
 * model implicitly. Permanent team history is separated by stable team ID. */
@Service
@RequiredArgsConstructor
public class CodeTeamMatchReport {
    private final JdbcTemplate db;
    private final GetterRoom rooms;
    private final RoomAccessGuard access;
    private final TeamStore teams;
    private final CodeTeamMatchAi ai;

    public void settled(MatchState match, LastTurn turn) {
        if (turn == null || turn.finalScore() == null || match.isTestRoom()
                || turn.explainerUid() == null || turn.guesserUid() == null) return;
        db.update("""
                INSERT INTO hh_code_team_turn(room_id,game_number,turn_id,team_id,explainer_uid,guesser_uid,score,rejected)
                VALUES(?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """,match.getRoomId(),match.getGameNumber(),turn.turnId(),turn.teamId(),
                turn.explainerUid(),turn.guesserUid(),turn.finalScore(),
                turn.invalidWordIds()==null?0:turn.invalidWordIds().size());
    }
    private record Counts(int turns,int rejected,int best) {}
    private Counts counts(Room room,String teamId) {
        return db.queryForObject("""
                SELECT COUNT(*)::int, COALESCE(SUM(rejected),0)::int, COALESCE(MAX(score),0)::int
                FROM hh_code_team_turn WHERE room_id=? AND game_number=? AND team_id=?
                """,(rs,i)->new Counts(rs.getInt(1),rs.getInt(2),rs.getInt(3)),room.getId(),room.getGameNumber(),teamId);
    }
    private static int score(RoomTeam team){return team.getScore()==null?0:team.getScore();}
    private static int place(List<RoomTeam> all,RoomTeam team){return 1+(int)all.stream().filter(x->score(x)>score(team)).count();}
    private Set<String> humans(Room room,List<?> roster,Map<String,RoomPlayer> players) {
        Set<String> result=new LinkedHashSet<>();
        for(Object item:roster) if(item instanceof String uid &&
                !room.getTestBotIds().contains(uid) &&
                (players.get(uid)==null || !Boolean.TRUE.equals(players.get(uid).getIsTestBot())))result.add(uid);
        return result;
    }
    private Map<String,RoomPlayer> seats(Room room) {
        Map<String,RoomPlayer> result=new HashMap<>();
        for(RoomPlayer p:rooms.getPlayers(room.getId()))result.put(p.getUid(),p);
        return result;
    }
    private Optional<TeamStore.TeamRow> permanent(RoomTeam team, Set<String> pair) {
        if(pair.size()!=2)return Optional.empty();
        Optional<TeamStore.TeamRow> candidate=team.getRankedTeamId()!=null
            ?teams.team(team.getRankedTeamId()):teams.teamOf(pair.iterator().next());
        return candidate.filter(t->t.isActive()&&t.members().size()==2&&new HashSet<>(t.memberUids()).equals(pair));
    }
    public void archiveFinished(String roomId) { rooms.getById(roomId).ifPresent(this::archive); }
    /** Invoked before clearing a finished room; repeated calls are idempotent. */
    public void archive(Room room) {
        if(!"finished".equals(room.getPhase())||Boolean.TRUE.equals(room.getIsTestRoom())
                ||room.getTechnicalTermination()!=null)return;
        List<RoomTeam> all=rooms.getTeams(room.getId());
        Map<String,RoomPlayer> players=seats(room);
        for(RoomTeam t:all) {
            Object raw=room.getTeamRosters().get(t.getTeamId());
            if(!(raw instanceof List<?> roster)||roster.size()!=2)continue;
            Set<String> pair=humans(room,roster,players);
            Optional<TeamStore.TeamRow> fixed=permanent(t,pair);
            for(Object seat:roster) if(seat instanceof String uid) {
                RoomPlayer player=players.get(uid);
                db.update("""
                    INSERT INTO hh_match_seat(room_id,game_number,uid,room_name,team_id,team_name,fixed_team,
                        nickname,bot,score,place,mode,ranked,guessed,explained,turns,rejected)
                    SELECT ?,?,?,?,?,?,?,?,?,?,?,?,?,
                        COALESCE(SUM(score) FILTER(WHERE guesser_uid=?),0),
                        COALESCE(SUM(score) FILTER(WHERE explainer_uid=?),0),COUNT(*),COALESCE(SUM(rejected),0)
                    FROM hh_code_team_turn WHERE room_id=? AND game_number=? AND team_id=?
                    ON CONFLICT DO NOTHING
                    """,room.getId(),room.getGameNumber(),uid,room.getName(),t.getTeamId(),t.getName(),
                        fixed.map(TeamStore.TeamRow::teamId).orElse(null),player==null?null:player.getName(),
                        !pair.contains(uid),score(t),place(all,t),room.getGameMode(),Boolean.TRUE.equals(room.getRanked()),
                        uid,uid,room.getId(),room.getGameNumber(),t.getTeamId());
            }
            if(fixed.isEmpty())continue;
            Counts c=counts(room,t.getTeamId());
            db.update("""
                    INSERT INTO hh_code_team_history(team_id,room_id,game_number,score,place,turns,rejected,mode,ranked)
                    VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                    """,fixed.get().teamId(),room.getId(),room.getGameNumber(),score(t),place(all,t),
                    c.turns,c.rejected,Objects.toString(room.getGameMode(),"classic"),Boolean.TRUE.equals(room.getRanked()));
        }
    }
    @Transactional
    public Map<String,Object> report(HotHatUser user,String roomId,int game) {
        Room room=access.requireRoomForWrite(roomId);
        access.requireMember(user,roomId);
        if(!"finished".equals(room.getPhase())||!Objects.equals(room.getGameNumber(),game))throw ApiException.of("CODE_TEAM_MATCH_NOT_FINISHED",409);
        List<RoomTeam> all=rooms.getTeams(roomId);
        RoomTeam mine=all.stream().filter(t->room.getTeamRosters().get(t.getTeamId()) instanceof List<?> roster && roster.contains(user.uid())).findFirst()
                .orElseThrow(()->ApiException.of("ROOM_MEMBER_ONLY",403));
        List<?> roster=(List<?>)room.getTeamRosters().get(mine.getTeamId());
        Set<String> pair=humans(room,roster,seats(room));
        boolean test=Boolean.TRUE.equals(room.getIsTestRoom())||pair.size()!=2||roster.size()!=2;
        Counts c=test?new Counts(0,0,0):counts(room,mine.getTeamId());
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("mode","game-events");out.put("team",Objects.toString(mine.getName(),"Команда"));
        out.put("score",score(mine));out.put("place",place(all,mine));out.put("teams",all.size());
        out.put("test",test);out.put("turns",c.turns);out.put("bestTurn",c.best);out.put("rejected",c.rejected);
        out.put("technical",room.getTechnicalTermination()!=null);out.put("ranked",Boolean.TRUE.equals(room.getRanked()));
        out.put("gameMode",Objects.toString(room.getGameMode(),"classic"));
        if(!test&&c.turns>0&&room.getTechnicalTermination()==null)out.put("ai",ai.status(roomId,game,mine.getTeamId(),user.uid()));
        if(test)out.put("observation","Тестовый результат. Боты не участвуют в анализе взаимодействия людей.");
        else if(c.turns==0)out.put("observation","Доступен подтверждённый итог игры. Данных по отдельным ходам недостаточно для анализа взаимодействия.");
        else if(c.rejected>0)out.put("observation","В следующей игре попробуйте точнее согласовать правила подсказок: часть ответов была отменена апелляцией.");
        else out.put("observation","Ваш лучший подтверждённый ход — "+c.best+" слов. Попробуйте сохранить этот темп в следующей игре.");
        if(!user.guest()&&!test&&room.getTechnicalTermination()==null){
            archive(room);
            permanent(mine,pair).ifPresent(fixed->{
                Map<String,Object> history=db.queryForMap("""
                    SELECT COUNT(*)::int AS games, COALESCE(ROUND(AVG(score),1),0) AS average,
                    COALESCE(MAX(score),0) AS best, COUNT(*) FILTER(WHERE place=1)::int AS wins
                    FROM hh_code_team_history WHERE team_id=?
                    """,fixed.teamId());
                out.put("history",history);
            });
        }
        return out;
    }
    @Scheduled(cron="0 18 4 * * *")
    public void expireTurns(){db.update("DELETE FROM hh_code_team_turn WHERE created_at<now()-interval '2 days'");}
}
