package ru.hothat.testbot.api;

import ru.hothat.config.ApiException;
import java.util.Set;

/** Versioned fixed mono PCM16 blocks; no arbitrary frame sizes. */
final class VoicePcmFormat {
    private static final Set<Integer> RATES=Set.of(16000,24000,32000,40000,48000);
    private static final int[] BLOCK_MS={80,100,160,200,320,400,480,560,640,800};
    private VoicePcmFormat(){}
    static int bytes(int rate,long contentLength){
        if(!RATES.contains(rate))throw ApiException.of("RVC_INVALID_BLOCK",400);
        for(int ms:BLOCK_MS)if(contentLength==rate*ms/1000*2)return (int)contentLength;
        throw ApiException.of("RVC_INVALID_BLOCK",400);
    }
    static int maxGameSequence(int rate,long contentLength){
        return rate*32*2/bytes(rate,contentLength);
    }
}
