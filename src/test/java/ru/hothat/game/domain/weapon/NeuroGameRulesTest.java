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
        clock.advance(16001);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isTrue();
        clock.advance(24000);
        assertThat(SabotageEngine.canApplyNeuro(state,Matches.CAT,Matches.ANN,clock.millis())).isFalse();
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
