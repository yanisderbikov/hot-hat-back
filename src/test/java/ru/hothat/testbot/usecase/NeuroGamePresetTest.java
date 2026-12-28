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
    @Test void allCustomPhrasesAreVoicedAndNoSilentMouthDirections(){
        var scene=NeuroGamePreset.CUSTOM.scene("Говорит «Привет!», затем поднимает кулак и говорит «Мяу!»");
        assertEquals("Привет! ... Мяу!",scene.spokenText());
        assertTrue(scene.videoPrompt().contains("Привет! ... Мяу!"));
        assertTrue(scene.videoPrompt().contains("After the final audible syllable"));
        assertThrows(ResponseStatusException.class,()->NeuroGamePreset.CUSTOM.scene("Говорит «Привет», затем говорит ещё что-то"));
        for(var p:NeuroGamePreset.values())if(p!=NeuroGamePreset.CUSTOM){
            assertTrue(p.scene().videoPrompt().contains("Every articulated syllable"));
            assertTrue(p.scene().videoPrompt().contains("closed-mouth reaction"));
        }
    }
    @Test void shortHandHeartAndVoiceAreIndependent(){
        var scene=NeuroGamePreset.CUSTOM.scene("Делает руками сердечко и говорит «Привет»");
        assertEquals("Привет",scene.spokenText());
        assertTrue(scene.videoPrompt().contains("MANDATORY HAND HEART"));
        assertTrue(scene.videoPrompt().contains("thumb tips"));
        assertFalse(NeuroGamePreset.CUSTOM.scene("Говорит «Сердечко»").videoPrompt().contains("MANDATORY HAND HEART"));
        var original=NeuroGamePreset.CUSTOM.scene("нужно чтобы он сделал руками сердечко и сказал \"яжопич\"");
        assertTrue(NeuroGamePreset.CUSTOM.scene("Показывает лайк и говорит «Ого»").videoPrompt().contains("Required thumbs up"));
        assertTrue(NeuroGamePreset.CUSTOM.scene("Подмигивает и говорит «Салют»").videoPrompt().contains("Wink once"));
        assertEquals("яжопич",original.spokenText());
        assertTrue(original.videoPrompt().contains("MANDATORY HAND HEART"));
        assertEquals(2.15,NeuroReplacementPilotService.gameCut(original,1.6),.01);
        assertEquals(2.15,NeuroReplacementPilotService.gameCut(scene,1.6),.01);
        assertEquals(10,NeuroReplacementPilotService.gameCut(scene,9.9));
        for(var s:java.util.List.of(scene,NeuroGamePreset.BOILING.scene()))
            assertFalse(NeuroReplacementPilotService.gameDelivery(s).matches(".*[a-zA-Z].*"));
    }
    @Test void audioEndpointIgnoresPaddedSilence()throws Exception{
        byte[] pcm=new byte[24000*10*2];
        for(int i=0;i<24000*7;i++){short value=(short)(10000*Math.sin(2*Math.PI*i/80));pcm[2*i]=(byte)value;pcm[2*i+1]=(byte)(value>>8);}
        var wav=new java.io.ByteArrayOutputStream();
        var format=new javax.sound.sampled.AudioFormat(24000,16,1,true,false);
        try(var input=new javax.sound.sampled.AudioInputStream(new java.io.ByteArrayInputStream(pcm),format,24000*10)){
            javax.sound.sampled.AudioSystem.write(input,javax.sound.sampled.AudioFileFormat.Type.WAVE,wav);
        }
        assertEquals(7.0,NeuroReplacementPilotService.lastAudibleWavSecond(wav.toByteArray()),0.11);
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


