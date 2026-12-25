package ru.hothat.media.usecase;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.context.event.EventListener;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import ru.hothat.config.ApiException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Prepares a short, user-requested YouTube clip on HOT-HAT's server.
 *
 * The website cannot silently open a background tab and call play()/pause()
 * across origins. For a YouTube video not embeddable through the official API,
 * a controlled server-provided MP4 avoids both focus theft and recording a
 * YouTube loading screen. Only public, downloadable, non-DRM media can work.
 *
 * Process execution is bounded by duration, concurrency and response size.
 * The process receives a validated 11-character ID, not an arbitrary URL.
 */
@Service
@Slf4j
public class PrepareYoutubeMemeClipUseCase {
    // Favourites during game setup, opening Internet and explicit searches share one wake-up.
    private static final AtomicLong NEXT_WARMUP = new AtomicLong();

    public static void warmSourceForSearch() {
        String url = System.getenv("HOT_HAT_CLIP_SOURCE_URL");
        String token = System.getenv("HOT_HAT_CLIP_SOURCE_TOKEN");
        if (url == null || url.isBlank() || token == null || token.isBlank()) return;
        long now = System.currentTimeMillis(), due = NEXT_WARMUP.get();
        if (now < due || !NEXT_WARMUP.compareAndSet(due, now + 90_000)) return;
        PrivateYoutubeClipSource.warm(url);
    }

    private static final int CLIP_SECONDS = 10;
    private final PublishedSegmentSource published;

    public PrepareYoutubeMemeClipUseCase() { this(null); }

    @org.springframework.beans.factory.annotation.Autowired
    PrepareYoutubeMemeClipUseCase(PublishedSegmentSource source) { this.published = source; }
    private static final long MAX_RESPONSE_BYTES = 24L * 1024 * 1024;
    private static final int PROCESS_TIMEOUT_SECONDS = 75;
    private static final Semaphore PARALLEL = new Semaphore(2, true);
    private static final long SHARED_TTL_MS = 240_000;
    private static final int MAX_SHARED_CLIPS = 16;
    private static final long MAX_SHARED_BYTES = 3 * MAX_RESPONSE_BYTES;
    private final Map<String, SharedClip> shared = new LinkedHashMap<>(16, .75f, true);
    // Back off only the source video which actually failed. A challenge on one
    // ID must not disable other, unrelated or already prepared clips.
    private final ConcurrentHashMap<String, DeniedClip> denied = new ConcurrentHashMap<>();
    private record DeniedClip(String code, long until) { }
    static final String AGE_REQUIRED = "YOUTUBE_AGE_CONFIRMATION_REQUIRED";
    static final String BOT_REQUIRED = "YOUTUBE_BOT_CONFIRMATION_REQUIRED";
    private record SharedClip(CompletableFuture<byte[]> result, long expiresAt) { }

    /**
     * Explicit opt-in Railway smoke test for one supplied public video ID.
     * Disabled unless the service variable is present. It does not expose
     * an unauthenticated downloader endpoint and never blocks app startup.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void optionalSmokeTest() {
        String videoId = System.getenv("HOT_HAT_YOUTUBE_IMPORT_SMOKE_ID");
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")) return;
        new Thread(() -> {
            log.info("YouTube server import smoke test started id={}", videoId);
            try {
                byte[] bytes = run(videoId, 0.0);
                log.info("YouTube server import smoke test SUCCESS id={} bytes={}", videoId, bytes.length);
            } catch (RuntimeException error) {
                log.error("YouTube server import smoke test FAILED id={} detail={}", videoId, error.toString());
            }
        }, "youtube-clip-smoke").start();
    }

    /**
     * Share one ephemeral MP4 between the attacker and all receiving players.
     * Concurrent requests for the same exact selection await one conversion.
     */
    public byte[] run(String videoId, double requestedStart) {
        validate(videoId, requestedStart);
        // Consult the shared ready/in-flight clip FIRST. Refusing a second
        // offset must never hide a valid MP4 already prepared for this one.
        String key = videoId + ":" + Math.round(requestedStart * 1000);
        SharedClip clip;
        boolean producer = false;
        synchronized (shared) {
            long now = System.currentTimeMillis();
            shared.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
            clip = shared.get(key);
            if (clip == null) {
                DeniedClip refusal = denied.get(videoId);
                if (refusal != null && refusal.until() > now)
                    throw ApiException.of(refusal.code(), 422);
                if (refusal != null)
                    denied.remove(videoId, refusal);
                clip = new SharedClip(new CompletableFuture<>(), Long.MAX_VALUE);
                shared.put(key, clip);
                producer = true;
            }
        }
        if (producer) {
            try {
                byte[] data = published == null ? null : published.available(videoId,Math.round(requestedStart*1000));
                if (data == null) data = prepareUncached(videoId, requestedStart);
                synchronized (shared) {
                    denied.remove(videoId);
                    clip.result().complete(data);
                    shared.put(key, new SharedClip(clip.result(), System.currentTimeMillis() + SHARED_TTL_MS));
                    trimReadyClips();
                }
            } catch (RuntimeException error) {
                clip.result().completeExceptionally(error);
                synchronized (shared) { shared.remove(key, clip); }
                throw error;
            }
        }
        try {
            return clip.result().get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ApiException.of("YOUTUBE_IMPORT_INTERRUPTED", 503);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof RuntimeException problem) throw problem;
            throw ApiException.of("YOUTUBE_IMPORT_UNAVAILABLE", 503);
        }
    }

    // Caller holds shared. Keep the previous memory ceiling, and never evict a
    // conversion in progress when another player previews a different offset.
    private void trimReadyClips() {
        long bytes = 0;
        int count = 0;
        for (SharedClip entry : shared.values()) {
            if (entry.expiresAt() == Long.MAX_VALUE) continue;
            bytes += entry.result().join().length;
            count++;
        }
        var entries = shared.values().iterator();
        while ((bytes > MAX_SHARED_BYTES || count > MAX_SHARED_CLIPS) && entries.hasNext()) {
            SharedClip entry = entries.next();
            if (entry.expiresAt() == Long.MAX_VALUE) continue;
            bytes -= entry.result().join().length;
            count--;
            entries.remove();
        }
    }

    byte[] prepareUncached(String videoId, double requestedStart) {
        if (!PARALLEL.tryAcquire()) throw ApiException.of("YOUTUBE_IMPORT_BUSY", 429);
        Path workspace = null;
        try {
            // Use the isolated, token-protected MP4 source first when configured.
            // The local yt-dlp process remains a fallback if its region is temporarily unavailable.
            byte[] remote = PrivateYoutubeClipSource.fetchFromEnvironment(videoId, requestedStart);
            if (remote != null) return remote;
            workspace = Files.createTempDirectory("hot-hat-yt-");
            Path processLog = workspace.resolve("extractor.log");
            List<String> command = buildCommand(videoId, requestedStart, workspace);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(workspace.toFile());
            builder.redirectErrorStream(true);
            builder.redirectOutput(processLog.toFile());

            long started = System.nanoTime();
            Process process = builder.start();
            boolean exited;
            try {
                exited = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw ApiException.of("YOUTUBE_IMPORT_INTERRUPTED", 503);
            }
            if (!exited) {
                process.destroyForcibly();
                try { process.waitFor(2, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                throw ApiException.of("YOUTUBE_IMPORT_TIMEOUT", 504);
            }
            if (process.exitValue() != 0) {
                String detail = tail(processLog);
                String code = classifyExtractorFailure(detail);
                log.warn("YouTube clip import rejected id={} reason={} exit={}",videoId,code,process.exitValue());
                if (AGE_REQUIRED.equals(code))
                    denied.put(videoId, new DeniedClip(code, System.currentTimeMillis() + 10 * 60_000L));
                if (BOT_REQUIRED.equals(code))
                    denied.put(videoId, new DeniedClip(code, System.currentTimeMillis() + 3_000L));
                throw ApiException.of(code, 422);
            }
            Path mp4;
            try (Stream<Path> candidates = Files.list(workspace)) {
                mp4 = candidates.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".mp4"))
                        .findFirst()
                        .orElseThrow(() -> ApiException.of("YOUTUBE_IMPORT_NO_MP4", 422));
            }
            long bytes = Files.size(mp4);
            if (bytes < 2048 || bytes > MAX_RESPONSE_BYTES) {
                throw ApiException.of("YOUTUBE_IMPORT_SIZE_LIMIT", 413);
            }
            log.info("Prepared YouTube meme source id={} bytes={} elapsedMs={}",
                    videoId, bytes, Duration.ofNanos(System.nanoTime() - started).toMillis());
            return Files.readAllBytes(mp4);
        } catch (IOException e) {
            log.warn("YouTube clip import IO failure id={} detail={}", videoId, e.toString());
            throw ApiException.of("YOUTUBE_IMPORT_UNAVAILABLE", 503);
        } finally {
            if (workspace != null) deleteWorkspace(workspace);
            PARALLEL.release();
        }
    }

    // The extractor's actual text is authoritative; do not interpret every
    // 422 as a broken network, missing FFmpeg, or retriable video.
    static String classifyExtractorFailure(String raw) {
        String message = String.valueOf(raw).toLowerCase(Locale.ROOT);
        if (message.contains("confirm your age") || message.contains("age-restricted")
                || message.contains("age restricted"))
            return AGE_REQUIRED;
        if (message.contains("not a bot") || message.contains("unusual traffic"))
            return BOT_REQUIRED;
        return "YOUTUBE_IMPORT_UNAVAILABLE";
    }

    static void validate(String videoId, double start) {
        if (videoId == null || !videoId.matches("[A-Za-z0-9_-]{11}")
                || !Double.isFinite(start) || start < 0 || start > 7200) {
            throw ApiException.of("YOUTUBE_IMPORT_INVALID_SOURCE", 400);
        }
    }

    static List<String> buildCommand(String videoId, double start, Path directory) {
        validate(videoId, start);
        double end = start + CLIP_SECONDS;
        List<String> command = new ArrayList<>(List.of(
                "yt-dlp",
                "--ignore-config",
                "--no-playlist",
                "--force-ipv4",
                "--no-progress",
                "--no-part",
                "--socket-timeout", "10",
                "--retries", "1",
                "--fragment-retries", "1",
                "--concurrent-fragments", "1",
                "--js-runtimes", "node",
                // The alternate TV/Safari/embedded clients were smoke-tested
                // against a public video on Railway and hit the same bot challenge.
                // Keep yt-dlp's maintained default client selection here.
                "--download-sections", String.format(Locale.ROOT, "*%.3f-%.3f", start, end),
                "--force-keyframes-at-cuts",
                "--downloader-args", "ffmpeg_o:-preset veryfast -crf 21",
                "--format", "b[ext=mp4][height<=480]/b[height<=480]/bv*[height<=480]+ba/b",
                "--merge-output-format", "mp4",
                "--recode-video", "mp4",
                "--limit-rate", "2M",
                "--output", directory.resolve("clip.%(ext)s").toString()
        ));
        command.add("https://www.youtube.com/watch?v=" + videoId);
        return command;
    }

    private static String tail(Path logFile) {
        try {
            String value = Files.readString(logFile);
            return value.substring(Math.max(0, value.length() - 600))
                    .replaceAll("[\\r\\n]+", " ");
        } catch (IOException e) {
            return "no extractor log";
        }
    }

    private static void deleteWorkspace(Path directory) {
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); }
                catch (IOException e) { log.debug("Cannot clean YouTube temp file {}", p, e); }
            });
        } catch (IOException e) {
            log.debug("Cannot clean YouTube workspace {}", directory, e);
        }
    }
}
