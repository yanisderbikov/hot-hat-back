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

    @Test void leavingTestGuestRestoresOriginalBotSeatAndLoadout() {
        var read = mock(GetterRoom.class);
        var write = mock(SaverRoom.class);
        var seats = new RoomSeats(read, write, null);
        var room = Room.builder().id("test").phase("setup").isTestRoom(true).build();
        var data = java.util.Map.of("teamId", "a", "memeLoadout", List.of("test"));
        room.getTestBotRuntime().put(RoomSeats.REPLACEMENTS, java.util.Map.of("guest",
                java.util.Map.of("marker", "bot", "reservation", data)));
        var team = RoomTeam.builder().teamId("a").memberUids(List.of("host","guest")).secondSeatUid("guest").build();
        when(read.getTeams("test")).thenReturn(List.of(team));
        seats.releaseOnDeparture(room, "guest");
        assertEquals(List.of("host","bot"), team.getMemberUids());
        assertEquals("bot", team.getSecondSeatUid());
        assertEquals(java.util.Map.of("bot",data), room.getTestBotRuntime().get("__releasedBotSeats"));
        assertFalse(room.getTestBotRuntime().containsKey(RoomSeats.REPLACEMENTS));
    }

    @Test void dissolvingMixedPairPreservesHumanAndRemovesBotAndReservation() {
        var read = mock(GetterRoom.class);
        var write = mock(SaverRoom.class);
        var guard = mock(RoomAccessGuard.class);
        var user = new ru.hothat.config.HotHatUser("host","","",false,false,false);
        var room = Room.builder().id("r").phase("setup").isTestRoom(true).teamOrder(List.of("a","b"))
                .testBotIds(List.of("bot","next")).build();
        room.getTestBotRuntime().put("__releasedBotSeats", java.util.Map.of("x",java.util.Map.of("teamId","a")));
        var team = RoomTeam.builder().teamId("a").build();
        var other = RoomTeam.builder().teamId("b").order(1).build();
        var human = RoomPlayer.builder().uid("host").teamId("a").build();
        var bot = RoomPlayer.builder().uid("bot").teamId("a").isTestBot(true).build();
        when(guard.requireHostRoomForWrite(user,"r")).thenReturn(room);
        when(read.getTeam("r","a")).thenReturn(java.util.Optional.of(team));
        when(read.getTeams("r")).thenReturn(List.of(other));
        when(read.getPlayers("r")).thenReturn(List.of(human,bot));
        new DeleteRoomTeamUseCase(guard,read,write).run(user,"r","a");
        assertNull(human.getTeamId());
        verify(write).savePlayer(human);
        verify(write).deletePlayer("r","bot");
        verify(write, never()).deletePlayer("r","host");
        assertEquals(List.of("b"),room.getTeamOrder());
        assertEquals(List.of("next"),room.getTestBotIds());
        assertEquals(0, other.getOrder().intValue());
        assertFalse(room.getTestBotRuntime().containsKey("__releasedBotSeats"));
    }
}
