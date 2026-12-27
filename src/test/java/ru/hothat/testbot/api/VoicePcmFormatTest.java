package ru.hothat.testbot.api;
import org.junit.jupiter.api.Test;
import ru.hothat.config.ApiException;
import static org.junit.jupiter.api.Assertions.*;
class VoicePcmFormatTest {
    @Test void cachedPreflightNeverOverridesLegacySequence(){
        assertEquals(23,VoicePcmFormat.sequence(23,null));
        assertEquals(23,VoicePcmFormat.sequence(0,"23"));
        assertThrows(ApiException.class,()->VoicePcmFormat.sequence(2,"23"));
        assertThrows(ApiException.class,()->VoicePcmFormat.sequence(0,"-1"));
        assertThrows(ApiException.class,()->VoicePcmFormat.sequence(0,"1024"));
        var warm=VoicePcmFormat.gameWarmup(org.springframework.http.ResponseEntity.ok(new byte[]{1}));
        assertEquals("1",warm.getHeaders().getFirst("X-HH-Sequence"));
        assertArrayEquals(new byte[]{1},warm.getBody());
    }
    @Test void onlyNegotiatedOrLegacySizeAccepted(){
        for(int rate:new int[]{16000,24000,32000,40000,48000}){
            int full=rate*800/1000*2;
            assertEquals(full,VoicePcmFormat.bytes(rate,full));
            for(int ms:new int[]{80,100,160,200,320,400,480,560,640,800}){
                int size=rate*ms/1000*2;
                assertEquals(size,VoicePcmFormat.bytes(rate,size));
                assertEquals(32000/ms,VoicePcmFormat.maxGameSequence(rate,size));
                assertEquals(400,VoicePcmFormat.maxAdaptiveGameSequence(rate,size));
            }
            assertEquals(40,VoicePcmFormat.maxGameSequence(rate,full));
            assertEquals(80,VoicePcmFormat.maxGameSequence(rate,full/2));
            assertThrows(ApiException.class,()->VoicePcmFormat.bytes(rate,full+1));
        }
        assertThrows(ApiException.class,()->VoicePcmFormat.bytes(44100,35280));
    }
}
