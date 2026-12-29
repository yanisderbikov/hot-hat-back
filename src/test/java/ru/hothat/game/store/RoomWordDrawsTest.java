package ru.hothat.game.store;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.usecase.GenerateWordsUseCase;
import ru.hothat.game.words.SlipDeck;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomWordSubmission;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoomWordDrawsTest {
    private final Room room = Room.builder().id("room").createdBy("owner").build();
    private final Map<String, RoomWordSubmission> rows = new HashMap<>();
    private final GetterRoom reader = mock(GetterRoom.class);
    private final SaverRoom writer = mock(SaverRoom.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RoomWordDraws draws = new RoomWordDraws(reader, writer, jdbc);
    private final LegacyWordSubmissionAdapter saved = new LegacyWordSubmissionAdapter(reader, writer);

    RoomWordDrawsTest() {
        when(reader.getWordSubmissions("room")).thenAnswer(i -> List.copyOf(rows.values()));
        when(reader.getById("room")).thenReturn(Optional.of(room));
        when(writer.saveWordSubmission(any())).thenAnswer(i -> {
            RoomWordSubmission row = i.getArgument(0);
            rows.put(row.getSubmissionId(), row);
            return row;
        });
    }

    @Test
    void reservationsArePrivateAndDoNotCountUntilSaved() {
        var taken = new HashSet<String>();
        for (int i = 0; i < 10; i++) {
            var mine = new ArrayList<String>();
            String uid = "u" + i;
            for (int batch = 0; batch < 10; batch++) {
                var next = draws.suggest(room, uid, mine, null);
                assertEquals(10, next.size());
                next.forEach(s -> assertTrue(taken.add(SlipDeck.key(s))));
                mine.addAll(next);
            }
            assertTrue(draws.suggest(room, uid, mine, null).isEmpty());
            assertEquals(0, saved.read("room", uid).size());
            assertEquals(0, saved.total("room"));
        }
        var entries = new HashMap<>(rows);
        entries.forEach((uid, row) -> saved.write("room", uid, row.getGeneratedDraft(), false));
        assertEquals(1000, saved.total("room"));
        assertEquals(1000, room.getWordCount());
        assertEquals(1000, saved.collect("room", 1000).size());
    }

    @Test
    void duplicateSubmissionsAndOlderSavedDuplicatesCountOnce() {
        saved.write("room", "a", List.of("Ёлка", "Письмо   домой"), false);
        var result = saved.write("room", "b", List.of("«ЕЛКА»", "письмо\u00a0домой!", "река"), false);
        assertEquals(List.of("река"), result.words());
        assertEquals(3, result.total());
        rows.get("a").getWords().add("Река");
        assertEquals(3, saved.total("room"));
        assertEquals(2, saved.collect("room", 2).size());
        assertEquals(0, saved.collect("room", 0).size());
    }

    @Test
    void testRoomsAndRematchesAvoidTheLastFiveBatchesAndPreservePeople() {
        var history = new AtomicReference<>("");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq("owner"))).thenAnswer(i -> history.get());
        when(jdbc.update(anyString(), anyString(), eq("owner"))).thenAnswer(i -> {
            history.set(i.getArgument(1));
            return 1;
        });
        var seen = new HashSet<String>();
        for (int i = 0; i < 6; i++) {
            if ((i % 2) == 0) {
                rows.clear();
                saved.write("room", "owner", List.of("Море"), false);
                draws.prepareTest(room);
            } else {
                draws.refreshTest("room");
            }
            assertEquals(List.of("Море"), saved.read("room", "owner"));
            assertEquals(31, saved.total("room"));
            var words = rows.get("test-bots").getWords();
            assertEquals(30, words.size());
            words.forEach(s -> assertTrue(seen.add(SlipDeck.key(s))));
        }
        assertEquals(150, history.get().lines().count());
    }

    @Test
    void locksRoomBeforeGenerationAndRejectsLateOrRankedRequests() {
        MatchRoomRepo repo = mock(MatchRoomRepo.class);
        when(repo.lock("room")).thenReturn(Optional.of(room));
        var service = new GenerateWordsUseCase(repo, draws);
        var player = new HotHatUser("a", "", "", false, false, false);
        var request = new GenerateWordsUseCase.DrawRequest(List.of(), List.of());
        assertEquals(10, service.run(player, "room", request).words().size());
        room.setRanked(true);
        assertThrows(ApiException.class, () -> service.run(player, "room", request));
        room.setRanked(false);
        room.setPhase("active");
        assertThrows(ApiException.class, () -> service.run(player, "room", request));
        verify(repo, times(3)).lock("room");
    }
}
