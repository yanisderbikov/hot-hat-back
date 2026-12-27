package ru.hothat.testbot.api;

import ru.hothat.config.ApiException;
import java.util.Set;

/** Versioned fixed mono PCM16 blocks; no arbitrary frame sizes. */
final class VoicePcmFormat {
    private static final Set<Integer> RATES=Set.of(16000,24000,32000,40000,48000);
    private static final int[] BLOCK_MS={80,100,160,200,320,400,480,560,640,800};
    private VoicePcmFormat(){}
    // Stable per-stream URL lets a browser reuse the CORS preflight for the
    // entire shot. Old clients keep numbering each block in the query.
    static int sequence(int query,String header) {
        if(header==null)return query;
        if(query!=0 || !header.matches("[0-9]{1,3}"))throw ApiException.of("RVC_INVALID_BLOCK",400);
        return Integer.parseInt(header);
    }
    static org.springframework.http.ResponseEntity<byte[]> gameWarmup(org.springframework.http.ResponseEntity<byte[]> result){
        return org.springframework.http.ResponseEntity.status(result.getStatusCode()).headers(result.getHeaders())
            .header("X-HH-Sequence","1").body(result.getBody());
    }
    static int bytes(int rate,long contentLength){
        if(!RATES.contains(rate))throw ApiException.of("RVC_INVALID_BLOCK",400);
        for(int ms:BLOCK_MS)if(contentLength==rate*ms/1000*2)return (int)contentLength;
        throw ApiException.of("RVC_INVALID_BLOCK",400);
    }
    // Game membership, exact event and 30s deadline remain checked on every
    // block. An adaptive stream may start at 80ms and later grow to 800ms.
    static int maxAdaptiveGameSequence(int rate,long contentLength){
        bytes(rate,contentLength);
        return 32000/80;
    }
    static int maxGameSequence(int rate,long contentLength){
        return rate*32*2/bytes(rate,contentLength);
    }
}
