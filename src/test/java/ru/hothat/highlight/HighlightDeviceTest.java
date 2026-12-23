package ru.hothat.highlight;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.config.HotHatUser;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;
import ru.hothat.room.usecase.RoomAccessGuard;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HighlightDeviceTest {
    private final HotHatUser owner = new HotHatUser("owner","","",true,true,false);

    @Test void desktopCanRecordAndMobileHintsSurviveReducedUserAgents() {
        assertFalse(HighlightDevice.mobile("Mozilla/5.0 (Windows NT 10.0; Win64; x64)", "?0"));
        assertTrue(HighlightDevice.mobile("Mozilla/5.0 (Macintosh) Mobile/15E148", null));
        assertTrue(HighlightDevice.mobile("Mozilla/5.0 (iPhone)", null));
        assertTrue(HighlightDevice.mobile("Mozilla/5.0 (Linux; Android 9; SM-A530F)", "?0"));
        assertTrue(HighlightDevice.mobile(null, "?1"));
    }

    @Test void legacyAndroidOwnerCannotForceRecordingOrFinishByLeaving() {
        GameHighlights service=mock(GameHighlights.class);
        HighlightController api=new HighlightController(service);
        HttpServletRequest request=mock(HttpServletRequest.class);
        when(request.getHeader("User-Agent")).thenReturn("Android 9; SM-A530F");
        api.session(owner,"room",1,new HighlightController.Session(null,true,false),request);
        verify(service).session(owner,"room",1,null,true,true);
        api.finish(owner,"clip",new HighlightController.Finish(true),request);
        verify(service,never()).finish(owner,"clip",true);
    }

    @Test void phoneOnlyTestNeverInsertsAnEmptyClipEvenWhenCaptureIsRequested() {
        RoomAccessGuard guard=mock(RoomAccessGuard.class);
        Room room=mock(Room.class);
        when(room.getGameNumber()).thenReturn(2);
        when(room.getPhase()).thenReturn("active");
        when(room.getIsTestRoom()).thenReturn(true);
        when(guard.requireRoom("room")).thenReturn(room);
        when(guard.requireMember(owner,"room")).thenReturn(mock(RoomPlayer.class));
        ObjectStore store=mock(ObjectStore.class);
        when(store.configured()).thenReturn(true);
        JdbcTemplate db=mock(JdbcTemplate.class);
        GameHighlights service=new GameHighlights(db,store,mock(GetterRoom.class),guard);
        try {
            var result=service.session(owner,"room",2,null,true,true);
            assertEquals("no_recorder",result.get("status"));
            assertEquals(false,result.get("capture"));
            assertFalse(result.containsKey("id"));
            assertEquals(1,mockingDetails(db).getInvocations().size());
        } finally { service.shutdown(); }
    }
}
