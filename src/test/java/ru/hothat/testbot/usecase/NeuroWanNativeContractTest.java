package ru.hothat.testbot.usecase;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class NeuroWanNativeContractTest {
    @Test void nativeExperimentDoesNotUseServerQueueOrLipSync() throws Exception {
        String source=Files.readString(Path.of("src/main/java/ru/hothat/testbot/usecase/NeuroReplacementPilotService.java"));
        assertTrue(source.contains("hat-fac7edkeyboardnative"));
        assertTrue(source.contains("fields.put(\"audio_urls\",List.of(audioUrl))"));
        assertTrue(source.contains("fields.put(\"audio\",true)"));
        String start=source.substring(source.indexOf("public Map<String,Object> startKeyboardNative("),source.indexOf("private boolean gpuWorkerRecentlySeen()"));
        assertFalse(start.contains("gpuWorkerRecentlySeen()"));
        assertFalse(start.contains("gpuPower"));
        assertTrue(start.contains("keyboardNativeRoom(testId)"));
        String finish=source.substring(source.indexOf("// Preserve Wan's actual audio"),source.indexOf("// The voice is synthesized by the EXISTING"));
        assertTrue(finish.contains("objectStore.put(finalKey,acting"));
        assertFalse(finish.contains("muxWanAndVoice"));
        assertFalse(finish.contains("paidStage"));
        assertFalse(finish.contains("__diag.serverMatte"));
    }
}
