package ru.hothat.game.domain.weapon;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;
import ru.hothat.config.ApiException;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class NeuroGameRulesTest {
    @Test void activeGuesserIsValidAndEveryOtherWeaponIsLocked() {
        var clock=TestClock.start();
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        Matches.start(engine,state,List.of("лес","небо"));
        engine.beginTurn(state,Matches.ANN);
        var attacker=new MatchPlayer(Matches.CAT,"Катя",Matches.BLUE,false);
        attacker.setArsenal(WeaponRegistry.baseArsenal());
        var sabotage=new SabotageEngine(clock,random);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.BOB,clock.millis())).isTrue();
        var applied=sabotage.fireNeuro(state,attacker,"order",Matches.BOB);
        assertThat(applied.type()).isEqualTo("neuro_replacement");
        assertThat(applied.targetUid()).isEqualTo(Matches.BOB);
        assertThat(attacker.ammo("replacement")).isEqualTo(1);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
        assertThatThrownBy(()->sabotage.fire(state,attacker,new SabotageCommand(WeaponType.TOMATO,Matches.CAT,null,null,.5,.5,null,false)))
            .isInstanceOf(ApiException.class);
        clock.advance(18001);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isTrue();
        clock.advance(22000);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
    }
    @Test void readyOrderSurvivesFlyingObjectsAndMemeCooldown(){
        var clock=TestClock.start();
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        Matches.start(engine,state,List.of("лес","небо"));engine.beginTurn(state,Matches.ANN);
        var attacker=new MatchPlayer(Matches.CAT,"Катя",Matches.BLUE,false);
        attacker.setSabotageCooldownUntil(clock.millis()+25000);
        for(var type:List.of("tomato","banana","egg","meme")){
            var event=new SabotageEvent(type,type,null,null,null,Matches.CAT,"Катя",Matches.ANN,
                clock.millis(),10000,state.getGameNumber(),null,null,null,null,null,null,null,null,null,null);
            state.setRecentEvents(List.of(event));
            assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.BOB,clock.millis())).isTrue();
        }
        assertThat(new SabotageEngine(clock,random).fireNeuro(state,attacker,"ready",Matches.BOB).clipId()).isEqualTo("ready");
    }

    @Test void mixedTestNeuroCaptureAllowsOnlyHumans() {
        var clock=TestClock.start();
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(Matches.BOB,Matches.DAN),60);
        Matches.start(engine,state,List.of("лес","небо"));engine.beginTurn(state,Matches.ANN);
        assertThat(state.neuroTestRoom()).isTrue();
        assertThat(state.sabotageAllowed()).isFalse();
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isTrue();
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.BOB,clock.millis())).isFalse();
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.DAN,Matches.ANN,clock.millis())).isFalse();
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.ANN,Matches.ANN,clock.millis())).isFalse();
        var attacker=new MatchPlayer(Matches.CAT,"Катя",Matches.BLUE,false);
        attacker.setArsenal(WeaponRegistry.baseArsenal());
        attacker.spend("replacement",1);
        assertThat(attacker.ammo("replacement")).isZero();
        var sabotage=new SabotageEngine(clock,random);
        sabotage.fireNeuro(state,attacker,"order",Matches.ANN);
        assertThat(attacker.ammo("replacement")).isZero();
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
        clock.advance(18001);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isTrue();
        clock.advance(22000);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
        var demo=new MatchState("hat-0123456789abcdef",true,true,false,Set.of(Matches.BOB,Matches.CAT,Matches.DAN),60);
        Matches.start(engine,demo,List.of("лес","небо"));engine.beginTurn(demo,Matches.ANN);
        assertThat(demo.neuroTestRoom()).isFalse();
    }
    @Test void anyExistingEffectPreventsNeuro() {
        var clock=TestClock.start();
        var random=new PredictableRandom();
        var engine=new MatchEngine(clock,random);
        var state=new MatchState("hat-0123456789abcdef",true,false,false,Set.of(),60);
        Matches.start(engine,state,List.of("лес","небо"));engine.beginTurn(state,Matches.ANN);
        state.getLocks().occupy(EffectLock.OVERLAY,clock.millis()+1000);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
    }
}

