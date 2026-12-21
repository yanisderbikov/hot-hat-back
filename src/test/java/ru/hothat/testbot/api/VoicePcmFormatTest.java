package ru.hothat.testbot.api;
import org.junit.jupiter.api.Test;
import ru.hothat.config.ApiException;
import static org.junit.jupiter.api.Assertions.*;
class VoicePcmFormatTest {
    @Test void onlyNegotiatedOrLegacySizeAccepted(){
        for(int rate:new int[]{16000,24000,32000,40000,48000}){
            int full=rate*800/1000*2;
            assertEquals(full,VoicePcmFormat.bytes(rate,full));
            assertEquals(full/2,VoicePcmFormat.bytes(rate,full/2));
            assertEquals(40,VoicePcmFormat.maxGameSequence(rate,full));
            assertEquals(80,VoicePcmFormat.maxGameSequence(rate,full/2));
            assertThrows(ApiException.class,()->VoicePcmFormat.bytes(rate,full+1));
        }
        assertThrows(ApiException.class,()->VoicePcmFormat.bytes(44100,35280));
    }
}
