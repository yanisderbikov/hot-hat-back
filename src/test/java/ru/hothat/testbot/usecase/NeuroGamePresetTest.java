package ru.hothat.testbot.usecase;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class NeuroGamePresetTest {
    @Test void fourFixedScenesAndOneCustomWithTenSecondCeiling() {
        assertEquals(5,NeuroGamePreset.values().length);
        for(var preset:NeuroGamePreset.values()){
            if(preset==NeuroGamePreset.CUSTOM)continue;
            var scene=preset.scene();
            assertEquals(10,scene.durationSeconds());
            assertEquals(preset.words(),scene.spokenText());
            assertTrue(scene.videoPrompt().contains(preset.words()));
            assertTrue(scene.videoPrompt().contains("three photographs"));
            assertTrue(scene.videoPrompt().contains("supplied audio"));
        }
        assertEquals(NeuroGamePreset.CUSTOM,NeuroGamePreset.of("custom"));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene());
    }
    @Test void customSceneSeparatesDialogueFromActionsAndRejectsOverlongOrComplexBriefs() {
        var scene=NeuroGamePreset.CUSTOM.scene("Поворачивается, кивает и говорит «Вот это поворот!»");
        assertEquals("Вот это поворот!",scene.spokenText());
        assertEquals(10,scene.durationSeconds());
        assertTrue(scene.videoPrompt().contains("кивает"));
        assertTrue(scene.videoPrompt().contains("three photographs"));
        assertFalse(scene.speechStyle().contains("кивает"));
        assertEquals(296,NeuroGameCustomScene.MAX_CHARS);
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene("а".repeat(297)));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene("Меняет фон и говорит «Привет»"));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene("Поёт без кавычек"));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene("Говорит «"+"слово ".repeat(21)+"»"));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.FRUTINI.scene("Новый сценарий"));
    }
    @Test void advertisingDeliveriesAreDifferentAndNoLegacyExtraLine() {
        assertTrue(NeuroGamePreset.FRUTINI.scene().speechStyle().contains("rap"));
        assertTrue(NeuroGamePreset.KETCHUP.scene().speechStyle().contains("a cappella"));
        assertTrue(NeuroGamePreset.SYRUP.scene().speechStyle().contains("German accent"));
        assertTrue(NeuroGamePreset.BOILING.scene().speechStyle().contains("Do not sing"));
        assertFalse(NeuroGamePreset.KETCHUP.words().contains("мяу"));
        assertTrue(NeuroGamePreset.FRUTINI.scene().videoPrompt().contains("bob the head"));
        assertTrue(NeuroGamePreset.KETCHUP.scene().videoPrompt().contains("Sway the shoulders"));
        assertTrue(NeuroGamePreset.SYRUP.scene().videoPrompt().contains("bounce the shoulders"));
        assertTrue(NeuroGamePreset.BOILING.scene().videoPrompt().contains("point briefly"));
    }
}

