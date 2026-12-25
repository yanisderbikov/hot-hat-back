package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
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
}
