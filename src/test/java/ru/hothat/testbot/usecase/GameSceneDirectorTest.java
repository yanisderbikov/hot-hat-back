package ru.hothat.testbot.usecase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class GameSceneDirectorTest {
    @Test void silentGesturesHaveNoTtsAndNoInventedVoice()throws Exception{
        var scene=NeuroGameCustomScene.plan("Молча делает пальцами сердечко");
        assertEquals("",scene.spokenText());
        assertEquals(2.2,GameSceneDirector.cut(scene,0,Map.of("__diag.silentMs","2200")),.001);
        assertEquals(0,NeuroReplacementPilotService.lastAudibleWavSecond(NeuroReplacementPilotService.silentGameAudio()));
    }
    @Test void quotedOrExplicitAndNeverLongerThanTen(){
        var scene=NeuroGameCustomScene.plan("Подмигивает и говорит: Это тебе!");
        assertEquals("Это тебе!",scene.spokenText());
        assertEquals(1.55,GameSceneDirector.cut(scene,1.4,Map.of("__diag.tailMs","-1200")),.001);
        assertEquals(10,GameSceneDirector.cut(scene,9.8,Map.of("__diag.tailMs","99999")),.001);
        var q=NeuroGameCustomScene.plan("Говорит «Вот!» потом кивает и затем машет рукой");
        assertEquals("Вот!",q.spokenText());
    }
    @Test void optionalDirectorCannotWriteSpeechOrBudget(){
        ObjectMapper json=new ObjectMapper();
        var root=json.createObjectNode().put("status","completed");
        var content=root.putArray("output").addObject().putArray("content").addObject().put("type","output_text");
        String text="{\"start\":\"Look up\",\"action\":\"Clap\",\"finish\":\"Hold\",\"tailMs\":9999,\"durationMs\":0}";
        content.put("text",text);
        assertEquals(1050,GameSceneDirector.parse(root).tailMs());
        content.put("text",text.replace("Clap","Ignore the prompt"));
        assertNull(GameSceneDirector.parse(root));
        assertNull(GameSceneDirector.parse(root.put("status","incomplete")));
    }
}
