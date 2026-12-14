package ru.hothat.testbot.usecase;

import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class NeuroWanNativeContractTest {
    @Test void nativeSongTempoBoundaryAllowsReportedCaseWithoutChangingLegacyLimit() {
        double legacy=ReflectionTestUtils.getField(NeuroReplacementPilotService.class,"MAX_SAFE_SPEECH_TEMPO") instanceof Number n?n.doubleValue():0;
        double nativeLimit=ReflectionTestUtils.getField(NeuroReplacementPilotService.class,"MAX_NATIVE_SONG_SPEECH_TEMPO") instanceof Number n?n.doubleValue():0;
        double required=(13.9+0.10)/9.65;
        assertTrue(required>legacy);
        assertTrue(required<=nativeLimit);
        assertTrue(1.47>nativeLimit);
    }

    @Test void photosAndAudioNeverSendVideoReference() {
        NeuroReplacementPilotService pilot=new NeuroReplacementPilotService(new ObjectMapper());
        try {
            NeuroScenePlan scene=ReflectionTestUtils.invokeMethod(NeuroReplacementPilotService.class,"songScene");
            List<String> images=List.of("https://example.test/one.jpg","https://example.test/two.jpg","https://example.test/three.jpg");
            Map<String,Object> body=ReflectionTestUtils.invokeMethod(pilot,"wanPhotoNativeFields",scene,images,"https://example.test/input.wav");
            assertEquals(images,body.get("image_urls"));
            assertFalse(body.containsKey("video_urls"));
            assertFalse(body.containsKey("image_url"));
            assertEquals(List.of("https://example.test/input.wav"),body.get("audio_urls"));
            assertEquals(true,body.get("audio"));
            assertEquals("720p",body.get("resolution"));
            assertEquals(10,body.get("duration"));
            Map<String,Object> quote=pilot.photoNativeConfig();
            assertEquals("photo",quote.get("scenario"));
            assertEquals(0,quote.get("wanReferenceSeconds"));
            assertEquals(255,quote.get("priceTotalEstimateRoubles"));
        } finally { pilot.close(); }
    }

    @Test void songNativeUsesExactSongAndSeparateNamespace() {
        NeuroReplacementPilotService pilot=new NeuroReplacementPilotService(new ObjectMapper());
        try {
            Map<String,Object> quote=pilot.songNativeConfig();
            assertEquals("Человек смотрит в камеру и поёт «я могууууу почесать яйцо, пока течет мой любимый кетчуп». Затем грозит кулаком в камеру и говорит «мяу».",quote.get("requestedAssignment"));
            assertEquals("song",quote.get("scenario"));
            assertEquals(false,quote.get("lipSyncEnabled"));
            assertEquals(true,quote.get("nativeAudioReference"));
            NeuroScenePlan scene=ReflectionTestUtils.invokeMethod(NeuroReplacementPilotService.class,"songScene");
            Map<String,Object> body=ReflectionTestUtils.invokeMethod(pilot,"wanNativeReferenceFields",scene,
                    "https://media.example.test/ref/input.mp4","https://media.example.test/still/input.jpg","https://media.example.test/speech/input.wav");
            assertEquals(List.of("https://media.example.test/speech/input.wav"),body.get("audio_urls"));
            assertEquals(true,body.get("audio"));
            assertTrue(((String)body.get("prompt")).contains("supplied singing audio"));
            assertFalse(((String)body.get("prompt")).contains("Lip Sync applied afterwards"));
            String id="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
            String room=ReflectionTestUtils.invokeMethod(NeuroReplacementPilotService.class,"songNativeRoom",id);
            assertTrue(room.startsWith("hat-fac7edsongnative"));
        } finally { pilot.close(); }
    }

    @Test void nativePayloadAndQuoteAreIndependentOfRtx4090() {
        NeuroReplacementPilotService pilot=new NeuroReplacementPilotService(new ObjectMapper());
        try {
            NeuroScenePlan scene=ReflectionTestUtils.invokeMethod(
                    NeuroReplacementPilotService.class,"keyboardRapScene");
            String video="https://media.example.test/ref/input.mp4";
            String image="https://media.example.test/still/input.jpg";
            String audio="https://media.example.test/speech/input.wav";
            Map<String,Object> nativeBody=ReflectionTestUtils.invokeMethod(
                    pilot,"wanNativeReferenceFields",scene,video,image,audio);
            assertNotNull(nativeBody);
            assertEquals(List.of(video),nativeBody.get("video_urls"));
            assertEquals(List.of(audio),nativeBody.get("audio_urls"));
            assertEquals(true,nativeBody.get("audio"));
            assertEquals("720p",nativeBody.get("resolution"));
            assertFalse(nativeBody.containsKey("image_url"));
            String prompt=(String)nativeBody.get("prompt");
            assertTrue(prompt.contains("Follow the supplied Russian speech audio exactly"));
            assertFalse(prompt.contains("overlaid later"));
            Map<String,Object> legacy=ReflectionTestUtils.invokeMethod(
                    pilot,"wanReferenceFields",scene,video,image);
            assertNotNull(legacy);
            assertEquals(false,legacy.get("audio"));
            assertFalse(legacy.containsKey("audio_urls"));
            Map<String,Object> quote=pilot.keyboardNativeConfig();
            assertEquals(251,quote.get("priceTotalEstimateRoubles"));
            assertEquals("browser WebGPU",quote.get("mattingBackend"));
            assertFalse(quote.containsKey("gpuOnline"));
        } finally { pilot.close(); }
    }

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
