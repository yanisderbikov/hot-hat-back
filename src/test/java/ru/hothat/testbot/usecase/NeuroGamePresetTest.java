package ru.hothat.testbot.usecase;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class NeuroGamePresetTest {
    @Test void onlyFourFixedScenesWithTenSecondCeiling() {
        assertEquals(4,NeuroGamePreset.values().length);
        for(var preset:NeuroGamePreset.values()){
            var scene=preset.scene();
            assertEquals(10,scene.durationSeconds());
            assertEquals(preset.words(),scene.spokenText());
            assertTrue(scene.videoPrompt().contains(preset.words()));
            assertTrue(scene.videoPrompt().contains("three photographs"));
            assertTrue(scene.videoPrompt().contains("supplied audio"));
        }
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.of("custom"));
    }
    @Test void advertisingDeliveriesAreDifferentAndNoLegacyExtraLine() {
        assertTrue(NeuroGamePreset.FRUTINI.scene().speechStyle().contains("rap"));
        assertTrue(NeuroGamePreset.KETCHUP.scene().speechStyle().contains("a cappella"));
        assertTrue(NeuroGamePreset.SYRUP.scene().speechStyle().contains("German accent"));
        assertTrue(NeuroGamePreset.BOILING.scene().speechStyle().contains("Do not sing"));
        assertFalse(NeuroGamePreset.KETCHUP.words().contains("мяу"));
    }
}
