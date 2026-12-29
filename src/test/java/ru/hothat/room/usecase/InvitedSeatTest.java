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
    @Test void releasingTheFirstBotLeavesTheSecondInPlaceEvenAfterShuffling() {
        var a = RoomTeam.builder().teamId("a").memberUids(List.of("removed","bot")).build();
        var b = RoomTeam.builder().teamId("b").memberUids(List.of("p","q")).build();
        var bot = RoomPlayer.builder().uid("bot").teamId("a").isTestBot(true).build();
        assertTrue(RoomSeats.free(a, List.of(bot), 0, 1L));
        assertFalse(RoomSeats.free(a, List.of(bot), 1, 1L));
        var draw = DrawRoomTeamsUseCase.drawPairs(List.of("q","p","bot"), List.of(a,b),
                java.util.Set.of("removed"), false);
        assertEquals(List.of("removed","q"), draw.membersByTeam().get("a"));
        assertEquals(List.of("p","bot"), draw.membersByTeam().get("b"));
    }

    @Test void fivePlayersAndThreeTeamsDrawTwoWholePairsAndOneSpectator() {
        var teams = List.of("a","b","c").stream().map(id -> RoomTeam.builder().teamId(id).build()).toList();
        var draw = DrawRoomTeamsUseCase.drawPairs(List.of("1","2","3","4","5"),teams,java.util.Set.of(),false);
        assertEquals(List.of("5"), draw.benched());
        assertEquals(List.of("1","2"), draw.membersByTeam().get("a"));
        assertEquals(List.of("3","4"), draw.membersByTeam().get("b"));
    }
}
