package ru.hothat.game.store;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.MatchEngine;
import ru.hothat.model.room.Room;
import ru.hothat.support.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MatchReturnStoreTest {
    @Test void confirmedScreensAndWaitTimesSurviveSeparateRoomTransactions() {
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        var m=Matches.started(engine,"небо","море","лес");
        m.awaitPresentation();
        m.allPlayers().forEach(uid -> m.confirmScreen(uid,clock.millis(),0L));
        clock.advance(2000);
        engine.pauseForMissing(m,List.of(Matches.ANN,Matches.CAT),List.of("Аня","Катя"));
        assertTrue(m.confirmScreen(Matches.ANN,clock.millis(),m.getPauseStartedAtMs()));
        Room room = new Room();
        room.setId(m.getRoomId());
        MatchMapper.apply(m,room);
        var next=MatchMapper.toState(room);
        assertEquals(m.getSceneEpochMs(),next.getSceneEpochMs());
        assertEquals(m.getConfirmedReturns(),next.getConfirmedReturns());
        assertEquals(m.getDisconnectedSince(),next.getDisconnectedSince());
        assertEquals(m.getReturnScreenClients(),next.getReturnScreenClients());
        engine.resume(next);
        MatchMapper.apply(next,room);
        assertTrue(MatchMapper.toState(room).getDisconnectedSince().isEmpty());
        assertTrue(MatchMapper.toState(room).getConfirmedReturns().isEmpty());
    }
}
