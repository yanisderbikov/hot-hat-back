package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import ru.hothat.e2e.support.ApiClient;
import ru.hothat.e2e.support.E2ETest;
import ru.hothat.e2e.support.Player;
import ru.hothat.game.words.SlipDeck;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RoomWordsE2ETest extends E2ETest {
    @Test
    void simultaneousDrawsRemainPrivateAndSubmittedOnlyOnce() throws Exception {
        Player host = registerArmed("Anya");
        Player guest = registerArmed("Boris");
        ApiClient.Response created = api.post("/api/v2/room", host.token(), Map.of("name", "Слова", "capacity", 4));
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        String room = created.text("/room/roomId");
        ApiClient.Response joined = api.put("/api/v2/room/" + room + "/players/me", guest.token(), Map.of());
        assertThat(joined.status()).as(joined.raw()).isEqualTo(200);
        String path = "/api/v2/game/" + room + "/word-submissions/";
        CyclicBarrier start = new CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return draw(path, host);
            });
            var second = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return draw(path, guest);
            });
            List<String> mine = first.get(40, TimeUnit.SECONDS);
            List<String> theirs = second.get(40, TimeUnit.SECONDS);
            var keys = new HashSet<String>();
            for (var batch : List.of(mine, theirs)) {
                assertThat(batch).hasSize(10);
                for (String slip : batch) {
                    assertThat(slip.split(" ").length).isBetween(1, 3);
                    assertThat(keys.add(SlipDeck.key(slip))).as(slip).isTrue();
                }
            }
            var saved = api.put(path + "me", host.token(), Map.of("words", mine));
            assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
            assertThat(saved.number("/total")).isEqualTo(10);
            theirs.add(mine.get(0));
            var other = api.put(path + "me", guest.token(), Map.of("words", theirs));
            assertThat(other.status()).as(other.raw()).isEqualTo(200);
            assertThat(other.number("/mine")).isEqualTo(10);
            assertThat(other.number("/total")).isEqualTo(20);
            assertThat(other.at("/words").size()).isEqualTo(10);
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> draw(String base, Player player) {
        ApiClient.Response response = api.post(base + "generate", player.token(), Map.of("current", List.of()));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        assertThat(response.body().size()).isEqualTo(1);
        List<String> result = new ArrayList<>();
        response.at("/words").forEach(word -> result.add(word.asText()));
        return result;
    }
}
