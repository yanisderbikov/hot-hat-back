package ru.hothat.game.usecase;

import org.junit.jupiter.api.Test;
import ru.hothat.config.ApiException;
import java.util.Collections;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class NeuroTraceTest {
    @Test void eventsAreIsolatedByRoomAndNeverChangeGameState(){
        String a=NeuroTrace.ref("one","player");
        assertEquals(a,NeuroTrace.ref("one","player"));
        assertNotEquals(a,NeuroTrace.ref("two","player"));
        assertNotEquals(a,NeuroTrace.ref("one","other"));
        assertFalse(a.contains("player"));
        var p=new NeuroTrace.Point("scene_finished","invalid","bad","untrusted\ntext",200,500,10000,1,7L);
        NeuroTrace.record("one","player",new NeuroTrace.Batch(List.of(p)));
        assertThrows(ApiException.class,()->NeuroTrace.record("one","player",new NeuroTrace.Batch(Collections.nCopies(21,p))));
        assertEquals("-",NeuroTrace.order(p.id()));
        assertEquals("-",NeuroTrace.code(p.code()));
        assertEquals("-",NeuroTrace.event(p.eventId()));
        assertEquals("NEURO_GAME_BUSY",NeuroTrace.code("NEURO_GAME_BUSY"));
        assertEquals("sab_123",NeuroTrace.event("sab_123"));
    }
    @Test void logsWithoutChangingTheOriginalRejectionOrReturningAFalseSuccess(){
        var reason=ApiException.of("NEURO_GAME_BUSY",409);
        var thrown=assertThrows(ApiException.class,()->NeuroTrace.action("order","r","a","id",()->{throw reason;}));
        assertSame(reason,thrown);
        assertEquals("ok",NeuroTrace.action("order","r","a","id",()->"ok"));
    }
}
