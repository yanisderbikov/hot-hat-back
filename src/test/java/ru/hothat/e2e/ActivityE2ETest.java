package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import ru.hothat.e2e.support.E2ETest;
import java.util.Map;
import java.util.List;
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

    @Test void scrollingAcknowledgesOnlyExactEventsForTheViewer(){
        var viewer=register("Nina");
        var sender=register("Vera");
        var other=register("Nika");
        String token=viewer.token();
        for(var from:List.of(sender,other))
            assertThat(api.post("/api/v2/friends/requests/by-nickname",from.token(),
                    Map.of("nickname",viewer.nickname())).status()).isEqualTo(201);
        var feed=api.get(URL,token);
        assertThat(feed.body().size()).isEqualTo(2);
        var one=Map.of("kind","friend","key",feed.text("/0/key"),"revision","1");
        var two=Map.of("kind","friend","key",feed.text("/1/key"),"revision","1");
        var stale=Map.of("kind","friend","key",feed.text("/1/key"),"revision","0");
        var batch=Map.of("items",List.of(one,two));
        api.put(URL+"/viewed",sender.token(),batch);
        assertThat(api.get(URL,token).body().size()).isEqualTo(2);
        api.put(URL+"/viewed",token,Map.of("items",List.of(one,one,stale)));
        assertThat(api.get(URL,token).body().size()).isOne();
        assertThat(api.put(URL+"/viewed",token,batch).status()).isBetween(200,204);
        assertThat(api.get(URL,token).body().size()).isZero();
        assertThat(api.get("/api/v2/friends/requests/incoming",token).text("/items/0/id")).isNotBlank();
    }
}
