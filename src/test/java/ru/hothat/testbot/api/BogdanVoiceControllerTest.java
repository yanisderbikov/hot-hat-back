package ru.hothat.testbot.api;
import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.SabotageEvent;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class BogdanVoiceControllerTest {
    private MatchState state(boolean testRoom,String type,String attacker) {
        var s=new MatchState("hat-0123456789abcdef",!testRoom,testRoom,false,Set.of("bot"),60);
        s.setPhase(MatchPhase.ACTIVE);s.setGameNumber(1);s.setExplainerUid("target");
        s.setRosters(Map.of("a",List.of("target","other")));
        s.getLocks().setVoiceUntil(31000);
        s.setLastEvent(new SabotageEvent("sab_1234567890",type,null,null,null,
            attacker,"attacker","target",1000,30000,1,null,null,null,null,null,null,null,null,null,null));
        return s;
    }
    @Test void onlyActiveTargetAndBogdan() {
        var s=state(false,"voice_bogdan","opponent");
        assertTrue(BogdanVoiceController.eligible(s,"target","sab_1234567890",2000));
        assertFalse(BogdanVoiceController.eligible(s,"other","sab_1234567890",2000));
        assertFalse(BogdanVoiceController.eligible(s,"target","wrong",2000));
        assertFalse(BogdanVoiceController.eligible(s,"target","sab_1234567890",31000));
        assertFalse(BogdanVoiceController.eligible(state(false,"voice_prokurish","opponent"),"target","sab_1234567890",2000));
        s.setPhase(MatchPhase.FINISHED);
        assertFalse(BogdanVoiceController.eligible(s,"target","sab_1234567890",2000));
    }
    @Test void testBotLegacyOnlyAndStreamIsolation() {
        assertTrue(BogdanVoiceController.eligible(state(true,"mask_gaddafi","bot"),"target","sab_1234567890",2000));
        assertFalse(BogdanVoiceController.eligible(state(true,"mask_gaddafi","other"),"target","sab_1234567890",2000));
        assertNotEquals(BogdanVoiceController.boundStream("target","room","event"),BogdanVoiceController.boundStream("other","room","event"));
    }
}
