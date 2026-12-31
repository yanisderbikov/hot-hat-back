package ru.hothat.ai;

import org.junit.jupiter.api.Test;
import ru.hothat.game.api.CampTimeline;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.SabotageEvent;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiDistractionsTest {
    private static final long NOW = 100_000L;
    private MatchState active(boolean enabled) {
        var g = new MatchState("room",enabled,false,false,Set.of(),60);
        g.setGameNumber(3);
        g.setPhase(MatchPhase.ACTIVE);
        g.setTurnId("turn");
        g.setTurnStartedAtMs(NOW-10000);
        g.setExplainerUid("e");
        g.setGuesserUid("g");
        g.setCurrentWord("Секрет");
        return g;
    }

    private SabotageEvent shot(String kind, String target, long at, int game) {
        return new SabotageEvent(kind,kind,null,null,null,"attacker","author",target,at,
                15000L,game,null,null,"Заголовок\nмема","https://private","poster","media",
                "path","provider","private","1");
    }

    @Test void limitsScopeAndNeverSendsPrivateMediaOrPreparation() {
        var g = active(true);
        g.setRecentEvents(List.of(shot("replacement_record","e",NOW,3),
                shot("negative","e",NOW,3),shot("neuro_replacement","g",NOW,3),
                shot("voice_dasha","other",NOW,3),shot("mask_kit3_dog","e",NOW,2),
                shot("crocodile","e",NOW-10001,3),shot("fart","e",NOW+2,3),
                shot("meme","e",NOW,3),shot("voice_vitya","e",NOW,3)));
        var data=AiDistractions.current(g,null,NOW);
        assertEquals(List.of("meme","voice_vitya"),data.stream().map(AiDistractions.Cue::type).toList());
        assertEquals("Заголовокмема", data.get(0).label());
        assertEquals("",data.get(1).label());
        for (String hidden:List.of("Секрет","private","poster","attacker","author","provider"))
            assertFalse(data.toString().contains(hidden));
        g.setPaused(true);
        assertTrue(AiDistractions.current(g,null,NOW).isEmpty());
        g.setPaused(false);
        g.setPhase(MatchPhase.TURN_INTRO);
        assertTrue(AiDistractions.current(g,null,NOW).isEmpty());
        var classic=active(false);
        classic.setRecentEvents(g.getRecentEvents());
        assertTrue(AiDistractions.current(classic,null,NOW).isEmpty());
    }

    @Test void impactMatchesBrowserEvenWhenEventDurationDiffers() {
        for (String kind:List.of("tomato","banana","egg")) {
            var g=active(true);
            g.setRecentEvents(List.of(shot(kind,"e",NOW,3)));
            var impact=AiDistractions.current(g,null,NOW).get(0);
            assertEquals(NOW+1250,impact.at());
            assertEquals(NOW+3250,impact.until());
            assertTrue(AiDistractions.current(g,null,NOW+3250).isEmpty());
        }
    }

    private CampTimeline.Cue ink(String turn,String target,long at) {
        return new CampTimeline.Cue("room",3,turn,"id","write",target,"author","Ура",0,0,
                at,NOW+20000,10,null,List.of());
    }

    @Test void waitsForLetteringAndChecksBothSeatsAndTurn() {
        var g=active(true);
        var camp=mock(CampTimeline.class);
        when(camp.current(g,NOW)).thenReturn(List.of(ink("previous","g",NOW-9000),
                ink("turn","e",NOW-1000),ink("turn","other",NOW-9000),ink("turn","g",NOW-9000)));
        var visible=AiDistractions.current(g,camp,NOW);
        assertEquals(1,visible.size());
        assertEquals("Ура",visible.get(0).label());
        assertEquals("g",visible.get(0).targetUid());
    }
}
