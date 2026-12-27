package ru.hothat.highlight;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class HighlightEditTest {
    private HighlightEdit.Source source(String name,String track,double hook,double score){return new HighlightEdit.Source(Path.of(name),track,hook,score);}
    @Test void coldOpenLeavesFullContextAndFortyFiveSeconds(){
        var lead=source("lead","0:400:600;1000:420:600",50,50);
        var peak=new HighlightEdit.Source(Path.of("peak"),"0:1500:250;1000:1520:250",90,95,1450);
        var shots=HighlightEdit.plan(List.of(lead,peak,source("next","",10,20)));
        assertEquals(peak,shots.get(0).source());assertEquals(5000,shots.get(0).ms());
        assertEquals(lead,shots.get(1).source());assertEquals("next",shots.get(2).source().path().toString());
        assertTrue(shots.get(3).replay());
        assertEquals(45000,shots.stream().mapToInt(HighlightEdit.Shot::ms).sum());
        String track=HighlightEdit.timeline(shots);
        assertTrue(track.startsWith("0:1500:250;1000:1520:250"));
        assertTrue(track.contains("5000:400:600"));
    }
    @Test void afterTheHookAllSixShotsKeepOriginalTime(){
        var a=source("a","",8,31);var b=source("b","",15,43);
        var c=source("c","",15,40);var d=source("d","",40,99);
        var e=source("e","",10,50);var f=source("f","",20,66);
        var shots=HighlightEdit.plan(List.of(a,b,c,d,e,f));
        assertEquals(List.of(d,a,b,c,e,f),shots.stream().limit(6).map(HighlightEdit.Shot::source).toList());
        assertTrue(shots.stream().skip(6).allMatch(HighlightEdit.Shot::replay));
    }
    @Test void invalidMetadataNeverEntersFilterExpressions(){
        assertEquals("0:960:540;1000:100:100",HighlightEdit.sanitize("0:960:540;1000:100:100;3000:9999:400;evil()",5100));
        assertEquals("",HighlightEdit.sanitize("0:2000:100;0:1:9999",5000));
        assertTrue(HighlightEdit.cropExpression("0:960:540;1100:1200:540",true).contains("if("));
        assertEquals("(iw-ow)/2",HighlightEdit.cropExpression("",true));
    }
}
