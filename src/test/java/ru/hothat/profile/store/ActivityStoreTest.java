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
}
