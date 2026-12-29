package ru.hothat.game.store;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.game.words.SlipDeck;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomWordSubmission;
import ru.hothat.repository.GetterRoom;
import ru.hothat.repository.SaverRoom;

import java.util.*;

/** Вызывается только после взятия блокировки комнаты, до конца той же транзакции. */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class RoomWordDraws {
    private static final int TEST_COUNT = 30;
    private static final int PLAYER_LIMIT = 100;
    private final GetterRoom reader;
    private final SaverRoom writer;
    private final JdbcTemplate jdbc;

    private static SlipDeck deck(Room room) {
        String language = room.getGameLanguage();
        return SlipDeck.forLanguage(language == null || language.isBlank() ? room.getDivisionLanguage() : language);
    }

    static Set<String> keys(List<String> words) {
        Set<String> keys = new HashSet<>();
        if (words != null) for (String word : words) {
            String key = SlipDeck.key(word);
            if (!key.isEmpty()) keys.add(key);
        }
        return keys;
    }

    private static Set<String> occupied(List<RoomWordSubmission> rows) {
        Set<String> blocked = new HashSet<>();
        for (RoomWordSubmission row : rows) {
            blocked.addAll(keys(row.getWords()));
            blocked.addAll(keys(row.getGeneratedDraft()));
        }
        return blocked;
    }

    public List<String> suggest(Room room, String uid, List<String> current, List<String> recent) {
        List<RoomWordSubmission> rows = reader.getWordSubmissions(room.getId());
        RoomWordSubmission mine = rows.stream().filter(row -> uid.equals(row.getSubmissionId())).findFirst()
                .orElseGet(() -> RoomWordSubmission.builder().roomId(room.getId()).submissionId(uid).build());
        Set<String> own = keys(current);
        own.addAll(keys(mine.getWords()));
        int count = Math.min(10, PLAYER_LIMIT - own.size());
        if (count <= 0) return List.of();
        Set<String> blocked = occupied(rows);
        blocked.addAll(own);
        List<String> result = deck(room).draw(count, blocked, keys(recent));
        // Не сохраняем введённый вручную текст и историю браузера. Удерживаем только
        // свои уже выданные варианты, которые остались в редакторе, плюс новую порцию.
        List<String> pending = new ArrayList<>();
        for (String previous : mine.getGeneratedDraft()) {
            if (own.contains(SlipDeck.key(previous))) pending.add(previous);
        }
        pending.addAll(result);
        mine.setGeneratedDraft(pending);
        writer.saveWordSubmission(mine);
        return result;
    }

    public void refreshTest(String roomId) {
        Room room = reader.getById(roomId).orElseThrow();
        List<RoomWordSubmission> rows = reader.getWordSubmissions(roomId);
        rows.stream().filter(row -> "test-bots".equals(row.getSubmissionId())
                        && Boolean.TRUE.equals(row.getIsTestBotSubmission())).findFirst()
                .ifPresent(row -> fillTest(room, rows, row));
    }

    public void prepareTest(Room room) {
        fillTest(room, reader.getWordSubmissions(room.getId()), RoomWordSubmission.builder()
                .roomId(room.getId()).submissionId("test-bots").isTestBotSubmission(true).build());
    }

    private void fillTest(Room room, List<RoomWordSubmission> rows, RoomWordSubmission test) {
        String host = room.getTestOwnerUid() == null ? room.getCreatedBy() : room.getTestOwnerUid();
        // Хозяин может открыть две тестовые комнаты сразу. Лочим его историю после комнаты.
        jdbc.update("insert into hat_test_draw(host_uid) values (?) on conflict do nothing", host);
        String previous = jdbc.queryForObject("select recent_keys from hat_test_draw where host_uid = ? for update",
                String.class, host);
        List<String> history = previous == null || previous.isBlank() ? List.of() : previous.lines().toList();
        Set<String> blocked = occupied(rows);
        blocked.addAll(history);
        List<String> fresh = deck(room).draw(TEST_COUNT, blocked, Set.of());
        if (fresh.size() != TEST_COUNT) throw new IllegalStateException("Not enough unique test slips");
        List<String> next = new ArrayList<>();
        fresh.forEach(word -> next.add(SlipDeck.key(word)));
        next.addAll(history.subList(0, Math.min(history.size(), 4 * TEST_COUNT)));
        jdbc.update("update hat_test_draw set recent_keys = ? where host_uid = ?", String.join("\n", next), host);
        test.setWords(new ArrayList<>(fresh));
        test.setCount(fresh.size());
        writer.saveWordSubmission(test);
    }
}
