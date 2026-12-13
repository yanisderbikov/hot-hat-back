package ru.hothat.game.domain;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThrownWeaponRegistryTest {
    @Test void projectilesShareTomatoAmmoAndRules() {
        Weapon tomato = WeaponRegistry.of(WeaponType.TOMATO);
        for (String code : new String[]{"egg", "banana"}) {
            Weapon weapon = WeaponRegistry.of(WeaponType.of(code));
            assertEquals(tomato.ammoKey(), weapon.ammoKey());
            assertEquals(tomato.durationMs(), weapon.durationMs());
            assertEquals(tomato.lock(), weapon.lock());
            assertEquals(tomato.cooldownExempt(), weapon.cooldownExempt());
            assertEquals(tomato.targetsExplainer(), weapon.targetsExplainer());
        }
        assertEquals(7, WeaponRegistry.baseArsenal().get("tomato").intValue());
    }
}
