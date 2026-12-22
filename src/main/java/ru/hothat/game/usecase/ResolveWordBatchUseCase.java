package ru.hothat.game.usecase;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.ai.AiVoiceWordMemoryService;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.api.dto.*;
import ru.hothat.game.domain.*;
import ru.hothat.game.store.MatchStore;

/** One room lock, one save and one score increment for an ordered burst.
 * The authoritative engine draws every word. Retrying the same IDs never scores twice.
 */
@Service @RequiredArgsConstructor
public class ResolveWordBatchUseCase {
    private final MatchStore matchStore;
    private final MatchEngine engine;
    private final AiVoiceWordMemoryService wordMemory;

    public record Result(List<String> acceptedIds, GuessedWordResponseDTO state) {}
    private record Accepted(WordBatchRequestDTO.Action action, WordResolved result) {}

    @Transactional
    public Result run(HotHatUser user, String roomId, WordBatchRequestDTO request) {
        var session=matchStore.open(roomId);
        var state=session.state();
        if(!Objects.equals(state.getExplainerUid(),user.uid())) throw ApiException.of("TURN_NOT_YOURS",403);
        if(!Objects.equals(state.getTurnId(),request.turnId())) throw ApiException.of("TURN_STALE",409);
        String team=state.getCurrentTeamId();
        List<String> accepted=new ArrayList<>();
        List<Accepted> fresh=new ArrayList<>();
        int scoreDelta=0;
        WordResolved last=null;
        for(var action:request.actions()){
            // An acknowledged retry of a closed batch still returns every original ID.
            if(state.getPhase()!=MatchPhase.ACTIVE && state.getGuessedWords().stream().noneMatch(w->w.id().equals(action.wordId()))) break;
            var result=action.guessing()?engine.guess(state,request.turnId(),action.wordId(),action.expectedWord()):
                engine.skip(state,request.turnId(),action.wordId(),action.expectedWord());
            last=result;
            if(result.outcome()==WordResolved.Outcome.TURN_EXPIRED)break;
            if(!Objects.equals(result.word(),action.expectedWord()))throw ApiException.of("WORD_STALE",409);
            accepted.add(action.wordId());
            if(result.outcome()!=WordResolved.Outcome.REPEATED){
                fresh.add(new Accepted(action,result));
                scoreDelta+=result.teamScoreDelta();
            }
        }
        if(last==null)throw ApiException.of("ROUND_NOT_ACTIVE",409);
        if(!fresh.isEmpty()||last.outcome()==WordResolved.Outcome.TURN_EXPIRED){
            session.addTeamScore(team,scoreDelta);
            session.commit();
            for(var item:fresh){
                var a=item.action();var r=item.result();
                wordMemory.record(roomId,state.getGameNumber(),team,request.turnId(),a.wordId(),
                    r.word(),a.guessing()?"guessed":"skipped",true);
            }
        }
        var snapshot=new GuessedWordResponseDTO(WordActions.outcome(last.outcome()),last.word(),
            state.getCurrentWord(),state.getCurrentTurnScore(),state.getWordsLeft(),
            state.getPhase()!=MatchPhase.ACTIVE,state.getAppealEndsAt(),
            MatchEngine.previewNextWord(state,true),MatchEngine.previewNextWord(state,false),
            state.getPhase()==MatchPhase.ACTIVE?List.copyOf(state.getBag()):List.of(),
            state.getNextWordRoll(),state.getLastActionAtMs());
        return new Result(List.copyOf(accepted),snapshot);
    }
}
