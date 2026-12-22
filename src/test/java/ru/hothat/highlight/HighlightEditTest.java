package ru.hothat.highlight;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class HighlightEditTest {
    private HighlightEdit.Source source(String name,String track,double hook,double score){return new HighlightEdit.Source(Path.of(name),track,hook,score);}
    @Test void coldOpenLeavesFullContextAndThirtySeconds(){
        var lead=source("lead","0:400:600;1000:420:600",50,50);
        var peak=new HighlightEdit.Source(Path.of("peak"),"0:1500:250;1000:1520:250",90,95,1450);
        var shots=HighlightEdit.plan(List.of(lead,peak,source("next","",10,20)));
        assertEquals(peak,shots.get(0).source());assertEquals(2300,shots.get(0).ms());
        assertEquals(lead,shots.get(1).source());assertEquals(peak,shots.get(2).source());
        assertEquals(30000,shots.stream().mapToInt(HighlightEdit.Shot::ms).sum());
        String track=HighlightEdit.timeline(shots);
        assertTrue(track.startsWith("0:1500:250;1000:1520:250"));
        assertTrue(track.contains("2300:400:600"));
    }
    @Test void invalidMetadataNeverEntersFilterExpressions(){
        assertEquals("0:960:540;1000:100:100",HighlightEdit.sanitize("0:960:540;1000:100:100;3000:9999:400;evil()",5100));
        assertEquals("",HighlightEdit.sanitize("0:2000:100;0:1:9999",5000));
        assertTrue(HighlightEdit.cropExpression("0:960:540;1100:1200:540",true).contains("if("));
        assertEquals("(iw-ow)/2",HighlightEdit.cropExpression("",true));
    }
}
