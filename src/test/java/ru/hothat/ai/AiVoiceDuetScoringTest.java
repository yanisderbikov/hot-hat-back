package ru.hothat.ai;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.GuessedWord;
import ru.hothat.game.domain.MatchEngine;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.WordResolved;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** SCRUM-52: score only authentic spoken guesses from the AI GUESSER. */
class AiVoiceDuetScoringTest {
    private static final String ROOM="hat-1234567890abcdef";
    private static final String TEAM="team-duet";
    private static final String EXPLAINER="ai-gpt-live-aaaaaaaaaaaaaaaaaa";
    private static final String GUESSER="ai-gpt-live-bbbbbbbbbbbbbbbbbb";

    private record Fixture(AiVoiceGameService service, MatchEngine engine,
                           MatchSession transaction, MatchState game, GetterRoom rooms) {}
    private Fixture make(String botUid) {
        return make(botUid,false);
    }
    private Fixture make(String botUid, boolean sabotage) {
        MatchStore matches=mock(MatchStore.class);
        AiVoiceUsageService usage=mock(AiVoiceUsageService.class);
        MatchEngine engine=mock(MatchEngine.class);
        GetterRoom rooms=mock(GetterRoom.class);
        AiVoiceWordMemoryService memory=mock(AiVoiceWordMemoryService.class);
        MatchState game=new MatchState(ROOM,sabotage,true,false,Set.of(),60);
        game.setGameNumber(1);
        game.setPhase(MatchPhase.ACTIVE);
        game.setCurrentTeamId(TEAM);
        game.setTurnId("turn-1");
        game.setCurrentWord("Компас");
        game.setExplainerUid(EXPLAINER);
        game.setGuesserUid(GUESSER);
        game.setRosters(Map.of(TEAM,List.of(EXPLAINER,GUESSER)));
        MatchSession txn=mock(MatchSession.class);
        when(txn.state()).thenReturn(game);
        when(matches.read(ROOM)).thenReturn(game);
        when(matches.open(ROOM)).thenReturn(txn);
        when(usage.byId("ai_voice")).thenReturn(Optional.of(
                AiVoiceSession.builder().sessionId("ai_voice")
                    .roomId(ROOM).teamId(TEAM).botUid(botUid).mode("game")
                    .status("running").gameNumber(1).build()));
        for(String uid:List.of(EXPLAINER,GUESSER)) {
            when(rooms.getPlayer(ROOM,uid)).thenReturn(Optional.of(
                    RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(uid).name("ИИ").isTestBot(true).build()));
        }
        when(engine.guess(eq(game),eq("turn-1"),anyString())).thenReturn(
            new WordResolved(WordResolved.Outcome.COUNTED,
                             "Компас","Луна",1,6,1,false,0));
        return new Fixture(new AiVoiceGameService(matches,usage,engine,rooms,memory),
                           engine,txn,game,rooms);
    }

    @Test void samePublicEffectForBothSeatsButOnlySpeakerPublishesCaptions() {
        for (String effect:List.of("crocodile","voice_apozh")) {
            long now=System.currentTimeMillis();
            for (String uid:List.of(EXPLAINER,GUESSER)) {
                Fixture f=make(uid,true);
                f.game().setTurnStartedAtMs(now-1000);
                f.game().setRecentEvents(List.of(new ru.hothat.game.domain.SabotageEvent(
                        "event",effect,null,null,null,"attacker","nick",EXPLAINER,now,15000,
                        1,null,null,null,null,null,null,null,null,null,null)));
                var view=f.service().context("ai_voice");
                assertEquals(List.of(new AiDistractions.Cue("event",effect,EXPLAINER,now,now+15000,"")),
                        view.get("distractions"));
                assertEquals(uid.equals(EXPLAINER) && effect.equals("crocodile") ? now+15000 : 0L,
                        view.get("crocodileUntilMs"));
                assertEquals(uid.equals(EXPLAINER) && effect.equals("voice_apozh") ? now+15000 : null,
                        view.get("reverseUntilMs"));
                if (uid.equals(GUESSER)) assertNull(view.get("currentWord"));
            }
        }
    }

    @Test void humanButtonBurstIsVisibleBeforeMemoryAndNeverRevealsTheNewWord() {
        Fixture f=make(GUESSER);
        String human="human-explaining";
        f.game().setExplainerUid(human);
        f.game().setRosters(Map.of(TEAM,List.of(human,GUESSER)));
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                    .uid(human).name("Игрок").isTestBot(false).build()));
        f.game().setGuessedWords(List.of(GuessedWord.guessed("act-1","Луна"),
                GuessedWord.skipped("act-2","Окно"),GuessedWord.guessed("act-3","Дом")));
        f.game().setCurrentTurnScore(2);
        f.game().setLastActionAtMs(1234L);
        Map<String,Object> view=f.service().context("ai_voice");
        assertEquals("guesser",view.get("role"));
        assertEquals(3,view.get("cardRevision"));
        assertEquals(List.of("guessed","skipped","guessed"),view.get("cardResults"));
        assertEquals(2,view.get("turnScore"));
        assertEquals(1234L,view.get("lastActionAtMs"));
        assertNull(view.get("currentWord"));
        assertFalse(view.toString().contains("Компас"));
        assertFalse(view.toString().contains("act-"));
    }

    @Test void delayedSpeechCannotResolveRepeatedWordOrSkipNewCard() {
        for(String seat:List.of(EXPLAINER,GUESSER)) {
            Fixture f=make(seat);
            f.game().setGuessedWords(List.of(GuessedWord.guessed("prev","Компас")));
            if (EXPLAINER.equals(seat)) {
                assertEquals("WORD_ADVANCED",f.service().observedSpeech(
                        "ai_voice",GUESSER,"Компас","aiw_123456","turn-1",0).get("reason"));
                assertEquals("WORD_ADVANCED",f.service().skipOnHumanRequest(
                        "ai_voice",GUESSER,"пропусти","ais_123456","turn-1",0).get("reason"));
            } else {
                assertEquals("WORD_ADVANCED",f.service().guessedByDuetVoice(
                        "ai_voice","Компас","aig_123456","turn-1",0).get("reason"));
            }
            verifyNoInteractions(f.engine());
            verify(f.transaction(),never()).commit();
        }
        assertFalse(AiVoiceGameService.explicitSkipRequested("Не пропускай!"));
        assertTrue(AiVoiceGameService.explicitSkipRequested("Давай следующее слово"));
    }

    @Test void genuineAiGuesserSpeechScoresOneWordAndTeamPoint() {
        Fixture f=make(GUESSER);
        Map<String,Object> result=f.service().guessedByDuetVoice(
                "ai_voice","Это компас?","aig_123456789012345678");
        assertEquals(true,result.get("matched"));
        verify(f.engine(),times(1)).guess(any(),eq("turn-1"),anyString());
        verify(f.transaction(),times(1)).addTeamScore(TEAM,1);
        verify(f.transaction(),times(1)).commit();
        assertFalse(result.containsKey("word")); // secret stays server-side
    }

    @Test void exactRussianPhrasesOnly() {
        for(String[] pair:List.of(
                new String[]{"какашки","Это какашки!"},
                new String[]{"соленый огурец","Солёный огурец?"},
                new String[]{"снежный человек","А это снежный человек"}))
            assertTrue(AiVoiceGameService.exactWordSpoken(pair[0],pair[1]));
        for(String[] pair:List.of(
                new String[]{"какашки","говно"},
                new String[]{"какашки","не какашки"},
                new String[]{"космонавт","А это космонавта!"},
                new String[]{"пылесос","Пылесосом, наверное."},
                new String[]{"путешествие","Какое путешествия?"},
                new String[]{"снежный человек","Это снежного человека!"},
                new String[]{"снежный человек","А человек снежный!"},
                new String[]{"соленый огурец","Да огурец соленый же!"},
                new String[]{"огненная шляпа","Это огненную шляпу!"},
                new String[]{"огненная шляпа","Об огненной шляпе речь."},
                new String[]{"огненная шляпа","Огненная, ну, шляпа!"},
                new String[]{"огненная шляпа","Шляпа, это огненная!"},
                new String[]{"синяя шляпа","Синюю шляпу!"},
                new String[]{"секретный агент","А это секретного агента"},
                new String[]{"чемодан","У чемодана есть ручка"},
                new String[]{"детектив","Детектива?"})) {
            assertFalse(AiVoiceGameService.exactWordSpoken(pair[0],pair[1]),
                    pair[0]+" should reject "+pair[1]);
        }
        for(String[] pair:List.of(
                new String[]{"кот","котик"},
                new String[]{"пылесос","пылесосик"},
                new String[]{"снежный человек","снежная королева"},
                new String[]{"соленый огурец","огурец"},
                new String[]{"соленый огурец","соленый"},
                new String[]{"соленый огурец","огурчик соленый"},
                new String[]{"огненная шляпа","огненная"},
                new String[]{"огненная шляпа","шляпа"},
                new String[]{"огненная шляпа","огненная шляпка"},
                new String[]{"огненная шляпа","огненная большая шляпа"},
                new String[]{"огненная шляпа","огненная или шляпа"},
                new String[]{"космонавт","космонавтика"},
                new String[]{"секретный агент","секретное агентство"},
                new String[]{"компас","компост"})) {
            assertFalse(AiVoiceGameService.exactWordSpoken(pair[0],pair[1]),
                    pair[0]+" must reject "+pair[1]);
        }
    }

    @Test void shortAIExplainerApprovalScoresExactlyTheHumanCurrentCard() {
        Fixture f=make(EXPLAINER);
        String human="human-guessing";
        f.game().setGuesserUid(human);
        f.game().setRosters(Map.of(TEAM,List.of(EXPLAINER,human)));
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(human).name("Игрок").isTestBot(false).build()));

        assertEquals(false,f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"Это навигационный прибор","Да!",
                "turn-1",0,"aia_123456789012345679").get("matched"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        Map<String,Object> yes=f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"Компас","Да!",
                "turn-1",0,"aia_123456789012345678");
        assertEquals(true,yes.get("matched"));
        verify(f.engine(),times(1)).guess(any(),eq("turn-1"),anyString());
        verify(f.transaction(),times(1)).addTeamScore(TEAM,1);
        verify(f.transaction(),times(1)).commit();
    }

    @Test void partialPirateNeverScoresEvenIfAIIncorrectlySaysYes() {
        Fixture f=make(EXPLAINER);
        String human="human-guessing";
        f.game().setGuesserUid(human);
        f.game().setCurrentWord("Морской пират");
        f.game().setRosters(Map.of(TEAM,List.of(EXPLAINER,human)));
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(human).name("Игрок").isTestBot(false).build()));
        String action="aia_123456789012345678";
        for(String incomplete:List.of("пират", "Пират?", "морской",
                "Это пират!", "Вроде пират, но какой?")) {
            Map<String,Object> result=f.service().assistantApprovesHumanGuess(
                    "ai_voice",human,incomplete,"Верно!",
                    "turn-1",0,action);
            assertEquals(false,result.get("matched"),incomplete);
            assertEquals("COMPOUND_NOT_COMPLETE",result.get("reason"),incomplete);
        }
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
        verify(f.transaction(),never()).commit();

        // A subsequent complete human answer is still accepted.
        Map<String,Object> correct=f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"Морской пират!","Верно!",
                "turn-1",0,action);
        assertEquals(true,correct.get("matched"));
        verify(f.engine(),times(1)).guess(any(),eq("turn-1"),anyString());
        verify(f.transaction(),times(1)).addTeamScore(TEAM,1);
    }

    @Test void otherCompoundApprovalsAlsoRequireAllWords() {
        Fixture f=make(EXPLAINER);
        String human="human-guessing";
        f.game().setGuesserUid(human);
        f.game().setCurrentWord("Солёный огурец");
        f.game().setRosters(Map.of(TEAM,List.of(EXPLAINER,human)));
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(human).name("Игрок").isTestBot(false).build()));
        assertEquals("COMPOUND_NOT_COMPLETE",
                f.service().assistantApprovesHumanGuess(
                    "ai_voice",human,"Огурец?","Да!",
                    "turn-1",0,"aia_123456789012345678").get("reason"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        assertEquals(true,
                f.service().assistantApprovesHumanGuess(
                    "ai_voice",human,"Солёный огурец!","Да!",
                    "turn-1",0,"aia_123456789012345679").get("matched"));
    }

    @Test void partialYesAndExpiredOrStaleApprovalsNeverClickNextWord() {
        Fixture f=make(EXPLAINER);
        String human="human-guessing";
        f.game().setGuesserUid(human);
        f.game().setRosters(Map.of(TEAM,List.of(EXPLAINER,human)));
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(human).name("Игрок").isTestBot(false).build()));
        String action="aia_123456789012345678";
        assertEquals(false,f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"огурец","Да, но какой?",
                "turn-1",0,action).get("matched"));
        assertEquals(false,f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"компас","Да",
                "old-turn",0,action).get("matched"));
        assertEquals(false,f.service().assistantApprovesHumanGuess(
                "ai_voice",human,"компас","Да",
                "turn-1",1,action).get("matched"));
        assertEquals(false,f.service().assistantApprovesHumanGuess(
                "ai_voice","another-user","компас","Да",
                "turn-1",0,action).get("matched"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
    }

    @Test void duetExplainerCannotUseHumanApprovalRouteForAiTeammate() {
        Fixture f=make(EXPLAINER);
        Map<String,Object> reply=f.service().assistantApprovesHumanGuess(
                "ai_voice",GUESSER,"навигационный прибор","Верно!",
                "turn-1",0,"aia_123456789012345678");
        assertEquals(false,reply.get("matched"));
        assertEquals("HUMAN_AI_GAME_ONLY",reply.get("reason"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
        verify(f.transaction(),never()).commit();
    }

    @Test void aiGuesserCannotUseExplainerApprovalTool() {
        Fixture f=make(GUESSER);
        Map<String,Object> reply=f.service().assistantApprovesHumanGuess(
                "ai_voice",EXPLAINER,"компас","Верно!",
                "turn-1",0,"aia_123456789012345678");
        assertEquals(false,reply.get("matched"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
    }

    @Test void humanExplainerAloneConfirmsWhenAiGuesses() {
        Fixture f=make(GUESSER);
        String human="human-teammate";
        f.game().setExplainerUid(human);
        f.game().setRosters(Map.of(TEAM,List.of(human,GUESSER)));
        // The test must model an actual human seated in this same team.
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                    .uid(human).name("Человек").isTestBot(false).build()));
        // The voice endpoint still refuses auto-scoring for this human+AI pair.
        // Even the right AI spoken answer must NOT click Угадали for the human.
        for(String guess:List.of("Компас?","Это компас!","Угадали!")) {
            Map<String,Object> result=f.service().guessedByDuetVoice(
                    "ai_voice",guess,"aig_123456789012345679");
            assertEquals(false,result.get("matched"));
            assertEquals("HUMAN_EXPLAINER_MUST_CONFIRM",result.get("reason"));
        }
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
        verify(f.transaction(),never()).commit();
    }

    @Test void explainerCannotSubmitHisOwnSecretAsGuesser() {
        Fixture f=make(EXPLAINER);
        assertEquals("AI_GUESSER_ONLY",f.service().guessedByDuetVoice(
            "ai_voice","Компас","aig_123456789012345678").get("reason"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).commit();
    }

    @Test void expiredSpokenAnswerNeverCountsOrTriggersCorrectConfirmation() {
        Fixture f=make(GUESSER);
        when(f.engine().guess(any(),eq("turn-1"),anyString())).thenReturn(
                new WordResolved(WordResolved.Outcome.TURN_EXPIRED,
                        "Компас",null,0,5,0,true,0));
        Map<String,Object> result=f.service().guessedByDuetVoice(
                "ai_voice","Компас!","aig_123456789012345678");
        assertEquals(false,result.get("matched"));
        assertEquals("NOT_COUNTED",result.get("reason"));
        assertEquals(true,result.get("turnClosed"));
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
        // Expired turn's transition must still be persisted.
        verify(f.transaction(),times(1)).commit();
    }

    @Test void rublishaFinalSpokenGuessCountsAndClosesWithoutAnotherCard() {
        Fixture f=make(EXPLAINER);
        String human="human-guessing";
        f.game().setGuesserUid(human);
        f.game().setRosters(Map.of(TEAM,List.of(EXPLAINER,human)));
        f.game().setCurrentWord("Будильник");
        when(f.rooms().getPlayer(ROOM,human)).thenReturn(Optional.of(
                RoomPlayer.builder().roomId(ROOM).teamId(TEAM)
                        .uid(human).name("Игрок").isTestBot(false).build()));
        when(f.engine().guess(eq(f.game()),eq("turn-1"),anyString())).thenReturn(
                new WordResolved(WordResolved.Outcome.COUNTED,
                        "Будильник",null,4,20,1,true,0));

        Map<String,Object> result=f.service().observedSpeech(
                "ai_voice",human,"Будильник!","aiw_123456789012345678");

        assertEquals(true,result.get("matched"));
        assertEquals("guessed",result.get("action"));
        assertEquals("Будильник",result.get("word"));
        assertEquals(true,result.get("turnClosed"));
        verify(f.engine(),times(1)).guess(any(),eq("turn-1"),anyString());
        verify(f.transaction(),times(1)).addTeamScore(TEAM,1);
        verify(f.transaction(),times(1)).commit();
    }

    @Test void explainerSideAsrRequiresExactGuesserPhrase() {
        Fixture f=make(EXPLAINER);
        Map<String,Object> synonym=f.service().observedSpeech(
                "ai_voice",GUESSER,"навигационный прибор","aiw_123456789012345678");
        assertEquals(false,synonym.get("matched"));
        assertEquals("FORM_NOT_EXACT",synonym.get("reason"));
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).addTeamScore(anyString(),anyInt());
        verify(f.transaction(),never()).commit();

        Map<String,Object> exact=f.service().observedSpeech(
                "ai_voice",GUESSER,"Компас!","aiw_123456789012345679");
        assertEquals(true,exact.get("matched"));
        verify(f.engine(),times(1)).guess(any(),eq("turn-1"),anyString());
        verify(f.transaction(),times(1)).addTeamScore(TEAM,1);
        verify(f.transaction(),times(1)).commit();
    }

    @Test void incorrectGuessesAndSubstringsNeverAwardPoints() {
        Fixture f=make(GUESSER);
        for(String guess:List.of("Это карта","Компасик","Угадали!",
                "навигационный прибор")) {
            assertEquals("FORM_NOT_EXACT",f.service().guessedByDuetVoice(
                "ai_voice",guess,"aig_123456789012345678").get("reason"));
        }
        verify(f.engine(),never()).guess(any(),anyString(),anyString());
        verify(f.transaction(),never()).commit();
    }
}
