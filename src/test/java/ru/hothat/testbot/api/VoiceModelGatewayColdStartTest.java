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
        gateway.requireMatchReady(true);
        assertEquals(3,calls.get());
        assertEquals(VoiceModelGateway.PROFILES,gateway.available());
        assertEquals(3,calls.get());
    }
    @Test void classicAndDisabledRvcDoNotContactWorker(){
        VoiceModelGateway gateway=new VoiceModelGateway(new ObjectMapper()){
            @Override Set<String> fetchCatalog(){throw new AssertionError("must not request catalog");}
        };
        gateway.requireMatchReady(true);
        ReflectionTestUtils.setField(gateway,"enabled",true);
        gateway.requireMatchReady(false);
    }
}
