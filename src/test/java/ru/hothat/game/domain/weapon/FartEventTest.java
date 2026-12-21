package ru.hothat.game.domain.weapon;

import org.junit.jupiter.api.Test;
import ru.hothat.game.domain.*;
import ru.hothat.support.*;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class FartEventTest {
    private static final String NONCE = "0123456789abcdef0123456789abcdef";
    @Test void nonceIsScopedAndOnlyFartUsesIt() {
        var fart = new SabotageCommand(WeaponType.FART, "user/one", null, null, null, null, null, false, NONCE);
        assertThat(fart.fartEventId()).isEqualTo("fart-user-one-" + NONCE);
        assertThat(new SabotageCommand(WeaponType.TOMATO, "user/one", null, null, null, null, null, false, NONCE).fartEventId()).isNull();
        assertThat(new SabotageCommand(WeaponType.FART, "user/one", null, null, null, null, null, false, "invalid").fartEventId()).isNull();
    }
    @Test void rapidFartsAreIndependentButRetryWithSameNonceIsIdempotent() {
        var clock = TestClock.start();
        var random = new PredictableRandom();
        var match = new MatchEngine(clock, random);
        var state = new MatchState("hat-0123456789abcdef", true, false, false, Set.of(), 60);
        Matches.start(match, state, List.of("лес", "небо"));
        match.beginTurn(state, Matches.ANN);
        var attacker = new MatchPlayer(Matches.CAT, "Катя", Matches.BLUE, false);
        attacker.setArsenal(WeaponRegistry.baseArsenal());
        var sabotage = new SabotageEngine(clock, random);
        var command = new SabotageCommand(WeaponType.FART, Matches.CAT, null, null, null, null, null, false, NONCE);
        var first = sabotage.fire(state, attacker, command);
        var retry = sabotage.fire(state, attacker, command);
        var second = sabotage.fire(state, attacker, new SabotageCommand(WeaponType.FART, Matches.CAT, null, null, null, null, null, false, "f".repeat(32)));
        assertThat(first.event().id()).isEqualTo(command.fartEventId());
        assertThat(retry.event()).isEqualTo(first.event());
        assertThat(second.event().id()).isNotEqualTo(first.event().id());
        assertThat(state.getRecentEvents()).hasSize(2);
        assertThat(attacker.getArsenal()).isEqualTo(WeaponRegistry.baseArsenal());
    }
}
