package ru.hothat.game.domain.weapon;

import org.junit.jupiter.api.Test;
import ru.hothat.config.ApiException;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class VoiceBurstTest {
    @Test void aVoiceThatWouldBeCutShortDoesNotSpendAmmo(){
        var clock=TestClock.start();
        var rand=new PredictableRandom();
        var engine=new MatchEngine(clock,rand);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        Matches.start(engine,state,List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        var player=new MatchPlayer(Matches.CAT,"К",Matches.BLUE,false);
        player.setArsenal(WeaponRegistry.baseArsenal());
        var sabotage=new SabotageEngine(clock,rand);
        clock.advance(30001);
        for(var weapon:WeaponRegistry.all())if("voice".equals(weapon.ammoKey())){
            var shot=new SabotageCommand(weapon.type(),player.getUid(),null,null,null,null,null,false);
            assertEquals("NOT_ENOUGH_TURN_TIME",assertThrows(ApiException.class,()->sabotage.fire(state,player,shot)).getCode());
        }
        assertEquals(4,player.ammo("voice"));
    }

    @Test void oneMicrophoneSurvivesEightAttackersAndRepeatedBursts() throws Exception {
        var clock=TestClock.start();
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        var roster=new LinkedHashMap<>(Matches.rosters());
        var players=new ArrayList<MatchPlayer>();
        for(int i=0;i<8;i+=2){
            String team="opponents-"+i;
            roster.put(team,List.of("u"+i,"u"+(i+1)));
            for(String uid:roster.get(team)){
                var player=new MatchPlayer(uid,uid,team,false);
                player.setArsenal(WeaponRegistry.baseArsenal());
                players.add(player);
            }
        }
        engine.start(state,List.copyOf(roster.keySet()),roster,Matches.names(),List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        var sabotage=new SabotageEngine(clock,random);
        var pool=Executors.newFixedThreadPool(8);
        try{
            for(int wave=0;wave<2;wave++){
                var start=new CyclicBarrier(8);
                var shots=new ArrayList<Future<SabotageEvent>>();
                for(var p:players)shots.add(pool.submit(()->{
                    start.await(5,TimeUnit.SECONDS);
                    // Production serializes mutations with the match row lock.
                    synchronized(state){
                        try{
                            return sabotage.fire(state,p,new SabotageCommand(WeaponType.VOICE_VITYA,p.getUid(),null,null,null,null,null,false)).event();
                        }catch(ApiException e){
                            assertEquals("VOICE_EFFECT_BUSY",e.getCode());
                            return null;
                        }
                    }
                }));
                var accepted=new ArrayList<SabotageEvent>();
                for(var f:shots){var event=f.get(10,TimeUnit.SECONDS);if(event!=null)accepted.add(event);}
                assertEquals(1,accepted.size());
                assertEquals(31-wave,players.stream().mapToInt(p->p.ammo("voice")).sum());
                for(int burst=0;burst<4;burst++)for(var p:players){
                    if(p.ammo("tomato")==0)p.grant("tomato",2);
                    sabotage.fire(state,p,new SabotageCommand(WeaponType.TOMATO,p.getUid(),null,null,null,null,null,false));
                }
                clock.advance(29999);
                assertEquals(SabotageEvent.RECENT_LIMIT,state.getRecentEvents().size());
                assertTrue(state.getRecentEvents().contains(accepted.get(0)),"active voice disappeared during 32 throws");
                assertEquals("tomato",state.getLastEvent().type());
                assertTrue(state.getLocks().busy(EffectLock.VOICE,clock.millis()));
                clock.advance(1);
                assertFalse(state.getLocks().busy(EffectLock.VOICE,clock.millis()));
            }
            assertEquals(1,state.getRecentEvents().stream().filter(e->e.type().startsWith("voice_")).count());
        } finally {pool.shutdownNow();}
    }
}
