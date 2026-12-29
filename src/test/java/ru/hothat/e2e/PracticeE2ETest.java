package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import ru.hothat.e2e.support.E2ETest;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class PracticeE2ETest extends E2ETest {
    @Test void soloReadyForNormalStart() {
        var host=register("Alisa");
        var room=api.post("/api/v2/practice/solo",host.token(),Map.of());
        assertThat(room.status()).as(room.raw()).isEqualTo(200);
        String id=room.text("/roomId");
        var game=api.post("/api/v2/game/"+id,host.token(),Map.of("intent","FIRST_GAME"));
        assertThat(game.status()).as(game.raw()).isEqualTo(201);
        assertThat(game.at("/match/rosters").size()).isEqualTo(2);
        assertThat(game.at("/match/rosters").toString().split("ai-gpt-live-",-1)).hasSize(4);
        assertThat(game.number("/wordCount")).isEqualTo(30);
    }
    @Test void progressAndOptOutAreIndependent() {
        var user=register("Liza");
        String path="/api/v2/profile/me/guide";
        var first=api.put(path,user.token(),Map.of("section","home"));
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        var second=api.put(path,user.token(),Map.of("section","off"));
        assertThat(second.at("/sections").size()).isEqualTo(2);
        var resumed=api.put(path,user.token(),Map.of("section","off","enabled",true));
        assertThat(resumed.text("/sections/0")).isEqualTo("home");
        assertThat(resumed.at("/sections").size()).isEqualTo(1);
    }
}
