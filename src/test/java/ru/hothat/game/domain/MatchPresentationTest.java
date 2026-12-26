package ru.hothat.game.domain;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class MatchPresentationTest {
    @Test void slowSecondScreenBlocksEverybodyAndDuplicateAckDoesNotRestartTheClock() {
        MatchState s=new MatchState("r",true,true,false,Set.of("scripted"),60);
        s.setRosters(Map.of("a", List.of("one","ai-gpt-live-123"), "b", List.of("two","scripted")));
        s.awaitPresentation();
        assertEquals(Set.of("one","two"),s.getPendingScreens());
        assertFalse(s.screenPresented("spectator",50));
        assertTrue(s.screenPresented("one",100));
        assertTrue(s.waitingForScreens(30100));
        assertTrue(s.screenPresented("two",31000));
        assertFalse(s.screenPresented("two",32500));
        assertTrue(s.waitingForScreens(32499));
        assertFalse(s.waitingForScreens(32500));
        assertEquals(32500,s.getSceneEpochMs());
        assertTrue(MatchState.waitingForScreens(Map.of("pendingScreens",List.of("one")),50000));
        assertTrue(MatchState.waitingForScreens(Map.of("sceneEpochMs",32500L),31000));
        s.awaitPresentation();
        assertTrue(s.waitingForScreens(40000));
    }
}
