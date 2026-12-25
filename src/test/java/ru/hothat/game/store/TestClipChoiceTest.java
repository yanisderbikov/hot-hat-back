package ru.hothat.game.store;

import org.junit.jupiter.api.Test;
import ru.hothat.game.api.dto.MatchStartIntent;
import ru.hothat.game.api.dto.StartMatchRequestDTO;
import ru.hothat.model.room.Room;

import static org.junit.jupiter.api.Assertions.*;

class TestClipChoiceTest {
    @Test void onlyOneTestGameHasPermission() {
        Room room = Room.builder().isTestRoom(true).recordGame(true).gameNumber(1).build();
        MatchSession session = new MatchSession(null, null, null, room);
        assertFalse(room.allowsHighlights(1));
        session.selectTestClip(true);
        assertTrue(room.allowsHighlights(1));
        assertFalse(room.allowsHighlights(2));
        session.state().setGameNumber(2);
        session.selectTestClip(false);
        assertFalse(room.allowsHighlights(2));
        assertNull(room.getTestClipGameNumber());
        assertTrue(room.getRecordGame());
    }

    @Test void ordinaryGamesIgnoreTestChoiceAndOldClientsDefaultToOffInTests() {
        Room room = Room.builder().gameNumber(1).build();
        MatchSession session = new MatchSession(null, null, null, room);
        session.selectTestClip(false);
        assertTrue(room.allowsHighlights(1));
        session.selectTestClip(true);
        assertNull(room.getTestClipGameNumber());
        assertTrue(room.allowsHighlights(2));
        assertFalse(new StartMatchRequestDTO(MatchStartIntent.FIRST_GAME).testClip());
    }
}
