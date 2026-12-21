package ru.hothat.testbot.api;

import ru.hothat.config.ApiException;
import java.util.Set;

/** Legacy 800ms and negotiated 400ms mono PCM16; no arbitrary frame sizes. */
final class VoicePcmFormat {
    private static final Set<Integer> RATES=Set.of(16000,24000,32000,40000,48000);
    private VoicePcmFormat(){}
    static int bytes(int rate,long contentLength){
        if(!RATES.contains(rate))throw ApiException.of("RVC_INVALID_BLOCK",400);
        int full=rate*800/1000*2,shortBlock=full/2;
        if(contentLength!=full&&contentLength!=shortBlock)throw ApiException.of("RVC_INVALID_BLOCK",400);
        return (int)contentLength;
    }
    static int maxGameSequence(int rate,long contentLength){
        return bytes(rate,contentLength)==rate*800/1000*2?40:80;
    }
}
