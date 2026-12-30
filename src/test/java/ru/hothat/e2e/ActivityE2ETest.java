package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import ru.hothat.e2e.support.E2ETest;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ActivityE2ETest extends E2ETest {
    private static final String URL="/api/v2/profile/me/activity";

    @Test void realRequestIsOnlyClearedByItsRecipientForTheCorrectRevision() {
        var a=register("Oleg");
        var b=register("Olga");
        var base=api.get(URL,b.token());
        assertThat(base.status()).as(base.raw()).isEqualTo(200);
        assertThat(base.body().size()).isZero();
        assertThat(api.post("/api/v2/friends/requests/by-nickname",a.token(),
                Map.of("nickname",b.nickname())).status()).isEqualTo(201);
        var current=api.get(URL,b.token());
        assertThat(current.text("/0/kind")).isEqualTo("friend");
        var key=current.text("/0/key");
        var mark=Map.of("kind","friend","key",key,"revision","1");
        api.put(URL,a.token(),mark);
        api.put(URL,b.token(),Map.of("kind","friend","key",key,"revision","0"));
        assertThat(api.get(URL,b.token()).body().size()).isOne();
        assertThat(api.put(URL,b.token(),mark).status()).isBetween(200,204);
        assertThat(api.get(URL,b.token()).body().size()).isZero();
        assertThat(api.get("/api/v2/friends/requests/incoming",b.token()).text("/items/0/id")).isEqualTo(key);
    }
}
