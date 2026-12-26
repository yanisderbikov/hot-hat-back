package ru.hothat.game.api;

import java.util.*;
import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.*;
import ru.hothat.config.*;
import static org.junit.jupiter.api.Assertions.*;

class CampTimelineTest {
    @Test void commonFutureTickAndExclusiveTarget(){
        var m=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        m.getRosters().put("a",List.of("target","partner"));
        m.getRosters().put("b",List.of("sender","friend"));
        m.setSceneEpochMs(1000L);m.setTurnStartedAtMs(5000L);m.setCurrentTeamId("a");
        m.setExplainerUid("target");m.setPhase(MatchPhase.ACTIVE);m.setTurnId("turn");m.setGameNumber(2);
        var timeline=new CampTimeline();
        var rect=new CampTimeline.Rect(.31,.48,.58,.86);
        var owner=new HotHatUser("sender","","",true,true,false);
        var ask=new CampTimeline.Request(2,"turn",UUID.randomUUID().toString(),"banner","target",null,0,rect,List.of(rect));
        var cue=timeline.reserve(m,owner,ask,6000L);
        assertTrue(cue.at()>=7200L);
        assertEquals(cue,timeline.reserve(m,owner,ask,6070L));
        assertEquals(List.of(cue),timeline.current(m,6100L));
        var wash=new CampTimeline.Request(2,"turn",UUID.randomUUID().toString(),"wash","target",null,0,rect,List.of(rect));
        assertThrows(ApiException.class,()->timeline.reserve(m,owner,wash,6100L));
        m.setTurnId("next");assertTrue(timeline.current(m,6700L).isEmpty());
        var id=UUID.randomUUID().toString();
        timeline.reserve(m,owner,new CampTimeline.Request(2,"next",id,"wash","target",null,0,rect,List.of(rect)),7000L);
        var spray=new CampTimeline.Spray(2,id,.41,.82,false);
        assertThrows(ApiException.class,()->timeline.spray(m,owner,spray,16000L));
        var defender=new HotHatUser("target","","",false,false,false);
        assertTrue(timeline.spray(m,defender,spray,16000L).tick()>900L);
    }
}
