package ru.hothat.testbot.api;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class VoiceModelGatewayColdStartTest {
    @Test void transientFailureAndPartialCatalogAreRetriedBeforeReadiness(){
        AtomicInteger calls=new AtomicInteger();
        VoiceModelGateway gateway=new VoiceModelGateway(new ObjectMapper()){
            @Override Set<String> fetchCatalog() throws Exception {
                int call=calls.incrementAndGet();
                if(call==1)throw new java.io.IOException("cold worker");
                if(call==2)return Set.of("potsyk");
                return PROFILES;
            }
        };
        ReflectionTestUtils.setField(gateway,"enabled",true);
        assertEquals(VoiceModelGateway.PROFILES,gateway.available());
        assertEquals(3,calls.get());
        assertEquals(VoiceModelGateway.PROFILES,gateway.available());
        assertEquals(3,calls.get());
    }
    @Test void classicAndDisabledRvcDoNotContactWorker(){
        VoiceModelGateway gateway=new VoiceModelGateway(new ObjectMapper()){
            @Override Set<String> fetchCatalog(){throw new AssertionError("must not request catalog");}
        };
        gateway.warmForGame(true);
        ReflectionTestUtils.setField(gateway,"enabled",true);
        gateway.warmForGame(false);
    }

    @Test void coldStartAndStatusNeverWaitForStorageOrEnableAnUnloadedVoice(){
        var wakes=new AtomicInteger();
        var gateway=new VoiceModelGateway(new ObjectMapper()){
            @Override void prepareConferenceInBackground(){wakes.incrementAndGet();}
            @Override Set<String> fetchCatalog(){throw new AssertionError("storage in start path");}
        };
        ReflectionTestUtils.setField(gateway,"enabled",true);
        ReflectionTestUtils.setField(gateway,"token","test");
        gateway.warmForGame(false);
        assertEquals(0,wakes.get());
        gateway.warmForGame(true);
        assertEquals(1,wakes.get());
        var status=new VoiceModelsController(gateway,null,null).available(null);
        assertEquals(VoiceModelGateway.PROFILES.stream().sorted().toList(),status.get("profiles"));
        assertEquals(java.util.List.of(),status.get("residentProfiles"));
        assertThrows(ru.hothat.config.ApiException.class,()->gateway.requireAvailable("ghost"));
        ReflectionTestUtils.setField(gateway,"residentCheckedAt",System.currentTimeMillis());
        ReflectionTestUtils.setField(gateway,"residentProfiles",Set.of("ghost"));
        assertDoesNotThrow(()->gateway.requireAvailable("ghost"));
        assertThrows(ru.hothat.config.ApiException.class,()->gateway.requireAvailable("toretto"));
    }
}
