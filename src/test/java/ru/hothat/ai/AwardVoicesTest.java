package ru.hothat.ai;
import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.MatchState;
import java.time.Instant;
import java.util.*;
import ru.hothat.config.*;
import ru.hothat.model.room.Room;
import ru.hothat.model.room.RoomPlayer;
import ru.hothat.model.room.RoomTeam;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.store.MatchStore;
import ru.hothat.repository.GetterRoom;
import ru.hothat.common.livekit.LiveKitClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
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

    @Test void oneBotCanStillAnswerJustBeforeGoodbye(){
        var floor=new AwardVoices.Floor();
        assertTrue(floor.take("a","named",52000,60000,1));
        assertFalse(floor.take("a","bye",55000,60000,1));
        assertTrue(floor.take("a","bye",56000,60000,1));
    }
    @Test void actualRosterStartsOnceAndStopCannotRestart(){
        String room="hat-1234567890abcdef",bot="ai-gpt-live-1234567890abcdef12";
        GetterRoom rooms=mock(GetterRoom.class);
        MatchStore store=mock(MatchStore.class);
        var usage=mock(AiVoiceUsageService.class);
        var lk=mock(LiveKitClient.class);
        var service=new AwardVoices(rooms,store,usage,lk,new ObjectMapper());
        setField(service,"enabled",true);
        setField(service,"dispatch",true);
        setField(service,"secret","x".repeat(32));
        var g=new MatchState(room,true,true,false,Set.of(bot),60);
        g.setPhase(MatchPhase.FINISHED);g.setGameNumber(3);
        g.setPlayerNames(Map.of(bot,"Рублиша","p","Ян"));
        g.setRosters(Map.of("a",List.of("p",bot)));
        when(store.read(room)).thenReturn(g);
        when(rooms.getById(room)).thenReturn(Optional.of(Room.builder().id(room).createdBy("p").phase("finished").gameNumber(3).build()));
        when(rooms.getPlayer(room,"p")).thenReturn(Optional.of(RoomPlayer.builder().uid("p").teamId("a").isTestBot(false).build()));
        when(rooms.getPlayer(room,bot)).thenReturn(Optional.of(RoomPlayer.builder().uid(bot).teamId("a").isTestBot(true).build()));
        var actor=new HotHatUser("p",null,null,false,false,false);
        var r=AiVoiceSession.builder().roomId(room).gameNumber(3).sessionId("ai_1").livekitDispatchId("d").botUid(bot)
            .teamId("a").mode("smalltalk").turnKey(AwardVoices.PREFIX+bot).status("running").createdAt(Instant.now()).build();
        when(usage.awards(room,3)).thenReturn(List.of()).thenReturn(List.of(r));
        when(usage.reserveAwards(room,3,Map.of(bot,"a"),"p")).thenReturn(List.of(r));
        when(lk.createAiDispatch(eq(room),anyString())).thenReturn(Map.of("id","d"));
        doAnswer(i->{r.setStatus("stopping");return null;}).when(usage).beginStopping("ai_1");
        var started=service.controls(actor,room,3,true,null);
        assertTrue(started.bots().get(0).canStop());
        assertEquals("Рублиша",started.bots().get(0).name());
        assertEquals(started,service.controls(actor,room,3,true,null));
        assertTrue(service.controls(actor,room,3,false,bot).bots().isEmpty());
        assertTrue(service.controls(actor,room,3,true,null).bots().isEmpty());
        verify(lk,times(1)).createAiDispatch(eq(room),contains("awards"));
        verify(lk).deleteAiDispatch(room,"d");
        assertThrows(ApiException.class,()->service.controls(actor,room,2,true,null));
    }
    @Test void tiesMatchThePodiumAndAllPlayersAreNamed(){
        var g=new MatchState("r",true,true,false,Set.of(),60);
        g.setRosters(Map.of("a",List.of("p","ai-gpt-live-b"),"b",List.of("q","w"),"c",List.of("v","u")));
        g.setPlayerNames(Map.of("ai-gpt-live-b","Плут","p","Ян"));
        var board=AwardVoices.scoreboard(g,List.of(RoomTeam.builder().teamId("a").score(5).build(),
                RoomTeam.builder().teamId("b").score(5).build(),RoomTeam.builder().teamId("c").score(4).build()));
        assertEquals(List.of(1L,1L,3L),board.stream().map(t->t.get("place")).toList());
        assertTrue(board.get(0).get("members").toString().contains("Плут"));
        assertTrue(board.get(0).get("members").toString().contains("Ян"));
    }
}
