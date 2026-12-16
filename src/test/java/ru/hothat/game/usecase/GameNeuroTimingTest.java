package ru.hothat.game.usecase;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;
import java.util.Set;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class GameNeuroTimingTest {
    @Test void usesActualTerminalCheckpointInsteadOfLaterPoll() {
        long start=Instant.parse("2026-12-16T10:00:00Z").toEpochMilli();
        var status=Map.<String,Object>of("timeline",List.of(
            Map.of("at","2026-12-16T10:00:03Z","status","processing"),
            Map.of("at","2026-12-16T10:02:08Z","status","ready")));
        assertEquals(128000,GameNeuroService.terminalTime(status,"ready",start+133000,start).getTime()-start);
        assertEquals(start+133000,GameNeuroService.terminalTime(Map.of(),"failed",start+133000,start).getTime());
    }
    @Test void reportExposesOnlyStableFailureCode() {
        assertNull(GameNeuroService.failureCode(Map.of()));
        assertEquals("NEURO_VIDEO_FAILED",GameNeuroService.failureCode(Map.of("error","NEURO_VIDEO_FAILED: provider response")));
        assertEquals("NEURO_GENERATION_ERROR",GameNeuroService.failureCode(Map.of("error","provider response")));
    }
    @Test void captureRequiresAnOpponentAndActiveRealTarget() {
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        var state=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(Matches.BOB,Matches.DAN),60);
        Matches.start(engine,state,List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        assertTrue(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.BOB));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.ANN,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.DAN,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.CAT));
    }
}
