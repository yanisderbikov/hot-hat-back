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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Semaphore;

/** Owner-only local studio monitoring; no recording, persistent audio or public model access. */
@RestController
@RequestMapping("/api/v2/admin/bogdan")
@PreAuthorize("hasRole('OWNER')")
@SecurityRequirement(name = "Bearer")
public class BogdanVoiceController {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BogdanVoiceController.class);
    private static final String INTERNAL = "http://hot-hat-bogdan-rvc.railway.internal:8080";
    private static final Set<Integer> RATES = Set.of(16000, 24000, 32000, 40000, 48000);
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore admission = new Semaphore(3);

    @Value("${HOT_HAT_BOGDAN_ENABLED:false}") private boolean enabled;
    @Value("${HOT_HAT_BOGDAN_URL:}") private String url;
    @Value("${HOT_HAT_BOGDAN_TOKEN:}") private String token;

    private void requireConfigured() {
        if (!enabled || !INTERNAL.equals(url) || token == null || token.isBlank())
            throw ApiException.of("RVC_PREVIEW_DISABLED", 503);
    }

    @GetMapping("/availability")
    public java.util.Map<String,Boolean> availability() {
        requireConfigured();
        return java.util.Map.of("enabled",true);
    }

    @PostMapping("/close")
    public ResponseEntity<byte[]> close(@RequestParam String streamId) {
        requireConfigured();
        if (!streamId.matches("[0-9a-f]{32}")) throw ApiException.of("RVC_INVALID_BLOCK",400);
        return proxy("/stream/close", new byte[0], 2048, false, streamId, 0, 0);
    }

    private static final long ARCHIVE_BYTES = 78569814L;
    private static final int CHUNK_BYTES = 512 * 1024;

    @PostMapping("/archive/status")
    public ResponseEntity<byte[]> archiveStatus() {
        return archiveProxy("/model/upload/status", new byte[0], 30);
    }

    @PostMapping(value="/archive/chunk", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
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

    @PostMapping("/archive/finish")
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

    @PostMapping("/warmup")
    public ResponseEntity<byte[]> warmup() {
        return proxy("/warmup", new byte[0], 2048, false, null, 0, 0);
    }

    @PostMapping(value="/convert", consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> convert(@RequestParam int sampleRate,
            @RequestParam String streamId, @RequestParam int sequence,
            HttpServletRequest request) throws IOException {
        requireConfigured();
        if (!RATES.contains(sampleRate) || !streamId.matches("[0-9a-f]{32}")
                || sequence < 0 || sequence >= 1000000)
            throw ApiException.of("RVC_INVALID_BLOCK", 400);
        int size = sampleRate * 800 / 1000 * 2;
        if (request.getContentLengthLong() != size)
            throw ApiException.of("RVC_INVALID_BLOCK", 400);
        byte[] pcm = request.getInputStream().readNBytes(size + 1);
        if (pcm.length != size) throw ApiException.of("RVC_INVALID_BLOCK", 400);
        return proxy("/convert", pcm, size, true, streamId, sequence, sampleRate);
    }

    private ResponseEntity<byte[]> proxy(String path, byte[] body, int limit,
            boolean audio, String streamId, int sequence, int sampleRate) {
        requireConfigured();
        if (!admission.tryAcquire()) throw ApiException.of("RVC_BUSY", 503);
        try {
            var builder = HttpRequest.newBuilder(URI.create(INTERNAL + path))
                    .timeout(Duration.ofSeconds(audio ? 9 : 55))
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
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
