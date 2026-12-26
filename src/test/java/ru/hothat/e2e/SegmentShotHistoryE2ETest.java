package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import ru.hothat.e2e.support.Player;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.e2e.support.E2ETest;
import ru.hothat.game.domain.SabotageEvent;
import ru.hothat.game.usecase.MatchEvents;
import ru.hothat.media.usecase.PrepareYoutubeMemeClipUseCase;
import ru.hothat.media.usecase.SegmentLibrary;
import ru.hothat.media.usecase.SegmentShotHistory;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SegmentShotHistoryE2ETest extends E2ETest {
    @Test
    void searchesFollowOnlyTheAuthenticatedPlayerAcrossMatches() {
        String url = "/api/v2/media/segments/recent-searches";
        String a = registerArmed("Anna").token();
        String b = registerArmed("Boris").token();
        for (int i=0; i<13; ++i)
            assertThat(api.post(url,a,Map.of("term","video " + i)).status()).isEqualTo(200);
        var latest = api.post(url,a,Map.of("term","  VIDEO    5 "));
        assertThat(latest.at("/terms/0").asText()).isEqualTo("VIDEO 5");
        var page = api.get(url,a);
        assertThat(page.at("/terms/1").asText()).isEqualTo("video 12");
        assertThat(page.at("/terms/11").asText()).isEqualTo("video 1");
        assertThat(page.at("/terms").size()).isEqualTo(12);
        assertThat(api.get(url,b).at("/terms").size()).isZero();
        for (int ms:List.of(0,7750,13750)) {
            var video=Map.of("id","shotTest001","title","Ролик","durationMs",31700,"startMs",ms);
            assertThat(api.post(url,a,Map.of("term","video","videos",List.of(video))).status()).isEqualTo(200);
        }
        assertThat(api.get(url,a).at("/videos").size()).isEqualTo(1);
        assertThat(api.get(url,a).number("/videos/0/startMs")).isEqualTo(13750);
        assertThat(api.get(url,b).at("/videos").size()).isZero();
        assertThat(api.post(url,a,Map.of("term","")).status()).isEqualTo(200);
        assertThat(api.get(url,a).at("/terms").size()).isZero();
        assertThat(api.get(url,a).at("/videos").size()).isZero();
    }

    @Test
    void catalogDeduplicatesByBytesAndKeepsThePlayersChoice() {
        var db=new JdbcTemplate(database());
        var token=registerArmed("Anna").token();
        String url="/api/v2/media/segments";
        String builtin="builtin-bmw-drugoy-ne-znayu";
        var pick=Map.of("id",builtin,"title","BMW","enabled",true);
        assertThat(api.post(url+"/pick",token,pick).status()).isEqualTo(200);
        assertThat(api.get(url+"?mine=true",token).text("/0/id")).isEqualTo(builtin);
        assertThat(api.get(url+"?division=en",token).at("").size()).isZero();
        assertThat(api.get(url+"?division=ru",token).at("/0/picked").asBoolean()).isTrue();
        var storage=mock(ObjectStore.class);
        var library=new SegmentLibrary(db,storage,mock(PrepareYoutubeMemeClipUseCase.class),
                new TransactionTemplate(new DataSourceTransactionManager(database())));
        for (int i=0;i<3;i++) {
            var id=java.util.UUID.randomUUID();
            db.update("""
                insert into v2.meme(id,slug,title,duration_ms,origin,status,published_at)
                values(?,?,'UniqueTitle',7000,'builtin','active',now())
                """,id,"meme-test"+i);
            db.update("""
                insert into v2.meme_asset(meme_id,kind,storage_key,content_type,state,uploaded_at,size_bytes)
                values(?,'video',?,'video/mp4','ready',now(),4500)
                """,id,"test"+i);
        }
        library.pick("viewer","meme-test0","Любимый",true);
        library.pick("viewer","meme-test1","Второй",true);
        db.update("""
            insert into v2.meme_digest select storage_key,stamp,'equal' from v2.meme_catalog
            where id in ('meme-test0','meme-test1')
            """);
        assertThat(library.list("viewer",false,"UniqueTitle",0)).hasSize(2);
        var mine=library.list("viewer",true,"",0);
        assertThat(mine).hasSize(1);
        assertThat(mine.get(0).picked()).isTrue();
        assertThat(library.list("other",true,"",0)).isEmpty();
        library.pick("viewer",mine.get(0).id(),"",false);
        assertThat(library.list("viewer",true,"",0)).isEmpty();
        assertThat(library.list("viewer",false,"UniqueTitle",0)).hasSize(2);
    }

    private MatchEvents.SabotageApplied shot(String event, String id, String uid) {
        return new MatchEvents.SabotageApplied("room",new SabotageEvent(event,"meme",id,null,null,uid,
                "Nick","target",1234,10000,1,null,null,null,null,null,null,null,null,null,null));
    }

    @Test
    void exactShotsArePrivateAndOnlyOneCopyIsPublished() {
        var db = new JdbcTemplate(database());
        var store = mock(ObjectStore.class);
        var youtube = mock(PrepareYoutubeMemeClipUseCase.class);
        when(store.configured()).thenReturn(true);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(database()));
        var library = new SegmentLibrary(db,store,youtube,tx);
        var history = new SegmentShotHistory(db,library);
        var member = new HotHatUser("member","","",true,false,false);
        var owner = new HotHatUser("owner","","",true,true,false);
        String video = "shotTest001";
        SegmentShotHistory.remember(video,"Ролик",31200L);
        var sent = shot("first","yt:"+video+":7520:10000",member.uid());
        history.accepted(sent);
        history.accepted(sent);
        history.accepted(shot("ignored","local",member.uid()));
        history.accepted(shot("second","yt:"+video+":7020:10000",owner.uid()));
        assertThatThrownBy(() -> history.list(member,true,"",0)).isInstanceOf(ApiException.class);
        assertThat(history.list(member,false,"ролик",0).items()).hasSize(1);
        var other = history.list(owner,true,"nick",0).items().get(0);
        assertThat(other.startMs()).isEqualTo(7520);
        assertThat(other.sourceMs()).isEqualTo(31200);
        assertThat(other.savedId()).isNull();
        verifyNoInteractions(youtube);
        byte[] bytes = new byte[4000];
        when(youtube.run(video,7.52)).thenReturn(bytes);
        String id = library.save(owner.uid(),video,7520,10000,"Момент");
        assertThat(history.list(member,false,"",0).items().get(0).savedId()).isEqualTo(id);
        assertThat(history.list(member,false,"",0).items().get(0).picked()).isFalse();
        assertThat(history.list(owner,false,"",0).items().get(0).savedId()).isNull();
        library.save(member.uid(),video,7520,10000,"Личное");
        verify(youtube,times(1)).run(video,7.52);
        verify(store,times(1)).put("segments/"+id+".mp4",bytes,"video/mp4");
        history.accepted(shot("third",id,member.uid()));
        var page = history.list(member,false,"",0);
        assertThat(page.items()).hasSize(2).allMatch(row -> row.picked() && row.startMs()==7520);
        assertThat(history.list(member,false,"",Long.parseLong(page.items().get(0).shotId())).items()).hasSize(1);
    }

    @Test
    void historyEndpointOnlyIncludesAcceptedShotsOfCaller() {
        var players=List.of(registerArmed("Anna"),registerArmed("Boris"),registerArmed("Vera"),registerArmed("Gleb"));
        Player host=players.get(0);
        String room=api.post("/api/v2/room",host.token(),Map.of(
                "name","История","capacity",4,"gameMode","sabotage")).text("/room/roomId");
        String lobby="/api/v2/room/"+room,game="/api/v2/game/"+room;
        for (Player guest:players.subList(1,4))
            assertThat(api.put(lobby+"/players/me",guest.token(),Map.of()).status()).isEqualTo(200);
        String red=api.post(lobby+"/teams",host.token(),Map.of("name","Красные")).text("/team/teamId");
        String blue=api.post(lobby+"/teams",host.token(),Map.of("name","Синие")).text("/team/teamId");
        for (int i=0;i<4;i++) {
            String token=players.get(i).token();
            assertThat(api.put(lobby+"/teams/"+(i<2?red:blue)+"/members/me",token,null).status()).isEqualTo(200);
        }
        for(int i=0;i<4;i++)
            assertThat(api.put(game+"/word-submissions/me",players.get(i).token(),Map.of("words",WORDS.get(i))).status()).isEqualTo(200);
        var started=api.post(game,host.token(),Map.of("intent","FIRST_GAME"));
        assertThat(started.status()).as(started.raw()).isEqualTo(201);
        presentScreens(room, started.number("/gameNumber"), players);
        String active=started.text("/match/currentTeamId");
        String uid=started.at("/match/rosters/"+active).get(0).asText();
        Player speaker=players.stream().filter(p->p.uid().equals(uid)).findFirst().orElseThrow();
        Player shooter=players.get(active.equals(red)?2:0);
        assertThat(api.post(game+"/turn",speaker.token(),null).status()).isEqualTo(201);
        String url="/api/v2/media/segments/history";
        var payload=Map.of("type","meme","memeId","yt:otherTest01:7520:10000");
        assertThat(api.post(game+"/sabotages",speaker.token(),payload).status()).isEqualTo(403);
        var shot=api.post(game+"/sabotages",shooter.token(),payload);
        assertThat(shot.status()).as(shot.raw()).isEqualTo(201);
        var page=api.get(url,shooter.token());
        assertThat(page.status()).as(page.raw()).isEqualTo(200);
        assertThat(page.at("/items").size()).isEqualTo(1);
        assertThat(page.number("/items/0/startMs")).isEqualTo(7520);
        assertThat(page.number("/items/0/durationMs")).isEqualTo(10000);
        assertThat(api.get(url,speaker.token()).at("/items").size()).isZero();
        assertThat(api.get(url+"?others=true",shooter.token()).status()).isEqualTo(403);
    }

    private static final List<List<String>> WORDS = List.of(
            List.of("Абажур", "Водопад", "Кофемолка", "Полынья", "Скрипка"),
            List.of("Батискаф", "Гербарий", "Дюна", "Ересь", "Жёлудь"),
            List.of("Заноза", "Изразец", "Кальян", "Лебёдка", "Мельница"),
            List.of("Наковальня", "Оазис", "Пряжка", "Ржавчина", "Сургуч"));

}
