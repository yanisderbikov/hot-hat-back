package ru.hothat.highlight;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class HighlightSelectionTest {
    private Map<String,Object> piece(long t){return Map.of("start_ms",t,"duration_ms",5000);}
    private Map<String,Object> mark(long t,String uid){return Map.of("at_ms",t,"uid",uid);}
    @Test void oneVoteRetainsBeforeAndAfterEvenBelowOtherCandidates(){
        List<Map<String,Object>> ranked=List.of(piece(45000),piece(55000),piece(60000),piece(5000),piece(10000),piece(15000),piece(20000),piece(25000));
        List<Map<String,Object>> selected=HighlightSelection.choose(ranked,List.of(mark(18000,"a")),6);
        for(long t:List.of(5000L,10000L,15000L,20000L))assertTrue(selected.contains(piece(t)),"context "+t);
        assertEquals(6,selected.size());
    }
    @Test void multiplePeopleMatterMoreThanRepeatedClicksByOne(){
        List<Map<String,Object>> ranked=List.of(piece(5000),piece(10000),piece(15000),piece(20000),piece(50000),piece(55000),piece(60000),piece(65000));
        var selected=HighlightSelection.choose(ranked,List.of(mark(13000,"a"),mark(14000,"a"),mark(58000,"b"),mark(59000,"c")),4);
        assertTrue(selected.contains(piece(50000)));assertTrue(selected.contains(piece(55000)));assertTrue(selected.contains(piece(60000)));
    }
    @Test void strongestEpisodeFirstWithoutBreakingItsChronology(){
        var weak=Map.<String,Object>of("start_ms",1000L,"duration_ms",5000,"rank",5);
        var lead=Map.<String,Object>of("start_ms",50000L,"duration_ms",5000,"rank",12);
        var peak=Map.<String,Object>of("start_ms",55000L,"duration_ms",5000,"rank",190);
        var trail=Map.<String,Object>of("start_ms",60000L,"duration_ms",5000,"rank",30);
        var selected=HighlightSelection.choose(List.of(peak,trail,lead,weak),List.of(),4);
        assertEquals(List.of(lead,peak,trail,weak),selected);
    }
}
