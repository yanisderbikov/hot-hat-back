package ru.hothat.highlight;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HighlightStoryTest {
    @Test void choosesOnePlayedSceneWithStrongReaction(){
        var a=Map.<String,Object>of("end_ms",20000L);
        var b=Map.<String,Object>of("end_ms",70000L);
        var candidates=List.of(a,b);
        var rows=List.of(Map.<String,Object>of("start_ms",68000L,"duration_ms",3000,"audio_score",40));
        assertSame(b,HighlightStory.bestScene(candidates,rows,List.of()));
        assertSame(a,HighlightStory.bestScene(candidates,rows,List.of(Map.of("uid","x","at_ms",22000))));
        assertNull(HighlightStory.bestScene(List.of(),rows,List.of()));
    }
    Map<String,Object> piece(int t,int type,int team,int score,boolean link,String voice){
        return Map.of("start_ms",t,"duration_ms",voice.length()*50,"score",score,"rank",score,"hook_score",score,
            "story",type+":"+team+":"+team+":"+(link?1:0)+":"+voice);
    }
    @Test void reactionAcrossRecorderBoundaryIsOneColdOpen(){
        var a=piece(40000,1,1,50,false,"1".repeat(132));
        var b=piece(46640,3,1,93,true,"1".repeat(58)+"0000000");
        var earlier=piece(1000,4,2,40,false,"0".repeat(90));
        var selected=HighlightStory.edit(List.of(b,earlier,a),List.of());
        assertEquals(List.of(a,b,earlier),selected.stream().map(HighlightStory.Cut::row).toList());
        assertTrue(selected.get(0).opening()&&selected.get(1).opening());
        assertEquals(6600,selected.get(0).until());
        assertEquals(0,selected.get(1).from());
    }
    @Test void chooseCoverageOverSameSpeakerAndIgnoreSpam(){
        List<Map<String,Object>> rows=new ArrayList<>(),votes=new ArrayList<>();
        for(int i=0;i<22;i++){
            rows.add(piece(i*8000,1,1,65,false,"1".repeat(74)+"000000"));
            votes.add(Map.of("uid","one","at_ms",i*8000+500));
        }
        for(int i=0;i<5;i++)rows.add(piece(200000+i*9000,2<<i,2+i,i==1?95:56,false,"0".repeat(80)));
        var edit=HighlightStory.edit(rows,votes);
        assertEquals(4,HighlightStory.info(edit.get(0).row()).kind());
        assertTrue(edit.stream().map(c->HighlightStory.info(c.row()).kind()).distinct().count()>=5);
        var times=edit.stream().skip(1).map(c->HighlightStory.start(c.row())).toList();
        assertEquals(times.stream().sorted().toList(),times);
        for(var cut:edit)if(HighlightStory.info(cut.row()).kind()==1)assertTrue(cut.until()>=3800);
    }
    @Test void continuousNoiseCannotMonopolizeTheReel(){
        var rows=new ArrayList<Map<String,Object>>();
        for(int i=0;i<3;i++)rows.add(piece(i*6600,3,1,77,i>0,"1".repeat(i==2?125:132)+(i==2?"0000000":"")));
        for(int i=0;i<12;i++)rows.add(piece(40000+i*12000,i%2==0?1:9,i%4+1,61,false,"1".repeat(79)+"000000"));
        var edit=HighlightStory.edit(rows,List.of());
        assertTrue(edit.size()>=6);
        assertFalse(edit.stream().anyMatch(c->HighlightStory.start(c.row())<20000));
    }
    @Test void openerBeatsAnExactThirtySecondSumAndRestIsChronological(){
        var rows=new ArrayList<Map<String,Object>>();
        for(int i=0;i<6;i++)rows.add(piece(i*9000,1,1,73,false,"1".repeat(90)+"0".repeat(10)));
        var moment=piece(23000,11,3,93,false,"1".repeat(58)+"0".repeat(7));
        rows.add(moment);
        Collections.reverse(rows);
        var edit=HighlightStory.edit(rows,List.of());
        assertEquals(moment, edit.get(0).row());
        var rest=edit.stream().skip(1).map(c->HighlightStory.start(c.row())).toList();
        assertEquals(rest.stream().distinct().sorted().toList(),rest);
        assertFalse(rest.contains(23000L));
    }
    @Test void damagedMetadataUsesVerifiedAudio(){
        assertEquals("0:0:0:0:1100",HighlightStory.clean("12:1:1:0:bad",500,"1100"));
        assertEquals("",HighlightStory.clean("5:1:1:0:1",6600,""));
    }
    @Test void longExchangeAfterHookAndFastCuts(){
        List<Map<String,Object>> scenes=new ArrayList<>();
        for(int i=0;i<10;i++)scenes.add(piece(i*9000,4<<(i%4),1+i%3,i==0?99:49,false,"0".repeat(60)));
        var longBeat=piece(52500,3,4,53,false,"1".repeat(110)+"0".repeat(10));
        scenes.add(longBeat);
        var edit=HighlightStory.edit(scenes,List.of());
        assertEquals(scenes.get(0),edit.get(0).row());
        assertTrue(edit.stream().skip(3).anyMatch(c->c.row()==longBeat));
    }
}
