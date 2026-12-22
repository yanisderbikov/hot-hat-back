package ru.hothat.highlight;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class HighlightSelectionTest {
    private Map<String,Object> piece(long t,double score){return Map.of("start_ms",t,"duration_ms",5000,"score",score,"peak_ms",2000);}
    private Map<String,Object> mark(long t,String uid){return Map.of("at_ms",t,"uid",uid);}
    @Test void singleSpammerCannotBeatAnActualReaction(){
        var idle=piece(10000,0);var peak=piece(50000,92);var action=piece(65000,70);
        var selected=HighlightSelection.choose(List.of(idle,peak,action),List.of(mark(13000,"a"),mark(14000,"a"),mark(15000,"a")),2);
        assertEquals(List.of(peak,action),selected);
    }
    @Test void selectedDisconnectedEpisodesAreChronological(){
        var early=piece(10000,42);var late=piece(90000,98);var mid=piece(45000,71);
        assertEquals(List.of(early,mid,late),HighlightSelection.choose(List.of(late,mid,early),List.of(),3));
    }
    @Test void independentSimultaneousVotesCanBreakCloseTie(){
        var a=piece(10000,60);var b=piece(50000,57);
        var marks=List.of(mark(14000,"a"),mark(14500,"a"),mark(53000,"b"),mark(53500,"c"),mark(54000,"d"));
        assertEquals(List.of(b),HighlightSelection.choose(List.of(a,b),marks,1));
        assertEquals(4,HighlightSelection.voteBoost(1));assertTrue(HighlightSelection.voteBoost(3)>4);
    }
    @Test void preserveActiveContextButNotLongIdleMarkedWindows(){
        var weak=piece(1000,2);var lead=piece(50000,46);var peak=piece(55000,92);var trail=piece(60000,50);
        var chosen=HighlightSelection.choose(List.of(peak,trail,lead,weak),List.of(mark(60000,"a")),3);
        assertEquals(List.of(lead,peak,trail),chosen);
    }
}
