package ru.hothat.testbot.api;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.SabotageEvent;
import ru.hothat.game.store.MatchStore;
import ru.hothat.game.port.RoomLifecyclePort;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.stream.Stream;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Owner-only local studio monitoring; no recording, persistent audio or public model access. */
@RestController
@RequestMapping("/api/v2")
@SecurityRequirement(name = "Bearer")
public class BogdanVoiceController {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BogdanVoiceController.class);
    private static final String INTERNAL = "http://hot-hat-bogdan-rvc.railway.internal:8080";
    private static final Set<Integer> RATES = Set.of(16000, 24000, 32000, 40000, 48000);
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(12)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore admission = new Semaphore(3);
    private final AtomicBoolean preparing = new AtomicBoolean(false);
    private final AtomicLong preparedUntil = new AtomicLong(0);
    private final MatchStore matches;
    private final RoomLifecyclePort rooms;

    public BogdanVoiceController(MatchStore matches, RoomLifecyclePort rooms) {
        this.matches=matches;
        this.rooms=rooms;
    }

    // Game clients can convert only their own microphone during a real,
    // server-issued Bogdan attack. Owner preview stays on the admin endpoints.
    static boolean eligible(MatchState state, String uid, String eventId, long now) {
        if (state == null || uid == null || state.getPhase()!=MatchPhase.ACTIVE ||
                state.isPaused() || !uid.equals(state.getExplainerUid()) ||
                !state.isPlayer(uid)) return false;
        return Stream.concat(Stream.ofNullable(state.getLastEvent()),state.getRecentEvents().stream())
                .anyMatch(e -> eligibleEvent(state,e,uid,eventId,now));
    }

    private static boolean eligibleEvent(MatchState state,SabotageEvent e,String uid,String id,long now) {
        if(e==null || !id.equals(e.id()) || !uid.equals(e.targetUid()) ||
                e.gameNumber()!=state.getGameNumber() || e.createdAtMs()>now ||
                e.durationMs()<=0 || now-e.createdAtMs()>=Math.min(30000,e.durationMs())) return false;
        if(state.getTurnStartedAtMs()!=null && e.createdAtMs()<state.getTurnStartedAtMs()) return false;
        // Legacy test bot events are deliberately remapped by the client
        // to Bogdan/Prokurish; only a genuine bot event in a test room may qualify.
        if(state.isTestRoom() && state.isTestBot(e.attackerUid()))
            return Set.of("voice_bogdan","mask_gaddafi","mask_kit_penot").contains(e.type());
        return state.isSabotageMode() && "voice_bogdan".equals(e.type()) &&
                state.getLocks().voiceUntil()>now;
    }

    private String gameStream(HotHatUser user,String roomId,String eventId) {
        requireConfigured();
        if(user==null || !roomId.matches("hat-[a-f0-9]{16}") ||
                !eventId.matches("(?:sab_|test-sab-)[a-f0-9]{8,40}") ||
                !rooms.isMember(roomId,user.uid()) ||
                !eligible(matches.read(roomId),user.uid(),eventId,System.currentTimeMillis()))
            throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        return boundStream(user.uid(),roomId,eventId);
    }

    // The browser rotates streamId when the selected microphone changes.
    // A late close for a previous track cannot erase the new sequence.
    static String microphoneStream(String bound,String streamId){
        if(streamId==null)return bound;
        if(!streamId.matches("[a-f0-9]{32}"))throw ApiException.of("RVC_INVALID_BLOCK",400);
        return boundStream(bound,"game-mic",streamId);
    }

    static String boundStream(String uid,String roomId,String eventId) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(
                (uid+"\n"+roomId+"\n"+eventId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest,0,16);
        } catch(java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    // Warm a sleeping worker while the players are in the sabotage lobby.
    // No PCM or model access is granted by this endpoint, and concurrent
    // participants share a single bounded background attempt.
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/game/bogdan/{roomId}/prepare")
    public ResponseEntity<Void> prepare(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId) {
        if(user==null||!roomId.matches("hat-[a-f0-9]{16}")||!rooms.isMember(roomId,user.uid()))
            throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        prepareInBackground();
        return isPrepared()?ResponseEntity.noContent().build():ResponseEntity.accepted().build();
    }

    // Caller has already checked room/conference membership. Shared with calls.
    boolean isPrepared(){return preparedUntil.get()>System.currentTimeMillis();}

    private volatile int warmupStage;
    int progress(){return preparing.get()?warmupStage:0;}
    void prepareInBackground() {
        requireConfigured();
        if(preparedUntil.get()>System.currentTimeMillis()+12000||!preparing.compareAndSet(false,true))
            return;
        Thread worker=new Thread(()->{
            long deadline=System.nanoTime()+Duration.ofSeconds(100).toNanos();
            try {
                while(System.nanoTime()<deadline){
                    try{
                        var response=proxy("/warmup",new byte[0],2048,false,null,0,0,true);
                        var status=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getBody());
                        if(status.path("loading").asBoolean()){
                            warmupStage=switch(status.path("stage").asText()){
                                case "model" -> 50;
                                case "inference" -> 75;
                                default -> 0;
                            };
                        }
                        if(!status.path("ready").asBoolean()||!"bogdan".equals(status.path("profile").asText())
                           ||!"7881c7488554a31784759b30316a352c049dccf8e4f5fe57a4b93c2c0016086d".equals(status.path("sha256").asText()))
                            throw new IOException("No verified Bogdan model");
                        preparedUntil.set(System.currentTimeMillis()+30000);
                        return;
                    }catch(ApiException|IOException e){
                        try{Thread.sleep(3000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();return;}
                    }
                }
            }finally{warmupStage=0;preparing.set(false);}
        },"bogdan-rvc-prewarm");
        worker.setDaemon(true);
        worker.start();
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/game/bogdan/{roomId}/{eventId}/warmup")
    public ResponseEntity<byte[]> gameWarmup(@AuthenticationPrincipal HotHatUser user,
            @PathVariable String roomId,@PathVariable String eventId) {
        gameStream(user,roomId,eventId);
        return VoicePcmFormat.gameWarmup(proxy("/warmup",new byte[0],2048,false,null,0,0));
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping(value="/game/bogdan/{roomId}/{eventId}/convert",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> gameConvert(@AuthenticationPrincipal HotHatUser user,
            @PathVariable String roomId,@PathVariable String eventId,
            @RequestParam int sampleRate,@RequestParam int sequence,HttpServletRequest request) throws IOException {
        sequence=VoicePcmFormat.sequence(sequence,request.getHeader("X-HH-Sequence"));
        String stream=microphoneStream(gameStream(user,roomId,eventId),request.getParameter("streamId"));
        if(!RATES.contains(sampleRate)||sequence<0||sequence>=VoicePcmFormat.maxAdaptiveGameSequence(sampleRate,request.getContentLengthLong()))
            throw ApiException.of("RVC_INVALID_BLOCK",400);
        int size=VoicePcmFormat.bytes(sampleRate,request.getContentLengthLong());
        if(request.getContentLengthLong()!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        byte[] pcm=request.getInputStream().readNBytes(size+1);
        if(pcm.length!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        return proxy("/convert",pcm,size,true,stream,sequence,sampleRate);
    }

    @PreAuthorize("isAuthenticated()")
    @PostMapping("/game/bogdan/{roomId}/{eventId}/close")
    public ResponseEntity<byte[]> gameClose(@AuthenticationPrincipal HotHatUser user,
            @PathVariable String roomId,@PathVariable String eventId,HttpServletRequest request) {
        // Closing is restricted to the caller's derived stream, even after the event expires.
        if(user==null||!roomId.matches("hat-[a-f0-9]{16}")||
                !eventId.matches("(?:sab_|test-sab-)[a-f0-9]{8,40}"))
            throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        return proxy("/stream/close",new byte[0],2048,false,microphoneStream(boundStream(user.uid(),roomId,eventId),request.getParameter("streamId")),0,0);
    }

    @Value("${HOT_HAT_BOGDAN_ENABLED:false}") private boolean enabled;
    @Value("${HOT_HAT_BOGDAN_URL:}") private String url;
    @Value("${HOT_HAT_BOGDAN_TOKEN:}") private String token;

    private void requireConfigured() {
        if (!enabled || !INTERNAL.equals(url) || token == null || token.isBlank())
            throw ApiException.of("RVC_PREVIEW_DISABLED", 503);
    }

    @PreAuthorize("hasRole('OWNER')")
    @GetMapping("/admin/bogdan/availability")
    public java.util.Map<String,Boolean> availability() {
        requireConfigured();
        return java.util.Map.of("enabled",true);
    }

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/bogdan/close")
    public ResponseEntity<byte[]> close(@RequestParam String streamId) {
        requireConfigured();
        if (!streamId.matches("[0-9a-f]{32}")) throw ApiException.of("RVC_INVALID_BLOCK",400);
        return proxy("/stream/close", new byte[0], 2048, false, streamId, 0, 0);
    }

    private static final long ARCHIVE_BYTES = 78569814L;
    private static final int CHUNK_BYTES = 512 * 1024;

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/bogdan/archive/status")
    public ResponseEntity<byte[]> archiveStatus() {
        return archiveProxy("/model/upload/status", new byte[0], 30);
    }

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping(value="/admin/bogdan/archive/chunk", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> archiveChunk(@RequestParam long offset, HttpServletRequest request) throws IOException {
        requireConfigured();
        if (offset < 0 || offset >= ARCHIVE_BYTES || offset % CHUNK_BYTES != 0)
            throw ApiException.of("RVC_INVALID_ARCHIVE",400);
        int size = (int)Math.min(CHUNK_BYTES, ARCHIVE_BYTES-offset);
        if (request.getContentLengthLong()!=size) throw ApiException.of("RVC_INVALID_ARCHIVE",400);
        byte[] data=request.getInputStream().readNBytes(size+1);
        if(data.length!=size) throw ApiException.of("RVC_INVALID_ARCHIVE",400);
        return archiveProxy("/model/upload/chunk?offset="+offset,data,45);
    }

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/bogdan/archive/finish")
    public ResponseEntity<byte[]> archiveFinish() {
        return archiveProxy("/model/upload/finish", new byte[0], 180);
    }

    private ResponseEntity<byte[]> archiveProxy(String path, byte[] data, int timeout) {
        requireConfigured();
        if (!admission.tryAcquire()) throw ApiException.of("RVC_BUSY",503);
        try {
            var upstream = HttpRequest.newBuilder(URI.create(INTERNAL + path))
                    .timeout(Duration.ofSeconds(timeout))
                    .header("Authorization","Bearer " + token)
                    .header("Content-Type",MediaType.APPLICATION_OCTET_STREAM_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
            var response = client.send(upstream,HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                byte[] payload = body.readNBytes(2049);
                int status=response.statusCode();
                if (status!=200 || payload.length>2048) {
                    LOG.warn("Bogdan archive request {} upstream status={}",path.split("\\?")[0],status);
                    throw ApiException.of("RVC_ARCHIVE_REJECTED",status==400||status==409?status:503);
                }
                return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                        .contentType(MediaType.APPLICATION_JSON).body(payload);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.of("RVC_UNAVAILABLE",503);
        } catch (IOException e) {
            LOG.warn("Bogdan archive transport: {}", e.getClass().getSimpleName());
            throw ApiException.of("RVC_UNAVAILABLE",503);
        } finally {
            admission.release();
        }
    }

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/bogdan/warmup")
    public ResponseEntity<byte[]> warmup() {
        return proxy("/warmup", new byte[0], 2048, false, null, 0, 0);
    }

    @PreAuthorize("hasRole('OWNER')")
    @PostMapping(value="/admin/bogdan/convert", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> convert(@RequestParam int sampleRate,
            @RequestParam String streamId, @RequestParam int sequence,
            HttpServletRequest request) throws IOException {
        requireConfigured();
        if (!RATES.contains(sampleRate) || !streamId.matches("[0-9a-f]{32}")
                || sequence < 0 || sequence >= 1000000)
            throw ApiException.of("RVC_INVALID_BLOCK", 400);
        int size = VoicePcmFormat.bytes(sampleRate,request.getContentLengthLong());
        if (request.getContentLengthLong() != size)
            throw ApiException.of("RVC_INVALID_BLOCK", 400);
        byte[] pcm = request.getInputStream().readNBytes(size + 1);
        if (pcm.length != size) throw ApiException.of("RVC_INVALID_BLOCK", 400);
        return proxy("/convert", pcm, size, true, streamId, sequence, sampleRate);
    }

    ResponseEntity<byte[]> proxy(String path, byte[] body, int limit,
            boolean audio, String streamId, int sequence, int sampleRate) {
        return proxy(path,body,limit,audio,streamId,sequence,sampleRate,false);
    }
    private ResponseEntity<byte[]> proxy(String path, byte[] body, int limit,
                                 boolean audio, String streamId, int sequence, int sampleRate, boolean poll) {
        requireConfigured();
        if (!admission.tryAcquire()) throw ApiException.of("RVC_BUSY", 503);
        try {
            var builder = HttpRequest.newBuilder(URI.create(INTERNAL + path))
                    .timeout(Duration.ofSeconds(audio ? 9 : 55))
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if (poll) builder.header("X-RVC-Wait","0");
            if ("/warmup".equals(path)) builder.header("X-RVC-Short-Blocks","3");
            if ("/stream/close".equals(path)) builder.header("X-Stream-Id",streamId);
            if (audio) builder.header("Content-Type", "application/octet-stream")
                    .header("X-Stream-Id", streamId)
                    .header("X-Sequence", Integer.toString(sequence))
                    .header("X-Sample-Rate", Integer.toString(sampleRate));
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                if (response.statusCode() != 200) {
                    LOG.warn("RVC proxy {} upstream status={}", path,response.statusCode());
                    throw ApiException.of("RVC_UNAVAILABLE", 503);
                }
                byte[] data = input.readNBytes(limit + 1);
                if (data.length > limit || (audio && data.length != limit))
                    throw ApiException.of("RVC_INVALID_RESPONSE", 503);
                var result = ResponseEntity.ok()
                        .header(HttpHeaders.CACHE_CONTROL, "private, no-store");
                response.headers().firstValue("X-RVC-Compute-Ms").ifPresent(v -> result.header("X-RVC-Compute-Ms", v));
                return result
                        .contentType(audio ? MediaType.APPLICATION_OCTET_STREAM : MediaType.APPLICATION_JSON)
                        .body(data);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.of("RVC_UNAVAILABLE", 503);
        } catch (IOException e) {
            LOG.warn("RVC proxy {} transport error: {}",path,e.getClass().getSimpleName());
            throw ApiException.of("RVC_UNAVAILABLE", 503);
        } finally {
            admission.release();
        }
    }
}
