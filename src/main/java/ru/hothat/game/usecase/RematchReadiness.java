package ru.hothat.game.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import java.util.*;
import java.util.stream.Collectors;

/** The finished game's original human roster must unanimously opt in. */
@Service
@RequiredArgsConstructor
public class RematchReadiness {
    private final MatchStore matches;
    private final JdbcTemplate db;
    public record Status(int required,int ready,boolean mine,boolean allReady,boolean sameRoster,List<String> readyUids) {}

    private static Set<String> required(MatchState state){
        // playerNames is frozen at game start, even if a participant leaves.
        return state.getPlayerNames().keySet().stream()
                .filter(uid->!state.getTestBotIds().contains(uid)&&!ru.hothat.ai.AiVoiceSeatPolicy.isAi(uid))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
    private static Set<String> members(MatchSession session){
        return session.players().stream().map(p->p.getUid()).collect(Collectors.toSet());
    }
    private static Set<String> rosterMembers(MatchState state){
        return state.getRosters().values().stream().flatMap(Collection::stream).collect(Collectors.toSet());
    }
    private static void requireFinished(MatchState state,int game){
        if(state.getPhase()!=MatchPhase.FINISHED||state.getGameNumber()!=game||state.isRanked())
            throw ApiException.of("REMATCH_NOT_AVAILABLE",409);
    }
    private Status status(MatchSession session,String uid){
        MatchState state=session.state();
        Set<String> required=required(state);
        Set<String> ready=new LinkedHashSet<>(db.queryForList("SELECT uid FROM hh_rematch_ready WHERE room_id=? AND game_number=?",String.class,session.roomId(),state.getGameNumber()));
        ready.retainAll(required);
        boolean same=members(session).containsAll(required)&&rosterMembers(state).containsAll(state.getPlayerNames().keySet());
        return new Status(required.size(),ready.size(),ready.contains(uid),same&&!required.isEmpty()&&ready.containsAll(required),same,List.copyOf(ready));
    }
    @Transactional
    public Status change(HotHatUser user,String room,int game,Boolean ready){
        MatchSession session=matches.open(room);MatchState state=session.state();
        requireFinished(state,game);
        if(!required(state).contains(user.uid())||session.findPlayer(user.uid()).isEmpty())throw ApiException.of("ROOM_MEMBER_ONLY",403);
        if(ready!=null){
            if(ready)db.update("INSERT INTO hh_rematch_ready(room_id,game_number,uid) VALUES(?,?,?) ON CONFLICT DO NOTHING",room,game,user.uid());
            else db.update("DELETE FROM hh_rematch_ready WHERE room_id=? AND game_number=? AND uid=?",room,game,user.uid());
        }
        return status(session,user.uid());
    }
    // Called inside StartMatch's existing room row lock, immediately before
    // engine.start; a concurrent withdrawal and start are serialized.
    public void requireUnanimous(MatchSession session,Map<String,List<String>> proposed){
        MatchState state=session.state();requireFinished(state,state.getGameNumber());
        if(!status(session,"").allReady())throw ApiException.of("REMATCH_WAITING_FOR_PLAYERS",409);
        Map<String,Set<String>> old=new HashMap<>(),next=new HashMap<>();
        state.getRosters().forEach((id,uids)->old.put(id,new HashSet<>(uids)));
        proposed.forEach((id,uids)->next.put(id,new HashSet<>(uids)));
        if(!old.equals(next)||!rosterMembers(state).equals(state.getPlayerNames().keySet()))
            throw ApiException.of("REMATCH_ROSTER_CHANGED",409);
        db.update("DELETE FROM hh_rematch_ready WHERE room_id=? AND game_number<=?",session.roomId(),state.getGameNumber());
    }
}
