package ru.hothat.game.domain.weapon;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class Kit3SabotageTest {
    private static final List<WeaponType> ANIMALS = List.of(WeaponType.MASK_KIT3_BEAR, WeaponType.MASK_KIT3_DOG, WeaponType.MASK_KIT3_RACCOON, WeaponType.MASK_KIT3_CAT, WeaponType.MASK_KIT_ZHIRIK);

    @Test void allAnimalsUsePenotPermissionsAndVideoLock() {
        for (var animal : ANIMALS) {
            var weapon = WeaponRegistry.of(animal);
            assertThat(WeaponType.of(animal.code())).isEqualTo(animal);
            assertThat(weapon.lock()).isEqualTo(EffectLock.VIDEO);
            assertThat(weapon.durationMs()).isEqualTo(30000);
            assertThat(weapon.ownerOnly()).isTrue();
            assertThat(weapon.advanced()).isFalse();
            assertThat(weapon.targetsExplainer()).isTrue();
            assertThat(weapon.consumesAmmo()).isFalse();
            assertThat(weapon.allowedDuringReplacement()).isFalse();
        }
    }

    @Test void ownerShotTargetsExplainerAndPreservesAmmo() {
        for (var animal : ANIMALS) {
            var clock = TestClock.start();
            var random = new PredictableRandom();
            var engine = new MatchEngine(clock, random);
            var state = new MatchState("hat-0123456789abcdef", true, false, false, Set.of(), 60);
            Matches.start(engine, state, List.of("лес", "небо"));
            engine.beginTurn(state, Matches.ANN);
            var attacker = new MatchPlayer(Matches.CAT, "Катя", Matches.BLUE, false);
            attacker.setArsenal(WeaponRegistry.baseArsenal());
            var result = new SabotageEngine(clock, random).fire(state, attacker,
                    new SabotageCommand(animal, Matches.CAT, null, null, null, null, null, true));
            assertThat(result.event().type()).isEqualTo(animal.code());
            assertThat(result.event().targetUid()).isEqualTo(Matches.ANN);
            assertThat(result.event().durationMs()).isEqualTo(30000);
            assertThat(state.getLocks().videoUntil()).isGreaterThan(clock.millis());
            if (animal == WeaponType.MASK_KIT_ZHIRIK) assertThat(state.getLocks().voiceUntil()).isGreaterThan(clock.millis());
            assertThat(attacker.getArsenal()).isEqualTo(WeaponRegistry.baseArsenal());
        }
    }
}
