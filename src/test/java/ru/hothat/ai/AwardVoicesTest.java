package ru.hothat.ai;
import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.MatchState;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AwardVoicesTest {
    @Test void onlyPartnerOrHostOfAllBotTeamCanStop(){
        String a="ai-gpt-live-a",b="ai-gpt-live-b",c="ai-gpt-live-c";
        MatchState g=new MatchState("r",false,true,false,Set.of(a,b,c),60);
        g.setRosters(Map.of("one",List.of("host","v"),"two",List.of("p",a),"three",List.of(b,c)));
        assertTrue(AwardVoices.mayStop(g,"host","p",a));
        assertFalse(AwardVoices.mayStop(g,"host","host",a));
        assertFalse(AwardVoices.mayStop(g,"host","p",b));
        assertTrue(AwardVoices.mayStop(g,"host","host",b));
        assertTrue(AwardVoices.mayStop(g,"host","host",c));
        assertFalse(AwardVoices.mayStop(g,"host","host","fake"));
    }
    @Test void grantExclusionExpiryAndOneSharedReminder(){
        var f=new AwardVoices.Floor();
        assertTrue(f.take("a","hello",6000,60000));
        assertFalse(f.take("b","named",6030,60000));
        assertTrue(f.take("a","hold",7200,60000));
        assertFalse(f.take("b","hello",12000,60000));
        assertTrue(f.take("b","named",12500,60000));
        assertTrue(f.take("a","clip",30000,60000));
        assertFalse(f.take("b","clip",35000,60000));
        assertFalse(f.take("b","reply",55000,60000));
        assertTrue(f.take("b","bye",55100,60000));
        assertFalse(f.take("b","bye",58000,60000));
        assertFalse(f.take("a","bye",60000,60000));
    }
    @Test void sessionDeadlineIsFromReservationNeverFromReconnect(){
        var s=AiVoiceSession.builder().createdAt(Instant.EPOCH).startedAt(Instant.ofEpochSecond(6))
            .status("running").turnKey(AwardVoices.PREFIX+"a").mode("smalltalk").build();
        assertTrue(AwardVoices.live(s,59999));
        assertFalse(AwardVoices.live(s,60000));
        s.setStatus("stopping");
        assertFalse(AwardVoices.live(s,15000));
    }
}
