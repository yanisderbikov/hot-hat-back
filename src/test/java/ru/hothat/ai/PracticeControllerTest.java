package ru.hothat.ai;

import org.junit.jupiter.api.Test;
import ru.hothat.config.HotHatUser;
import ru.hothat.team.spi.RankedTeamPort;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PracticeControllerTest {
    private final PracticeRoomService service=mock(PracticeRoomService.class);
    private final PracticeController controller=new PracticeController(service);
    private final HotHatUser first=new HotHatUser("one","","",false,false,false);
    private final HotHatUser second=new HotHatUser("two","","",false,false,false);

    @Test void bothMustOptInAndDoubleClicksAreSafe() {
        when(service.activePair(anyString())).thenReturn(new RankedTeamPort.TeamSummary(
                "team","Двое","ru","active","one",List.of("one","two")));
        when(service.prepare(second,"one")).thenReturn("room");
        assertEquals("waiting",controller.ready(first).state());
        assertEquals("waiting",controller.ready(first).state());
        assertEquals("invited",controller.check(second).state());
        assertEquals("idle",controller.cancel(first).state());
        verify(service,never()).prepare(any(),any());
        controller.ready(first);
        assertEquals("room",controller.ready(second).roomId());
        assertEquals("room",controller.check(first).roomId());
        assertEquals("room",controller.ready(second).roomId());
        verify(service,times(1)).prepare(second,"one");
    }
    @Test void soloDoesNotDuplicateRoom() {
        when(service.prepare(first,null)).thenReturn("practice");
        assertEquals("practice",controller.solo(first).roomId());
        assertEquals("practice",controller.solo(first).roomId());
        verify(service,times(1)).prepare(first,null);
    }

    @Test void changingModeDoesNotReuseTheOtherRoom() {
        when(service.prepare(first,null,true)).thenReturn("quiet");
        when(service.prepare(first,null)).thenReturn("loud");
        assertEquals("quiet",controller.soloClassic(first).roomId());
        assertEquals("loud",controller.solo(first).roomId());
        assertEquals("quiet",controller.soloClassic(first).roomId());
        verify(service,times(1)).prepare(first,null,true);
    }
}
