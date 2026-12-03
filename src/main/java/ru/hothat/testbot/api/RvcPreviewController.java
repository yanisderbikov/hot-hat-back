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
@RequestMapping("/api/v2/admin/rvc")
@PreAuthorize("hasRole('OWNER')")
@SecurityRequirement(name = "Bearer")
public class RvcPreviewController {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RvcPreviewController.class);
    private static final String INTERNAL = "http://hot-hat-rvc-cpu.railway.internal:8080";
    private static final Set<Integer> RATES = Set.of(16000, 24000, 32000, 40000, 48000);
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore admission = new Semaphore(3);

    @Value("${HOT_HAT_RVC_PREVIEW_ENABLED:false}") private boolean enabled;
    @Value("${HOT_HAT_RVC_URL:}") private String url;
    @Value("${HOT_HAT_RVC_TOKEN:}") private String token;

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
