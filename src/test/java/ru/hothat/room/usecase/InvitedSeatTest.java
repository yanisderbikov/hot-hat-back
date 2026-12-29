package ru.hothat.room.usecase;

import org.junit.jupiter.api.Test;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InvitedSeatTest {
    @Test void secondSeatCanBeFilledBeforeFirstAndLateAcceptanceDoesNotDisplaceAnyone() {
        var read = mock(GetterRoom.class);
        var write = mock(SaverRoom.class);
        var seats = new RoomSeats(read, write, null);
        var room = Room.builder().id("room").build();
        var a = RoomTeam.builder().teamId("a").build();
        var b = RoomTeam.builder().teamId("b").build();
        long now = System.currentTimeMillis();
        var people = new ArrayList<RoomPlayer>();
        when(read.getPlayers("room")).thenReturn(people);
        when(read.getTeams("room")).thenReturn(List.of(a, b));
        for (String uid : List.of("one", "two", "three")) {
            var p = RoomPlayer.builder().uid(uid).lastSeenAt(now).build();
            people.add(p);
            seats.assignInvite(room, p, "a", 1, now);
            if (people.size() == 1) {
                assertFalse(RoomSeats.free(a, people, 1, now));
                assertTrue(RoomSeats.free(a, people, 0, now));
            }
        }
        assertEquals(List.of("two", "one"), a.getMemberUids());
        assertEquals(List.of("three"), b.getMemberUids());
        assertEquals("b", people.get(2).getTeamId());
        seats.assignInvite(room, people.get(2), "a", 1, now);
        verify(write, times(3)).savePlayer(any());
    }
}
