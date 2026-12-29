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
    @Test void partnersMustBothAcceptAndTrainOutsideRanking() {
        var a=register("Andrey");
        var b=register("Margo");
        String friends="/api/v2/friends/requests";
        String team="/api/v2/team";
        String practice="/api/v2/practice/team";
        assertThat(api.post(practice,a.token(),Map.of()).status()).isEqualTo(409);
        var offer=api.post(friends+"/by-nickname",a.token(),Map.of("nickname","Margo"));
        assertThat(offer.status()).as(offer.raw()).isBetween(200,204);
        String id=api.get(friends+"/incoming",b.token()).text("/items/0/id");
        var accepted=api.post(friends+"/"+id+"/acceptance",b.token(),null);
        assertThat(accepted.status()).as(accepted.raw()).isBetween(200,204);
        var create=api.post(team,a.token(),Map.of("name","TeamSpark","partnerNickname","Margo"));
        assertThat(create.status()).as(create.raw()).isBetween(200,204);
        String invite=api.get(team+"/invites",b.token()).text("/items/0/inviteId");
        var confirm=api.post(team+"/invites/"+invite+"/acceptance",b.token(),null);
        assertThat(confirm.status()).as(confirm.raw()).isBetween(200,204);
        var ready=api.post(practice,a.token(),Map.of());
        assertThat(ready.status()).as(ready.raw()).isEqualTo(200);
        assertThat(ready.text("/state")).isEqualTo("waiting");
        assertThat(api.get(practice,b.token()).text("/state")).isEqualTo("invited");
        var match=api.post(practice,b.token(),Map.of());
        assertThat(match.status()).as(match.raw()).isEqualTo(200);
        String room=match.text("/roomId");
        assertThat(api.get(practice,a.token()).text("/roomId")).isEqualTo(room);
        var game=api.post("/api/v2/game/"+room,b.token(),Map.of("intent","FIRST_GAME"));
        assertThat(game.status()).as(game.raw()).isEqualTo(201);
        var seats=game.at("/match/rosters");
        assertThat(seats.toString().split("ai-gpt-live-",-1)).hasSize(3);
        assertThat(seats.toString()).contains(a.uid(),b.uid());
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

    private String guest() {
        return api.anonymousPost("/api/v2/auth/sessions/guest",Map.of()).text("/tokens/accessToken");
    }

    @Test void visitorPlaysRealMatchButCannotOrderReplacement() {
        String token=guest();
        var room=api.post("/api/v2/practice/solo",token,Map.of());
        assertThat(room.status()).as(room.raw()).isEqualTo(200);
        String id=room.text("/roomId");
        var snapshot=api.get("/api/v2/room/"+id,token);
        assertThat(snapshot.status()).as(snapshot.raw()).isEqualTo(200);
        assertThat(snapshot.raw()).contains("sabotage");
        assertThat(api.get("/api/v2/room/"+id,guest()).status()).isIn(403,404);
        var game=api.post("/api/v2/game/"+id,token,Map.of("intent","FIRST_GAME"));
        assertThat(game.status()).as(game.raw()).isEqualTo(201);
        assertThat(game.number("/wordCount")).isEqualTo(30);
        assertThat(api.get("/api/v2/game/"+id+"/neuro",token).status()).isEqualTo(403);
        assertThat(api.get("/api/v2/highlights/games",token).status()).isEqualTo(403);
        assertThat(api.post("/api/v2/highlights/room/"+id+"/1/session",token,
                Map.of("capture",true,"viewerOnly",false,"consent",false)).status()).isEqualTo(403);
        assertThat(api.get("/api/v2/highlights/games",register("Nastya").token()).status()).isEqualTo(200);
    }

    @Test void tenDistinctVisitorsOnly() {
        String route="/api/v2/practice/quick";
        String first=guest();
        assertThat(api.post(route,register("Anna").token(),Map.of()).status()).isEqualTo(403);
        api.post(route,first,Map.of());
        assertThat(api.post(route,first,Map.of()).number("/players")).isEqualTo(1);
        api.post(route,guest(),Map.of());
        assertThat(api.post(route,guest(),Map.of()).number("/players")).isEqualTo(3);
        for(int i=4;i<=9;i++) assertThat(api.post(route,guest(),Map.of()).number("/players")).isEqualTo(i);
        var room=api.post(route,guest(),Map.of());
        assertThat(room.number("/players")).isEqualTo(10);
        assertThat(room.status()).as(room.raw()).isEqualTo(200);
        String id=room.text("/roomId");
        assertThat(api.post(route,first,Map.of()).text("/roomId")).isEqualTo(id);
        var game=api.post("/api/v2/game/"+id,first,Map.of("intent","FIRST_GAME"));
        assertThat(game.status()).as(game.raw()).isEqualTo(201);
        assertThat(game.at("/match/rosters").size()).isEqualTo(5);
        assertThat(game.at("/match/rosters").toString()).doesNotContain("ai-gpt-live-");
    }
}
