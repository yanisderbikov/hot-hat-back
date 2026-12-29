package ru.hothat.game.usecase;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import ru.hothat.testbot.usecase.NeuroReplacementPilotService;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;
import java.util.Set;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class GameNeuroTimingTest {
    @Test void duplicateFailureReturnsOneChargeToTheRequester() throws Exception {
        var db=mock(JdbcTemplate.class);
        var matches=mock(MatchStore.class);
        var session=mock(MatchSession.class);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        state.setPhase(MatchPhase.ACTIVE);
        state.setGameNumber(1);
        var player=new MatchPlayer("uid","Игрок",Matches.BLUE,false);
        when(matches.open("hat-0123456789abcdef")).thenReturn(session);
        when(session.state()).thenReturn(state);
        when(session.findPlayer("uid")).thenReturn(java.util.Optional.of(player));
        var tx=mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(c -> new org.springframework.transaction.support.SimpleTransactionStatus());
        var service=new GameNeuroService(accountId -> true,db,matches,null,null,null,null,java.time.Clock.systemUTC());
        ReflectionTestUtils.setField(service,"transactions",tx);
        var ctor=Class.forName(GameNeuroService.class.getName()+"$Order").getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        Object order=ctor.newInstance("id","hat-0123456789abcdef",1,"uid","target","Игрок","boiling",null,null,null,
                "processing",100L,101L,false,null,null,null,null,null,null,null,null,null,null,null,null,0,false);
        when(db.update(startsWith("UPDATE neuro_game_order SET state="),eq("failed"),
                any(java.sql.Timestamp.class),anyString(),eq("id"))).thenReturn(1,0);
        for(int n=0;n<2;n++){
            ReflectionTestUtils.invokeMethod(service,"finish",order,"failed",Map.of("error","NEURO_PROVIDER_TEST"));
        }
        assertEquals(1,player.ammo("replacement"));
        verify(db,times(1)).update("UPDATE neuro_game_order SET charge_returned=true WHERE id=?","id");
        verify(session,times(1)).commit();
    }

    @Test void eightRequestsFitOneCaptureAndEightProviderSlots(){
        List<String> ids=java.util.stream.IntStream.range(0,8).mapToObj(i->java.util.UUID.randomUUID().toString()).toList();
        assertEquals(ids,GameNeuroService.captureIds(ids.get(0),ids));
        assertEquals(8,GameNeuroService.availableGameSlots(0));
        assertEquals(1,GameNeuroService.availableGameSlots(7));
        assertEquals(0,GameNeuroService.availableGameSlots(8));
        assertEquals(0,GameNeuroService.availableGameSlots(20));
        var ninth=new java.util.ArrayList<>(ids);ninth.add(java.util.UUID.randomUUID().toString());
        assertThrows(ru.hothat.config.ApiException.class,()->GameNeuroService.captureIds(ids.get(0),ninth));
    }
    @Test void usesActualTerminalCheckpointInsteadOfLaterPoll() {
        long start=Instant.parse("2026-12-16T10:00:00Z").toEpochMilli();
        var status=Map.<String,Object>of("timeline",List.of(
            Map.of("at","2026-12-16T10:00:03Z","status","processing"),
            Map.of("at","2026-12-16T10:02:08Z","status","ready")));
        assertEquals(128000,GameNeuroService.terminalTime(status,"ready",start+133000,start).getTime()-start);
        assertEquals(start+133000,GameNeuroService.terminalTime(Map.of(),"failed",start+133000,start).getTime());
    }
    @Test void reportExposesOnlyStableFailureCode() {
        assertNull(GameNeuroService.failureCode(Map.of()));
        assertEquals("NEURO_VIDEO_FAILED",GameNeuroService.failureCode(Map.of("error","NEURO_VIDEO_FAILED: provider response")));
        assertEquals("NEURO_GENERATION_ERROR",GameNeuroService.failureCode(Map.of("error","provider response")));
    }
    @Test void captureRequiresAnOpponentAndActiveRealTarget() {
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        var state=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(Matches.BOB,Matches.DAN),60);
        Matches.start(engine,state,List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        assertTrue(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.BOB));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.ANN,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.DAN,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.CAT));
    }
    /** Reproduce the recorded match: each human has a voice AI partner.
     * Voice AI IDs are NOT in the scripted testBotIds list. Verify the actual
     * panel endpoint service, not just an artificial state with registered bots. */
    @Test void mixedVoiceAiMatchPanelIsEnabledForRealOpponentsWithZeroAmmo() {
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        String redAi="ai-gpt-live-rublisha", blueAi="ai-gpt-live-zhirik";
        var state=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(),60);
        engine.start(state,List.of(Matches.RED,Matches.BLUE),
            Map.of(Matches.RED,List.of(Matches.ANN,redAi),Matches.BLUE,List.of(Matches.CAT,blueAi)),
            Map.of(Matches.ANN,"Аня",redAi,"Рублиша",Matches.CAT,"Катя",blueAi,"Жирик"),List.of("лес","небо"));
        engine.beginTurn(state,redAi);
        assertTrue(state.neuroTestRoom());
        assertTrue(GameNeuroService.captureTargetAllowed(state,Matches.CAT,Matches.ANN));
        assertFalse(GameNeuroService.captureTargetAllowed(state,Matches.CAT,redAi));
        assertFalse(GameNeuroService.captureTargetAllowed(state,blueAi,Matches.ANN));
        assertTrue(ru.hothat.game.domain.weapon.SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis()));
        assertFalse(ru.hothat.game.domain.weapon.SabotageEngine.canApplyNeuro(state,Matches.CAT,redAi,clock.millis()));
        var panel=panelFor(state,clock,Matches.CAT,0);
        assertEquals(true,panel.get("enabled"));assertEquals(true,panel.get("canOrder"));
        assertEquals(true,panel.get("unlimited"));assertEquals(0,panel.get("ammo"));
        var targets=(List<?>)panel.get("targets");
        assertEquals(1,targets.size());
        assertEquals(Matches.ANN,((Map<?,?>)targets.get(0)).get("uid"));
        assertEquals(true,((Map<?,?>)targets.get(0)).get("available"));
        assertEquals(true,((Map<?,?>)targets.get(0)).get("referenceReady"));
        assertEquals(false,panel.get("hasReference"));
    }
    @Test void normalSabotagePanelEnabledWithNormalArsenalAndNoDailyOverride(){
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        Matches.start(engine,state,List.of("лес","небо"));engine.beginTurn(state,Matches.ANN);
        var panel=panelFor(state,clock,Matches.CAT,1);
        assertEquals(true,panel.get("enabled"));assertEquals(true,panel.get("canOrder"));
        assertEquals(false,panel.get("unlimited"));assertEquals(1,panel.get("ammo"));
        assertEquals(2,((List<?>)panel.get("targets")).size());
    }
    @Test void twoHumansInSameTeamDoNotUnlockPaidTestAgainstBots(){
        var clock=TestClock.start();
        var engine=new MatchEngine(clock,new PredictableRandom());
        var state=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(Matches.CAT,Matches.DAN),60);
        Matches.start(engine,state,List.of("лес","небо"));
        assertFalse(state.neuroTestRoom());
    }
    private Map<String,Object> panelFor(MatchState state, java.time.Clock clock,String uid,int ammo){
        var db=mock(JdbcTemplate.class);
        var matches=mock(MatchStore.class);
        var session=mock(MatchSession.class);
        var pilot=mock(NeuroReplacementPilotService.class);
        when(matches.readSession(state.getRoomId())).thenReturn(session);
        when(session.state()).thenReturn(state);
        var player=new MatchPlayer(uid,"Игрок",Matches.BLUE,false);
        player.setArsenal(WeaponRegistry.baseArsenal());
        if(ammo==0)player.spend("replacement",1);
        when(session.player(uid)).thenReturn(player);
        when(pilot.gamePhotoReady()).thenReturn(true);
        when(db.query(contains("FROM neuro_game_consent c"),org.mockito.ArgumentMatchers
                .<org.springframework.jdbc.core.RowMapper<GameNeuroService.Availability>>any(),
                eq(state.getRoomId()),eq(state.getGameNumber())))
            .thenReturn(List.of(new GameNeuroService.Availability(Matches.ANN,true,true)));
        var service=new GameNeuroService(accountId -> true,db,matches,null,pilot,null,null,clock);
        ReflectionTestUtils.setField(service,"enabled",true);
        ReflectionTestUtils.setField(service,"mixedTestEnabled",true);
        ReflectionTestUtils.setField(service,"maxOrdersPerDay",0);
        return service.panel(new HotHatUser(uid,"","Игрок",false,false,false),state.getRoomId());
    }
}

