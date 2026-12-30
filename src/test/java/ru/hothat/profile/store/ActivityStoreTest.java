package ru.hothat.profile.store;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static ru.hothat.profile.store.ActivityStore.*;

class ActivityStoreTest {
    @Test void existingHistoryIsQuietButActionableInvitesRemain() {
        var clip=new Subject("clip","g");
        var invite=new Subject("invite","team");
        var live=Map.of(clip,"1",invite,"1");
        assertEquals("invite",diff(live,Map.of(),true).get(0).kind());
        assertEquals(1,diff(live,Map.of(),true).size());
        assertEquals(1,diff(live,Map.of(clip,"1"),false).size());
        assertTrue(diff(live,live,false).isEmpty());
    }
    @Test void revisionsAreScopedToPartnerAndSeason() {
        var rank=new Subject("rank","classic/ru/42");
        var pair=new Subject("pair","partner/19");
        var live=Map.of(rank,"3",pair,"room/2");
        assertEquals(1,diff(live,Map.of(),false).size());
        assertEquals(2,diff(live,Map.of(rank,"4",pair,"room/1"),false).size());
        assertTrue(diff(Map.of(rank,"3"),live,false).isEmpty());
    }

    @Test void previewDoesNotNeedGamesOrChangeRealReadMarkers(){
        var seen=Map.of(new Subject("demo134","friends"),"1",new Subject("clip","real"),"1");
        assertTrue(previewEvents(false,Map.of()).isEmpty());
        assertEquals(6,previewEvents(true,Map.of(new Subject("demo131","friends"),"1")).size());
        var notes=previewEvents(true,seen);
        assertEquals(5,notes.size());
        assertTrue(notes.stream().allMatch(n->"demo134".equals(n.kind())));
        assertEquals(java.util.Set.of("favorite","partners","appeal","tactics","team"),
            notes.stream().map(Update::key).collect(java.util.stream.Collectors.toSet()));
        var all=new java.util.HashMap<>(seen);
        for(var n:notes)all.put(new Subject(n.kind(),n.key()),n.revision());
        assertTrue(previewEvents(true,all).isEmpty());
        assertTrue(diff(Map.of(new Subject("clip","real"),"1"),all,false).isEmpty());
    }
}
