package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import java.util.concurrent.Callable;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.hothat.common.storage.ObjectStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Four GenAPI stages, with no retries of *paid* POSTs: Kling video editing,
 * TTS, Chatterbox voice transfer, and lip synchronization. A room gets one
 * paid experiment; any duplicate POST returns its existing task.
 *
 * This pilot is intentionally in memory; production needs durable queue state,
 * media storage and explicit economy limits before exposure to normal players.
 */
@Service
public class NeuroReplacementPilotService {
    private static final Logger LOG = LoggerFactory.getLogger(NeuroReplacementPilotService.class);
    private static final URI GENAPI = URI.create("https://api.gen-api.ru/api/v1/");
    @Value("${NEURO_REFERENCE_PUBLIC_ORIGIN:https://hot-hat-back.up.railway.app}")
    private String referencePublicOrigin;
    // Optional one-time rescue of a specific previously paid Wan video.
    // This never calls paid provider APIs and activates ONLY after Immers
    // advertises the upgraded worker protocol on the authenticated queue.
    @Value("${NEURO_GPU_AUTO_RETRY_JOB_ID:}")
    private String autoRetryJobId;

    private static final int MAX_VIDEO_BYTES = 16 * 1024 * 1024;
    private static final int MAX_VOICE_BYTES = 3 * 1024 * 1024;
    private static final int MAX_RESULT_BYTES = 40 * 1024 * 1024;
    // This is a fresh performance, not an edit of the recorded person's gestures.
    // The reference camera video supplies identity, webcam room, and habitual
    // facial presence; the directed acting comes from the prompt.
    private static final String SPOKEN_TEXT = "А вы всё ещё кипятите? ... Тогда мы идём к вам!";
    private static final String VIDEO_MODEL_ID = "kling-video-o3";
    private static final String WAN_VIDEO_MODEL_ID = "wan-3";
    // Save the provider on each job. Historical paid Kling IDs are immutable.
    private static final String JOB_VIDEO_MODEL_KEY = "__diag.videoModel";
    private static final String VIDEO_ACTING_MODE = "reference-to-video";
    // GenAPI O3 requires the dedicated video-reference mode for video_url (Pro only).
    // A moving video reference replays the original person's gestures.
    // A single still frame is the ONLY input to the new directed acting model.
    private static final String VIDEO_INPUT_REFERENCE_MODE = "image-to-video";
    private static final double MAX_ACCEPTED_SOURCE_COPY_SSIM = 0.94;
    private static final int VIDEO_DURATION_SECONDS = 15;
    // GenAPI lipsync endpoint accepts cut_off (its documented default).
    // "silence" is rejected by GenAPI HTTP 422 even though other upstream
    // vendors advertise it. Our aligned audio is padded to exactly match
    // the video, so cut_off cannot drop spoken words.
    private static final String LIPSYNC_SYNC_MODE = "cut_off";
    // Upper bound for local pitch-preserving tempo correction. Never crop spoken words.
    private static final double MAX_SAFE_SPEECH_TEMPO = 1.45;
    // SCRUM-74: allow a tiny measurement tolerance for the native song only.
    private static final double MAX_NATIVE_SONG_SPEECH_TEMPO = 1.46;
    private static final String TTS_MODEL_ID = "gemini-tts";
    private static final String SPEECH_STYLE =
            "Russian male human speaker delivering a playful, expressive, clear catchphrase to a friend. " +
            "Warm natural conversational intonation, precise Russian pronunciation and consonants. " +
            "Speak unhurriedly; ask the first question with amused curiosity, take a meaningful pause, " +
            "then say the second sentence with a confident smile and enthusiastic emphasis. " +
            "No announcer voice, no robotic monotone, no shouting, no added words. " +
            "The question and exclamation must remain clearly intelligible.";
    private static final String VIDEO_PROMPT =
            "Create a NEW realistic, continuous 15-second webcam performance based on @Video1 as an " +
            "APPEARANCE AND SET REFERENCE ONLY, NOT as motion to copy. Preserve exactly the same adult " +
            "man's recognizable facial proportions, beard, hairstyle, age, white T-shirt, lighting, " +
            "window, furniture, room, fixed webcam position and framing. Observe the person's natural " +
            "facial presence and microexpressions in the reference; make the new performance convincingly " +
            "human, with relaxed breathing, genuine playful smiling, natural head motion, no stiff gestures. " +
            "IMPORTANT: entirely REPLACE the recorded head-scratching/hair-touching motion. " +
            "The man MUST NOT touch his hair, face, head or ears. " +
            "0-1.5s: sitting naturally and looking slightly away, he turns his head to look directly " +
            "into the webcam and makes warm eye contact. " +
            "1.5-4.8s: he looks straight at us with an amused, expressive questioning face and clearly " +
            "speaks the Russian phrase 'А вы всё ещё кипятите?' Slowly, with animated eyebrows and " +
            "distinct speech mouth movement. " +
            "4.8-5.5s: deliberate short silent pause; mouth closed, engaging eye contact. " +
            "5.5-8.5s: he confidently and playfully speaks 'Тогда мы идём к вам!' with a broad genuine " +
            "smile, looking straight into the lens. " +
            "8.5-10s: he raises his RIGHT hand clearly in front of his chest, close to the lens and " +
            "fully visible, gives an unmistakable THUMBS-UP (only thumb extended vertically, other " +
            "four fingers curled), holds it long enough to recognize, and smiles. " +
            "10-11s: he lowers that hand naturally. " +
            "11-12.5s: raises his open right hand again, gives a clear friendly SIDE-TO-SIDE GOODBYE WAVE " +
            "toward the camera. Five fingers spread, palm facing camera, hand moves left and right. " +
            "12.5-15s: lowers his hand, pushes back from his chair, clearly STANDS UP and WALKS AWAY " +
            "toward the side of the room, fully leaving the webcam view. The chair remains empty. " +
            "One seamless static shot, real hands and fingers, photorealistic identity, unbroken room. " +
            "Mouth should move ONLY while the two sentences are spoken; mouth closed in the rest. " +
            "NO hair grooming, NO frozen head pose, NO camera movement, NO jump cut, " +
            "NO duplicate person, NO subtitles, NO extra objects, NO alternate dialogue.";
    private final ObjectMapper json;
    // Package-private HTTP injection seam enables a complete no-charge provider
    // simulation in JUnit. Production still uses the real pinned endpoint.
    private final HttpClient http;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
        Thread worker = new Thread(task, "neuro-replacement-pilot");
        worker.setDaemon(true);
        return worker;
    });
    // Game orders wait on remote providers most of their lifetime. Eight
    // independent I/O workers, but native media stages share ONE fair permit.
    // Do not increase the general lab executor or parallel FFmpeg workload.
    private final ExecutorService gameExecutor = Executors.newFixedThreadPool(8, task -> {
        Thread worker = new Thread(task,"neuro-game-provider");
        worker.setDaemon(true);
        return worker;
    });
    private ExecutorService executorFor(Job job){return gamePhotoMode(job)?gameExecutor:executor;}
    private <T> T gameMedia(Job job,Callable<T> operation) throws Exception {
        if(!gamePhotoMode(job))return operation.call();
        gameFinalizationPermit.acquire();
        try{return operation.call();}finally{gameFinalizationPermit.release();}
    }
    // A paid MP4 recovery can decode/encode HD video. Never perform that work
    // in an HTTP GET handler or run concurrent heavyweight repair processes.
    private final ExecutorService recoveryExecutor = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "neuro-paid-mp4-recovery");
        worker.setDaemon(true);
        return worker;
    });
    private final Map<String, Job> byRoom = new ConcurrentHashMap<>();
    // Keep the Railway backend media working set bounded. A concurrent native HD transcode can
    // OOM-kill the entire API; only one no-charge character export at a time.
    private final Semaphore gameFinalizationPermit = new Semaphore(1, true);
    private final Semaphore characterTranscodePermit = new Semaphore(1);
    private JdbcTemplate jdbc;
    private ObjectStore objectStore;

    @Autowired(required = false)
    public void setObjectStore(ObjectStore objectStore) { this.objectStore = objectStore; }

    @Autowired(required = false)
    public void setJdbcTemplate(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // SCRUM-65: optional Immers power controller (Unshelve/Shelve of the RTX 4090).
    private NeuroGpuPowerManager gpuPower;

    @Autowired(required = false)
    public void setGpuPower(NeuroGpuPowerManager gpuPower) { this.gpuPower = gpuPower; }

    /** Persist references before billable requests and after each stage. */
    private void persist(Job job) {
        if (jdbc == null) return; // unit tests without a Spring context
        try {
            jdbc.update("""
                INSERT INTO neuro_replacement_job
                 (job_id,room_id,owner_uid,state,stage,provider_requests,final_video_url,final_video_key,error_message,
                  source_camera_key,source_voice_key,source_camera_mime,source_voice_mime,window_start_seconds,submitting_model,scene_assignment,updated_at)
                VALUES (?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,?,?,?,?,?,now())
                ON CONFLICT (job_id) DO UPDATE SET
                 state=EXCLUDED.state,stage=EXCLUDED.stage,
                 provider_requests=EXCLUDED.provider_requests,
                 final_video_url=EXCLUDED.final_video_url,
                 final_video_key=EXCLUDED.final_video_key,
                 error_message=EXCLUDED.error_message,
                 source_camera_key=EXCLUDED.source_camera_key,
                 source_voice_key=EXCLUDED.source_voice_key,
                 source_camera_mime=EXCLUDED.source_camera_mime,
                 source_voice_mime=EXCLUDED.source_voice_mime,
                 window_start_seconds=EXCLUDED.window_start_seconds,
                 submitting_model=EXCLUDED.submitting_model,scene_assignment=EXCLUDED.scene_assignment,updated_at=now()
                """,job.id,job.roomId,job.ownerUid,job.state,job.stage,
                json.writeValueAsString(new LinkedHashMap<>(job.providerRequests)),
                job.finalVideo,job.finalVideoKey,job.error,
                job.sourceCameraKey,job.sourceVoiceKey,job.cameraMime,job.voiceMime,
                job.startSeconds,job.submittingModel,job.sceneAssignment);
        } catch (Exception e) {
            throw new IllegalStateException("NEURO_JOB_PERSIST_FAILED", e);
        }
    }

    private void checkpoint(Job job) {
        try {
            // Durable, owner-only event trail: the dashboard can reconstruct
            // elapsed time after a Railway restart, with no external logging
            // service and no paid provider requests.
            String previous=job.providerRequests.get("__diag.lastStage");
            if(!java.util.Objects.equals(previous,job.stage)){
                int count;
                try {count=Integer.parseInt(job.providerRequests.getOrDefault("__diag.count","0"));}
                catch(NumberFormatException bad){count=0;}
                if(count<90){
                    String key="__diag.event."+String.format(java.util.Locale.ROOT,"%03d",count);
                    job.providerRequests.put(key,java.time.Instant.now().toString()+
                            "\t"+job.state+"\t"+job.stage);
                    job.providerRequests.put("__diag.count",String.valueOf(count+1));
                }
                job.providerRequests.put("__diag.lastStage",job.stage);
            }
            persist(job);
        }
        catch (RuntimeException e) { LOG.error("Neuro paid task checkpoint failed room={} job={}", job.roomId, job.id, e); }
    }

    private List<Map<String,Object>> timeline(Job job) {
        List<Map<String,Object>> events=new ArrayList<>();
        for(var entry:new java.util.TreeMap<>(job.providerRequests).entrySet()){
            if(!entry.getKey().startsWith("__diag.event."))continue;
            String[] parts=entry.getValue().split("\t",3);
            if(parts.length!=3)continue;
            Map<String,Object> event=new LinkedHashMap<>();
            event.put("at",parts[0]);event.put("status",parts[1]);event.put("stage",parts[2]);
            events.add(event);
        }
        return events;
    }

    private Job loadJobById(String id) {
        if (jdbc == null) return null;
        List<Job> jobs = jdbc.query("""
            SELECT job_id,room_id,owner_uid,state,stage,provider_requests::text,
                   final_video_url,error_message,final_video_key,
                   source_camera_key,source_voice_key,source_camera_mime,source_voice_mime,
                   window_start_seconds,submitting_model,scene_assignment,kling_422_retry_count
              FROM neuro_replacement_job WHERE job_id=?
            """, (rs,n) -> {
            Job job = new Job(rs.getString(1), rs.getString(2), rs.getString(3));
            job.state=rs.getString(4); job.stage=rs.getString(5);
            try {
                JsonNode ids=json.readTree(rs.getString(6));
                ids.fields().forEachRemaining(e -> job.providerRequests.put(e.getKey(),e.getValue().asText()));
            } catch (Exception ignored) {}
            job.finalVideo=rs.getString(7); job.error=rs.getString(8); job.finalVideoKey=rs.getString(9);
            job.sourceCameraKey=rs.getString(10);job.sourceVoiceKey=rs.getString(11);
            job.cameraMime=rs.getString(12);job.voiceMime=rs.getString(13);
            job.startSeconds=rs.getDouble(14);job.submittingModel=rs.getString(15);
            job.sceneAssignment=rs.getString(16);
            job.kling422Retries=rs.getInt(17);
            return job;
        }, id);
        return jobs.isEmpty()?null:jobs.get(0);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void runConfiguredFreeVideoPreflight() {
        String id=startupPreflightJobId;
        if(id==null || !id.matches("[a-f0-9-]{36}") || jdbc==null ||
                objectStore==null || !objectStore.configured())return;
        executor.execute(()->{
            try {
                Job job=loadJobById(id);
                if(job==null) {
                    LOG.warn("Free Kling preflight: job not found");
                    return;
                }
                Map<String,Object> status=inspectKlingReference(job.ownerUid,id);
                // No keys, prompts, signed URLs, or private video bytes in log.
                LOG.info("Free Kling preflight job={} check={} sourceVideo={} seconds={} " +
                                "publicGet={} mp4Signature={} paidCalls=0",
                        id,status.get("check"),status.get("inputVideo"),
                        status.get("inputSeconds"),status.get("publicGetStatus"),
                        status.get("mp4Signature"));
            } catch(Exception exception) {
                LOG.warn("Free Kling preflight failed job={} type={}",
                        id,exception.getClass().getSimpleName());
            }
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverPendingJobs() {
        if (jdbc == null || objectStore == null || !objectStore.configured()) return;
        try {
            List<String> pending = jdbc.query("""
                SELECT job_id FROM neuro_replacement_job WHERE state IN ('queued','processing')
                ORDER BY created_at ASC LIMIT 25
                """, (rs,n) -> rs.getString(1));
            for (String id : pending) {
                Job job = loadJobById(id);
                if (job == null) continue;
                if (job.sourceCameraKey == null || job.sourceVoiceKey == null) {
                    job.state="interrupted";
                    job.stage="Прежняя версия не сохранила исходные файлы для восстановления";
                    job.error="Нет архива входных материалов. Требуется ручная проверка ID GenAPI.";
                    checkpoint(job);
                    continue;
                }
                if (gamePhotoMode(job) && WAN_VIDEO_MODEL_ID.equals(job.submittingModel)
                        && !job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID) && hasWanReceiptSlot(id)) {
                    // A deployment can interrupt the socket. Await the same receipt,
                    // then use the existing saved-ID path without calling submit.
                    byRoom.put(job.roomId,job);
                    executorFor(job).execute(()->resumeWanReceipt(job));
                    continue;
                }
                if (job.submittingModel != null
                        && !job.providerRequests.containsKey(job.submittingModel)) {
                    // The remote POST might have succeeded before the worker
                    // received its ID. NEVER charge twice due to a redeploy.
                    job.state="interrupted";
                    job.stage="Неоднозначный платный запрос "+job.submittingModel;
                    job.error="Нельзя автоматически повторять POST без сверки с GenAPI.";
                    checkpoint(job);
                    continue;
                }
                // A consented voice rescue is a DIFFERENT paid pipeline.
                // Never let the generic startup worker replay the old 42s speech
                // or reach Kling. Existing IDs remain saved for manual recovery.
                if(job.providerRequests.containsKey(VOICE_RESCUE_PHASE)) {
                    job.state="interrupted";
                    job.stage="Восстановление речи прервано перезапуском; "+
                            "проверь сохранённые платные ID";
                    job.error="NEURO_VOICE_RESCUE_INTERRUPTED_NO_AUTOMATIC_PAID_RETRY";
                    checkpoint(job);
                    continue;
                }
                // Replace any pre-startup cached snapshot with the authoritative
                // job that the recovery worker will update. Otherwise a GET
                // racing ApplicationReadyEvent can cache an orphaned object.
                byRoom.put(job.roomId, job);
                executorFor(job).execute(() -> {
                    try {
                        process(job, objectStore.get(job.sourceCameraKey), job.cameraMime,
                                objectStore.get(job.sourceVoiceKey),job.voiceMime,job.startSeconds);
                    } catch (Exception e) {
                        job.state="failed";
                        job.stage="Не удалось восстановить исходные файлы";
                        job.error="RECOVERY_INPUT_FAILED: "+e.getClass().getSimpleName();
                        checkpoint(job);
                    }
                });
            }
        } catch (Exception e) {
            LOG.error("Neuro pending-job recovery failed", e);
        }
    }

    /** Read a historical task for this owner, independent of room lifecycle. */
    private Job findOwnerJob(String ownerUid, String jobId) {
        if (jdbc == null) return null;
        List<Job> rows = jdbc.query("""
            SELECT job_id,room_id,owner_uid,state,stage,provider_requests::text,
                   final_video_url,error_message,final_video_key,scene_assignment
            FROM neuro_replacement_job WHERE job_id=? AND owner_uid=?
            """, (rs, rowNum) -> {
            Job job = new Job(rs.getString(1), rs.getString(2), rs.getString(3));
            job.state = rs.getString(4);
            job.stage = rs.getString(5);
            try {
                JsonNode ids = json.readTree(rs.getString(6));
                ids.fields().forEachRemaining(e -> job.providerRequests.put(e.getKey(),e.getValue().asText()));
            } catch (Exception ignored) {}
            job.finalVideo = rs.getString(7);
            job.error = rs.getString(8);
            job.finalVideoKey = rs.getString(9);
            job.sceneAssignment = rs.getString(10);
            return job;
        }, jobId, ownerUid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** All paid attempts, latest first, including failures and interrupted tasks. */
    /** Free readiness check before the user authorizes an expensive AI task. */
    public Map<String,Boolean> readiness() {
        return Map.of("archiveReady",objectStore != null && objectStore.configured(),
                "databaseReady",jdbc != null);
    }

    public List<Map<String,Object>> history(String ownerUid) {
        if (jdbc == null) return List.of();
        return jdbc.query("""
            SELECT job_id,room_id,owner_uid,state,stage,provider_requests::text,
                   final_video_url,error_message,final_video_key,created_at,scene_assignment,kling_422_retry_count,
                   source_camera_key,source_camera_mime
            FROM neuro_replacement_job WHERE owner_uid=? ORDER BY created_at DESC
            """, (rs, rowNum) -> {
            Job job = new Job(rs.getString(1),rs.getString(2),rs.getString(3));
            job.state = rs.getString(4); job.stage = rs.getString(5);
            try {
                JsonNode ids = json.readTree(rs.getString(6));
                ids.fields().forEachRemaining(e -> job.providerRequests.put(e.getKey(),e.getValue().asText()));
            } catch (Exception ignored) {}
            job.finalVideo = rs.getString(7);
            job.error = rs.getString(8); job.finalVideoKey = rs.getString(9);
            job.sceneAssignment = rs.getString(11);
            job.kling422Retries=rs.getInt(12);
            job.sourceCameraKey=rs.getString(13);
            job.cameraMime=rs.getString(14);
            Map<String,Object> result = snapshot(job);
            result.put("roomId",job.roomId);
            result.put("createdAt",rs.getTimestamp(10).toInstant().toString());
            result.put("archived",job.finalVideoKey != null);
            // PostgreSQL is authoritative. A cached worker snapshot can be
            // stale after another instance advances a paid task (or restores it).
            // Never hide a real failure/ready state behind cached "processing".
            return result;
        }, ownerUid);
    }

    /**
     * Read-only provider investigation. Only GET /request/get/{id}, NEVER
     * networks/{model} POST, so checking an old paid attempt is free.
     * If the final lip-sync result already exists, save its MP4 now.
     */
    public Map<String,Object> inspectProvider(String ownerUid, String jobId) {
        // Load the full checkpoint: findOwnerJob() omits S3 input references,
        // and persisting that partial row could erase previously paid inputs.
        Job job = loadJobById(jobId);
        if (job == null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "NEURO_JOB_NOT_FOUND");
        }
        Map<String,Object> results = new LinkedHashMap<>();
        for (Map.Entry<String,String> entry : new LinkedHashMap<>(job.providerRequests).entrySet()) {
            // providerRequests also holds metadata and official Kling task
            // identifiers. Only GenAPI task IDs can be queried with this key.
            if (!(VIDEO_MODEL_ID.equals(entry.getKey()) ||
                    WAN_VIDEO_MODEL_ID.equals(entry.getKey()) ||
                    "tts".equals(entry.getKey()) ||
                    "chatterbox-speech".equals(entry.getKey()) ||
                    VOICE_RESCUE_TTS.equals(entry.getKey()) ||
                    VOICE_RESCUE_CHATTERBOX.equals(entry.getKey()) ||
                    "lipsync".equals(entry.getKey()))) continue;
            try {
                String id = entry.getValue();
                JsonNode data = send(baseRequest(GENAPI.resolve("request/get/"+id)).GET().build());
                Map<String,Object> item = new LinkedHashMap<>();
                item.put("requestId", id);
                item.put("status", data.path("status").asText("unknown"));
                item.put("progress", data.path("progress").asInt(0));
                item.put("cost", data.path("cost").isNumber()?data.path("cost").asDouble():null);
                // Error envelopes may embed URLs, tokens, or user-provided
                // text. Return a redacted message, never the raw provider JSON.
                String rawReason=findProviderError(data,0);
                item.put("error",safeProviderStatusMessage(rawReason));
                results.put(entry.getKey(),item);
                // This endpoint must stay a fast, side-effect-free GET.
                // Large MP4 downloads/FFmpeg belong to the explicit async
                // no-charge /recover action, not to health/status polling.
            } catch (Exception error) {
                Map<String,Object> item = new LinkedHashMap<>();
                Object previous = results.get(entry.getKey());
                if (previous instanceof Map<?,?> previousInfo) {
                    previousInfo.forEach((k,v) -> item.put(String.valueOf(k),v));
                }
                item.put("requestId",entry.getValue());
                String failure=String.valueOf(error.getMessage());
                item.put("recoveryError",safeValidationMessage(failure));
                results.put(entry.getKey(),item);
            }
        }
        Map<String,Object> response=new LinkedHashMap<>();
        response.put("jobId",jobId);
        response.put("status",job.state);
        response.put("stage",job.stage);
        if (job.error != null) response.put("error",job.error);
        response.put("providerRequests",results);
        if (results.isEmpty()) {
            response.put("note","Нет сохранённых ID GenAPI в этом задании. Служебные записи не являются подтверждением платной генерации.");
        } else if (job.providerRequests.containsKey("lipsync") &&
                !"ready".equals(job.state)) {
            response.put("note", "Lip Sync уже оплачен. Проверка GenAPI не скачивает большие файлы и не запускает FFmpeg. Для восстановления MP4 используйте отдельную кнопку «Восстановить MP4 без оплаты».");
        } else if (!job.providerRequests.containsKey("lipsync")) {
            boolean prerequisitesSucceeded = true;
            for (String model : new String[]{videoModelFor(job), "tts", "chatterbox-speech"}) {
                Object info = results.get(model);
                if (!(info instanceof Map<?,?> stage) ||
                        !"success".equalsIgnoreCase(String.valueOf(stage.get("status")))) {
                    prerequisitesSucceeded = false;
                    break;
                }
            }
            response.put("note", prerequisitesSucceeded
                    ? videoModelFor(job)+", TTS и Chatterbox завершены. Но ID Lip Sync отсутствует: итогового MP4 пока нет. Эта проверка не запускала новую платную генерацию."
                    : "ID Lip Sync пока отсутствует. Итоговый MP4 не подтверждён; проверка выполнена без новых платных запросов.");
        }
        return response;
    }


    /**
     * Restore an ALREADY PAID lip-synced result. No model POST is issued:
     * only previously saved request IDs are read with GET. Heavy media
     * processing happens on a single background worker, not the HTTP thread.
     * A PostgreSQL conditional claim makes browser double-clicks and separate
     * Railway instances safe; incomplete or unverifiable outputs stay failed.
     */
    public synchronized Map<String,Object> recoverPaidOutput(String ownerUid, String jobId) {
        if (jdbc == null || objectStore == null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_RESULT_ARCHIVE_NOT_CONFIGURED");
        }
        if (key == null || key.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "GENAPI_API_KEY_NOT_CONFIGURED");
        }
        Job job = loadJobById(jobId);
        if (job == null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "NEURO_JOB_NOT_FOUND");
        }
        if (!("failed".equals(job.state) || "interrupted".equals(job.state)) ||
                job.finalVideoKey != null ||
                !job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                !job.providerRequests.containsKey("tts") ||
                !job.providerRequests.containsKey("chatterbox-speech") ||
                !job.providerRequests.containsKey("lipsync")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_PAID_RESULT_RECOVERY_NOT_ELIGIBLE");
        }
        int claimed = jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing', stage='Восстановление уже оплаченного MP4',
                       error_message=NULL
                 WHERE job_id=? AND owner_uid=?
                   AND state IN ('failed','interrupted')
                   AND final_video_key IS NULL
                   AND jsonb_exists(provider_requests, 'kling-video-o3')
                   AND jsonb_exists(provider_requests, 'tts')
                   AND jsonb_exists(provider_requests, 'chatterbox-speech')
                   AND jsonb_exists(provider_requests, 'lipsync')
                """, jobId, ownerUid);
        if (claimed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_PAID_RESULT_RECOVERY_ALREADY_CLAIMED");
        }
        job.state="processing";
        job.stage="Восстановление уже оплаченного MP4";
        job.error=null;
        byRoom.put(job.roomId, job);
        recoveryExecutor.execute(() -> {
            try {
                String url = completedPaidResultUrl("lipsync", job.providerRequests.get("lipsync"));
                byte[] mp4 = recoverPaidLipSyncVideo(job, url);
                String archiveKey="neuro-replacements/"+ownerUid+"/"+job.id+".mp4";
                objectStore.put(archiveKey,mp4,"video/mp4");
                job.finalVideo=url;
                job.finalVideoKey=archiveKey;
                job.stage="Готово (восстановлено без GenAPI POST)";
                job.state="ready";
                job.error=null;
                checkpoint(job);
                LOG.info("Recovered paid neuro result job={} from existing lip-sync ID without POST",job.id);
            } catch (Exception error) {
                // Railway deployment interrupts workers. Leave the durable
                // processing checkpoint for free recovery after restart.
                if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                    LOG.info("Paid MP4 recovery paused by deployment job={}",job.id);
                    return;
                }
                job.state="failed";
                job.stage="Ошибка бесплатного восстановления оплаченного MP4";
                String details = String.valueOf(error.getMessage());
                job.error = details.substring(0, Math.min(350, details.length()));
                checkpoint(job);
                LOG.warn("Paid result recovery failed job={} lipSyncId={} reason={}",
                        job.id,job.providerRequests.get("lipsync"),job.error);
            }
        });
        return snapshot(job);
    }

    /**
     * Explicitly approved continuation after a definite GenAPI HTTP 402.
     * The already-paid Kling/TTS/Chatterbox request IDs remain untouched;
     * process() uses only GET for them, then submits ONE new lip-sync POST.
     * The conditional SQL claim prevents two API calls on double-click or
     * concurrent owner sessions / application instances. No automatic retry
     * occurs for an ambiguous POST, a provider timeout or a generic failure.
     */
    public synchronized Map<String,Object> resumeAfterLimit(String ownerUid, String jobId,
                                                              boolean consented) {
        if (!consented) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "EXPLICIT_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        }
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "NEURO_REPLACEMENT_DISABLED");
        }
        if (key == null || key.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GENAPI_API_KEY_NOT_CONFIGURED");
        }
        if (jdbc == null || objectStore == null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_RESULT_ARCHIVE_NOT_CONFIGURED");
        }
        Job job = loadJobById(jobId);
        if (job == null || !job.ownerUid.equals(ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "NEURO_JOB_NOT_FOUND");
        }
        // 402 proves that the provider refused the lip-sync POST; an ambiguous
        // timeout is NEVER sufficient evidence for a safe retry.
        if (!"failed".equals(job.state) || job.error == null ||
                !job.error.startsWith("GENAPI_HTTP_402") ||
                job.providerRequests.containsKey("lipsync") ||
                !(job.submittingModel == null || "lipsync".equals(job.submittingModel)) ||
                !job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                !job.providerRequests.containsKey("tts") ||
                !job.providerRequests.containsKey("chatterbox-speech") ||
                job.sourceCameraKey == null || job.sourceVoiceKey == null ||
                job.cameraMime == null || job.voiceMime == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_NOT_ELIGIBLE_FOR_402_LIPSYNC_RESUME");
        }
        // Atomic PostgreSQL check: the old 402 error must still be there and
        // no lip-sync ID may have appeared since the owner opened the page.
        int claimed = jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing', stage='Продолжение после лимита: проверка оплаченных этапов',
                       error_message=NULL, submitting_model=NULL
                 WHERE job_id=? AND owner_uid=? AND state='failed'
                   AND error_message LIKE 'GENAPI_HTTP_402%'
                   AND NOT jsonb_exists(provider_requests, 'lipsync')
                """, jobId, ownerUid);
        if (claimed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_LIPSYNC_RESUME_ALREADY_CLAIMED");
        }
        job.state="processing";
        job.stage="Продолжение после лимита: проверка оплаченных этапов";
        job.error=null;
        job.submittingModel=null; // Clear only the definitively refused 402 POST.
        byRoom.put(job.roomId, job);
        executor.execute(() -> {
            try {
                // Read original archived media; never request a new webcam
                // sample or redo any of the three successful paid stages.
                byte[] camera = objectStore.get(job.sourceCameraKey);
                byte[] voice = objectStore.get(job.sourceVoiceKey);
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            } catch (Exception e) {
                job.state="failed";
                job.stage="Не удалось продолжить после лимита";
                job.error="NEURO_RESUME_INPUT_FAILED: " + e.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * The studio owner inspected the existing paid video and confirmed the
     * instructed gestures BEFORE giving separate consent to buy Lip Sync.
     * A DB CAS protects duplicate devices and retries. Old Kling/TTS/voice
     * provider IDs are reused (GET only) by process().
     */
    public synchronized Map<String,Object> resumeReviewedActing(String ownerUid,
                                                                  String jobId,
                                                                  boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if(!enabled || key==null || key.isBlank() || jdbc==null ||
                objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_PROVIDER_OR_ARCHIVE_NOT_READY");
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!"review".equals(job.state) ||
                !job.roomId.startsWith("hat-fac7ed") ||
                job.sceneAssignment==null || job.sourceCameraKey==null ||
                job.sourceVoiceKey==null || job.cameraMime==null || job.voiceMime==null ||
                !job.providerRequests.containsKey("tts") ||
                !job.providerRequests.containsKey("chatterbox-speech") ||
                !job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") || job.submittingModel!=null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_ACTING_REVIEW_NOT_ELIGIBLE");
        }
        Map<String,Object> quality=paidActingQuality(ownerUid,jobId);
        if(Boolean.FALSE.equals(quality.get("durationValid")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_PAID_KLING_DURATION_MISMATCH_NO_LIPSYNC_CHARGE");
        if(Boolean.TRUE.equals(quality.get("copyDetected")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_KLING_SOURCE_COPY_DETECTED_NO_LIPSYNC_CHARGE");
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',stage='Владелец подтвердил движения Kling'
             WHERE job_id=? AND owner_uid=? AND state='review'
               AND scene_assignment IS NOT NULL
               AND submitting_model IS NULL
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_ACTING_REVIEW_ALREADY_CLAIMED");
        job.state="processing";
        job.stage="Владелец подтвердил движения Kling";
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                byte[] camera=objectStore.get(job.sourceCameraKey);
                byte[] voice=objectStore.get(job.sourceVoiceKey);
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            }catch(Exception error){
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.stage="Ошибка восстановления проверенного Kling";
                job.error="NEURO_REVIEW_INPUT_FAILED: "+error.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * Resume after an unambiguous HTTP 422 validation REJECTION of the
     * unbilled Lip Sync POST. The three prior provider IDs remain immutable.
     * This is the ONLY 422 variant we unlock: an invalid sync_mode field.
     * An unknown 422 or an ambiguous timeout must NEVER resubmit.
     */
    public synchronized Map<String,Object> resumeAfterLipSyncMode422(String ownerUid,
                                                                      String jobId,
                                                                      boolean consented) {
        if (!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_NEW_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if (!enabled || key == null || key.isBlank() || jdbc == null ||
                objectStore == null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_PROVIDER_OR_ARCHIVE_NOT_READY");
        }
        Job job=loadJobById(jobId);
        if (job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        if (!"failed".equals(job.state) || job.error == null ||
                !job.error.startsWith("GENAPI_HTTP_422 sync_mode:") ||
                !"lipsync".equals(job.submittingModel) ||
                job.sceneAssignment == null || job.sceneAssignment.isBlank() ||
                !job.providerRequests.containsKey("tts") ||
                !job.providerRequests.containsKey("chatterbox-speech") ||
                !job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") ||
                job.sourceCameraKey==null || job.sourceVoiceKey==null ||
                job.cameraMime==null || job.voiceMime==null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_LIPSYNC_422_NOT_ELIGIBLE");
        }
        // No Lip Sync spending on an almost frame-for-frame copy even when
        // the owner previously accepted the 422 retry dialog.
        Map<String,Object> actingCheck=paidActingQuality(ownerUid,jobId);
        if(Boolean.FALSE.equals(actingCheck.get("durationValid")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_PAID_KLING_DURATION_MISMATCH_NO_LIPSYNC_CHARGE");
        if(Boolean.TRUE.equals(actingCheck.get("copyDetected")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_KLING_SOURCE_COPY_DETECTED_NO_LIPSYNC_CHARGE");
        // A cross-instance database compare-and-set claims the exact
        // rejected job once. No new room, no fresh paid video or voice.
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing', stage='Повтор Lip Sync с проверенным sync_mode',
                   error_message=NULL, submitting_model=NULL
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND error_message LIKE 'GENAPI_HTTP_422 sync_mode:%'
               AND submitting_model='lipsync'
               AND scene_assignment IS NOT NULL
               AND source_camera_key IS NOT NULL AND source_voice_key IS NOT NULL
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if (claimed!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_LIPSYNC_422_ALREADY_CLAIMED");
        job.state="processing";
        job.stage="Повтор Lip Sync с проверенным sync_mode";
        job.error=null;
        job.submittingModel=null; // Only documented definitive 422 refusal.
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                byte[] camera=objectStore.get(job.sourceCameraKey);
                byte[] voice=objectStore.get(job.sourceVoiceKey);
                // paidStage() resolves the three old GenAPI IDs by GET.
                // Exactly one NEW Lip Sync POST requires this fresh consent.
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            }catch(Exception error){
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.stage="Ошибка продолжения Lip Sync";
                job.error="NEURO_LIPSYNC_422_RESUME_INPUT_FAILED: "+
                        error.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }


    // SCRUM-38: ONE historical user-approved rescue. The original Kling MP4
    // was paid for on 2026-11-10; never call a new Kling POST for this job.
    private static final String VOICE_RESCUE_JOB_ID =
            "c1aec325-5dc2-4b38-b395-01d9dedc8a19";
    private static final String VOICE_RESCUE_PHASE = "__diag.voiceRescuePhase";
    private static final String VOICE_RESCUE_TTS = "tts-rescue-v1";
    private static final String VOICE_RESCUE_CHATTERBOX = "chatterbox-rescue-v1";
    private static final String VOICE_RESCUE_STYLE =
            "Read ONLY the given Russian line exactly once in a clear, rhythmic "+
            "spoken advertising rap. Keep the natural brief pause. NO stage "+
            "directions, repeated lines, introductions, singing or other words. "+
            "Speech should fit naturally within seven seconds.";

    private boolean voiceRescueOwnerJob(Job job, String ownerUid) {
        return job != null && ownerUid.equals(job.ownerUid) &&
                VOICE_RESCUE_JOB_ID.equals(job.id) &&
                GAME_MODE.equals(job.providerRequests.get("character-mode")) &&
                job.sceneAssignment != null && !job.sceneAssignment.isBlank() &&
                job.providerRequests.containsKey(VIDEO_MODEL_ID) &&
                job.providerRequests.containsKey("tts") &&
                job.providerRequests.containsKey("chatterbox-speech") &&
                job.sourceVoiceKey != null && job.voiceMime != null &&
                job.finalVideoKey == null;
    }

    /** Read-only quote and recovery readiness. NEVER triggers a paid POST. */
    public Map<String,Object> voiceRescueQuote(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        boolean correctJob=voiceRescueOwnerJob(job,ownerUid);
        String phase=job.providerRequests.getOrDefault(VOICE_RESCUE_PHASE,"");
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("jobId",jobId);
        result.put("paidKlingReused",correctJob);
        result.put("paidKlingId",correctJob?job.providerRequests.get(VIDEO_MODEL_ID):null);
        result.put("newKlingCharge",false);
        result.put("phase",phase);
        result.put("voiceCanStart",correctJob && phase.isBlank() &&
                "failed".equals(job.state) && job.error!=null &&
                job.error.startsWith("NEURO_SPEECH_TOO_FAST_OR_SILENT") &&
                !job.providerRequests.containsKey("lipsync") &&
                job.submittingModel==null);
        result.put("lipSyncCanStart",correctJob &&
                "review".equals(job.state) && "voice-review".equals(phase) &&
                !job.providerRequests.containsKey("lipsync") &&
                job.submittingModel==null);
        result.put("voiceRoublesEstimate",5);
        result.put("lipSyncRoublesEstimate",(int)Math.ceil(
                plannedSceneForJob(job)==null?27:
                plannedSceneForJob(job).durationSeconds()*200.0/60.0));
        result.put("estimateOnly",true);
        result.put("note","Kling 57716859 is already paid. Only explicitly approved "+
                "new TTS/Chatterbox and then Lip Sync may charge. "+
                "Provider prices are not hard-capped. No automatic retries.");
        return result;
    }

    /**
     * Explicit payment #1: replace the 42s speech, preserving the original
     * three paid request IDs. Never call paid Kling or Lip Sync here.
     * PostgreSQL CAS makes the same owner click idempotent across instances.
     */
    public synchronized Map<String,Object> startVoiceRescue(String ownerUid,String jobId,
                                                              boolean consented) {
        if(!consented)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "EXPLICIT_NEW_TTS_CHATTERBOX_PAYMENT_CONSENT_REQUIRED");
        if(!enabled || key==null || key.isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "GENAPI_API_KEY_NOT_CONFIGURED");
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_ARCHIVE_NOT_READY");
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!voiceRescueOwnerJob(job,ownerUid) ||
                !"failed".equals(job.state) || job.error==null ||
                !job.error.startsWith("NEURO_SPEECH_TOO_FAST_OR_SILENT") ||
                job.providerRequests.containsKey(VOICE_RESCUE_PHASE) ||
                job.providerRequests.containsKey("lipsync") ||
                job.submittingModel!=null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_VOICE_RESCUE_NOT_ELIGIBLE_OR_ALREADY_CLAIMED");
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing', stage='Восстановление: готовлю новую короткую речь',
                   error_message=NULL,
                   provider_requests=jsonb_set(provider_requests,
                     '{__diag.voiceRescuePhase}', '"voice-running"'::jsonb, true)
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND error_message LIKE 'NEURO_SPEECH_TOO_FAST_OR_SILENT%'
               AND final_video_key IS NULL AND submitting_model IS NULL
               AND jsonb_exists(provider_requests,'kling-video-o3')
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND NOT jsonb_exists(provider_requests,'lipsync')
               AND NOT jsonb_exists(provider_requests,'__diag.voiceRescuePhase')
            """,jobId,ownerUid);
        if(claimed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_VOICE_RESCUE_ALREADY_CLAIMED");
        job.state="processing";
        job.stage="Восстановление: готовлю новую короткую речь";
        job.error=null;
        job.providerRequests.put(VOICE_RESCUE_PHASE,"voice-running");
        byRoom.put(job.roomId,job);
        checkpoint(job);
        executor.execute(()->runVoiceRescue(job));
        return snapshot(job);
    }

    private void runVoiceRescue(Job job) {
        try {
            // Free safety gate: the original paid MP4 must already be playable.
            byte[] existingVideo=paidKlingPreview(job.ownerUid,job.id);
            MediaProbe media=probeMp4(existingVideo);
            NeuroScenePlan scene=plannedSceneForJob(job);
            if(!media.video || !Double.isFinite(media.seconds) ||
                    Math.abs(media.seconds-scene.durationSeconds())>0.8)
                throw new IOException("NEURO_RESCUE_PAID_VIDEO_UNUSABLE_NO_NEW_CHARGE");
            byte[] voice=objectStore.get(job.sourceVoiceKey);
            byte[] refVoice=transcodeMedia(voice,
                    job.voiceMime.contains("wav")?"wav":
                    job.voiceMime.equals("audio/mp4")?"m4a":"webm",
                    "wav",false,0);
            job.stage="Восстановление: новая короткая речь Gemini TTS";checkpoint(job);
            String tts=paidStage(job,VOICE_RESCUE_TTS,
                    ()->submitJson(TTS_MODEL_ID,Map.of(
                    "prompt",scene.spokenText(),"voice","Puck",
                    "style_instructions",VOICE_RESCUE_STYLE,
                    "language_code","Russian (Russia)",
                    "model","gemini-2.5-flash-tts","output_format","mp3")));
            job.stage="Восстановление: проверяю TTS до оплаты переноса голоса";
            checkpoint(job);
            verifyExpressiveSpeechDuration(tts,scene);
            job.stage="Восстановление: перенос твоего голоса";checkpoint(job);
            String transferred=paidStage(job,VOICE_RESCUE_CHATTERBOX,
                    ()->submitMultipart("chatterbox-speech",
                            Map.of("source_audio_url",tts),
                            "target_voice_audio_url","reference.wav","audio/wav",refVoice));
            job.stage="Восстановление: проверяю длительность и темп голоса";
            checkpoint(job);
            double tempo=verifyExpressiveSpeechDuration(transferred,scene);
            String aligned=alignSpeechToActingTimeline(job,transferred,scene,tempo);
            checkGenApiMediaDownload(aligned,"audio/wav");
            job.providerRequests.put(VOICE_RESCUE_PHASE,"voice-review");
            job.stage="Новая речь готова. Прослушай её перед оплатой Lip Sync";
            job.state="review";
            job.error=null;
            checkpoint(job);
        }catch(Exception ex){
            if(ex instanceof InterruptedException || Thread.currentThread().isInterrupted())
                return;
            job.state="failed";
            job.stage="Восстановление голоса остановлено; платные ID не повторять";
            String detail=String.valueOf(ex.getMessage());
            job.error=detail.substring(0,Math.min(350,detail.length()));
            job.providerRequests.put(VOICE_RESCUE_PHASE,"voice-failed");
            checkpoint(job);
            LOG.warn("One-time paid voice rescue failed job={} reason={}",
                    job.id,ex.getClass().getSimpleName());
        }
    }

    /** Free GET from the same S3 WAV that would be sent to Lip Sync. */
    public byte[] voiceRescuePreview(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(!voiceRescueOwnerJob(job,ownerUid) ||
                !"voice-review".equals(job.providerRequests.get(VOICE_RESCUE_PHASE)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_RESCUE_VOICE_NOT_READY");
        try {
            byte[] wav=objectStore.get("neuro-replacements/"+ownerUid+"/"+jobId+
                    "-lipsync-voice.wav");
            if(wav==null || wav.length<10000)
                throw new IOException("NEURO_RESCUE_VOICE_MISSING");
            return wav;
        }catch(Exception ex){
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_RESCUE_VOICE_NOT_READY");
        }
    }

    /**
     * Reset precisely the 2026-11-10 FREE HTTP 404 media preflight that
     * failed before ANY Lip Sync network POST. This is NOT a paid retry.
     * A PostgreSQL compare-and-swap proves the old failure is unchanged,
     * no Lip Sync task ID exists, and no provider submission is in flight.
     * The owner must explicitly consent again to the paid Lip Sync.
     */
    public synchronized Map<String,Object> resetVoiceRescueMedia404(
            String ownerUid,String jobId) {
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_ARCHIVE_NOT_READY");
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        final String preflightCode="NEURO_MEDIA_PREFLIGHT_UNREACHABLE_video_mp4_HTTP_404";
        if(!voiceRescueOwnerJob(job,ownerUid) ||
                !"failed".equals(job.state) ||
                !preflightCode.equals(job.error) ||
                !"lip-failed".equals(job.providerRequests.get(VOICE_RESCUE_PHASE)) ||
                !job.providerRequests.containsKey(VOICE_RESCUE_TTS) ||
                !job.providerRequests.containsKey(VOICE_RESCUE_CHATTERBOX) ||
                job.providerRequests.containsKey("lipsync") ||
                job.submittingModel!=null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_MEDIA_PREFLIGHT_RESET_NOT_ELIGIBLE");
        // Confirm the original paid video and prepared WAV still exist BEFORE
        // making the reset available. Both reads are private and non-billable.
        try {
            byte[] kling=paidKlingPreview(ownerUid,jobId);
            MediaProbe info=probeMp4(kling);
            NeuroScenePlan scene=plannedSceneForJob(job);
            if(!info.video || Math.abs(info.seconds-scene.durationSeconds())>0.8)
                throw new IOException("BAD_PAID_KLING");
            byte[] voice=objectStore.get("neuro-replacements/"+ownerUid+"/"+jobId+
                    "-lipsync-voice.wav");
            if(voice==null || voice.length<10000 || voice.length>MAX_VOICE_BYTES ||
                    voice[0]!='R' || voice[1]!='I' || voice[2]!='F' || voice[3]!='F')
                throw new IOException("BAD_RESCUE_VOICE");
            // FREE preflight: prove that GenAPI will be able to download
            // BOTH exact archived media with fresh temporary capability URLs.
            // This caught the original 404 before any billable Lip Sync POST.
            String prefix="neuro-replacements/"+ownerUid+"/"+jobId;
            String videoUrl=cleanGenApiInputUrl(job,prefix+"-paid-kling.mp4","mp4");
            String audioUrl=cleanGenApiInputUrl(job,prefix+"-lipsync-voice.wav","wav");
            checkGenApiMediaDownload(videoUrl,"video/mp4");
            checkGenApiMediaDownload(audioUrl,"audio/wav");
        }catch(Exception notReady){
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_RESCUE_ARCHIVED_MEDIA_NOT_READY");
        }
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='review',
                   stage='Короткий голос одобрен. Повторно подтверди только Lip Sync',
                   error_message=NULL,
                   provider_requests=jsonb_set(provider_requests,
                       '{__diag.voiceRescuePhase}', '"voice-review"'::jsonb,true)
             WHERE job_id=? AND owner_uid=?
               AND state='failed'
               AND error_message='NEURO_MEDIA_PREFLIGHT_UNREACHABLE_video_mp4_HTTP_404'
               AND final_video_key IS NULL AND submitting_model IS NULL
               AND provider_requests->>'__diag.voiceRescuePhase'='lip-failed'
               AND jsonb_exists(provider_requests,'kling-video-o3')
               AND jsonb_exists(provider_requests,'tts-rescue-v1')
               AND jsonb_exists(provider_requests,'chatterbox-rescue-v1')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if(claimed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_MEDIA_PREFLIGHT_RESET_ALREADY_CLAIMED");
        job.state="review";
        job.stage="Короткий голос одобрен. Повторно подтверди только Lip Sync";
        job.error=null;
        job.providerRequests.put(VOICE_RESCUE_PHASE,"voice-review");
        byRoom.put(job.roomId,job);
        checkpoint(job);
        return snapshot(job);
    }

    /**
     * Explicit payment #2 AFTER listening: reuse Kling from S3, submit ONLY
     * Lip Sync. Never resubmit Kling, TTS or Chatterbox in this worker.
     */
    public synchronized Map<String,Object> startLipSyncRescue(String ownerUid,String jobId,
                                                                boolean consented) {
        if(!consented)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "EXPLICIT_ONLY_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if(!enabled || key==null || key.isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "GENAPI_API_KEY_NOT_CONFIGURED");
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_ARCHIVE_NOT_READY");
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!voiceRescueOwnerJob(job,ownerUid) ||
                !"review".equals(job.state) ||
                !"voice-review".equals(job.providerRequests.get(VOICE_RESCUE_PHASE)) ||
                job.providerRequests.containsKey("lipsync") ||
                !job.providerRequests.containsKey(VOICE_RESCUE_TTS) ||
                !job.providerRequests.containsKey(VOICE_RESCUE_CHATTERBOX) ||
                job.submittingModel!=null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_RESCUE_LIPSYNC_NOT_ELIGIBLE_OR_ALREADY_CLAIMED");
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing', stage='Восстановление: только Lip Sync на оплаченном Kling',
                   error_message=NULL,
                   provider_requests=jsonb_set(provider_requests,
                     '{__diag.voiceRescuePhase}', '"lip-running"'::jsonb, true)
             WHERE job_id=? AND owner_uid=? AND state='review'
               AND final_video_key IS NULL AND submitting_model IS NULL
               AND provider_requests->>'__diag.voiceRescuePhase'='voice-review'
               AND jsonb_exists(provider_requests,'kling-video-o3')
               AND jsonb_exists(provider_requests,'tts-rescue-v1')
               AND jsonb_exists(provider_requests,'chatterbox-rescue-v1')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if(claimed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_RESCUE_LIPSYNC_ALREADY_CLAIMED");
        job.state="processing";
        job.stage="Восстановление: только Lip Sync на оплаченном Kling";
        job.error=null;
        job.providerRequests.put(VOICE_RESCUE_PHASE,"lip-running");
        byRoom.put(job.roomId,job);
        checkpoint(job);
        executor.execute(()->runLipSyncRescue(job));
        return snapshot(job);
    }

    private void runLipSyncRescue(Job job) {
        try {
            NeuroScenePlan scene=plannedSceneForJob(job);
            byte[] existingVideo=paidKlingPreview(job.ownerUid,job.id);
            MediaProbe media=probeMp4(existingVideo);
            if(!media.video || Math.abs(media.seconds-scene.durationSeconds())>0.8)
                throw new IOException("NEURO_RESCUE_OLD_KLING_INVALID_NO_NEW_CHARGE");
            String prefix="neuro-replacements/"+job.ownerUid+"/"+job.id;
            String video=cleanGenApiInputUrl(job,prefix+"-paid-kling.mp4","mp4");
            String audio=cleanGenApiInputUrl(job,prefix+"-lipsync-voice.wav","wav");
            checkGenApiMediaDownload(video,"video/mp4");
            checkGenApiMediaDownload(audio,"audio/wav");
            job.stage="Восстановление: оплачивается только Lip Sync";checkpoint(job);
            String finished=paidStage(job,"lipsync",()->submitJson("lipsync",Map.of(
                    "video_url",video,"audio_url",audio,
                    "model","lipsync-1.9.0-beta","sync_mode",LIPSYNC_SYNC_MODE)));
            byte[] result=recoverPaidLipSyncVideo(job,finished);
            verifyPlayableMp4(result,scene.durationSeconds());
            String archiveKey=prefix+".mp4";
            objectStore.put(archiveKey,result,"video/mp4");
            job.finalVideo=finished;
            job.finalVideoKey=archiveKey;
            job.state="ready";
            job.stage="Готово: восстановлено на прежнем оплаченном Kling";
            job.error=null;
            job.providerRequests.put(VOICE_RESCUE_PHASE,"ready");
            checkpoint(job);
        }catch(Exception ex){
            if(ex instanceof InterruptedException || Thread.currentThread().isInterrupted())
                return;
            job.state="failed";
            job.stage="Восстановление Lip Sync остановлено; платные ID не повторять";
            String detail=String.valueOf(ex.getMessage());
            job.error=detail.substring(0,Math.min(350,detail.length()));
            job.providerRequests.put(VOICE_RESCUE_PHASE,"lip-failed");
            checkpoint(job);
            LOG.warn("One-time lip rescue failed job={} reason={}",
                    job.id,ex.getClass().getSimpleName());
        }
    }

    /**
     * SCRUM-35: resume a *known* false-negative speech timing gate only.
     * Existing paid TTS and Chatterbox request IDs are reused via GET.
     * Kling and Lip Sync are NEW billable stages and require separate consent.
     * A database CAS is mandatory: double-clicks and multiple Railway workers
     * can never each launch another paid Kling POST.
     */
    public synchronized Map<String,Object> resumeAfterSpeechGate(String ownerUid, String jobId,
                                                                   boolean consented) {
        if (!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_KLING_AND_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if (!enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "NEURO_REPLACEMENT_DISABLED");
        if (key == null || key.isBlank()) throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "GENAPI_API_KEY_NOT_CONFIGURED");
        if (jdbc == null || objectStore == null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_RESULT_ARCHIVE_NOT_CONFIGURED");
        }
        Job job = loadJobById(jobId);
        if (job == null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "NEURO_JOB_NOT_FOUND");
        }
        if (!"failed".equals(job.state) || job.error == null ||
                !job.error.startsWith("NEURO_SPEECH_TOO_FAST_OR_SILENT") ||
                job.sceneAssignment == null || job.sceneAssignment.isBlank() ||
                job.providerRequests.get("tts") == null ||
                job.providerRequests.get("chatterbox-speech") == null ||
                job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") ||
                job.submittingModel != null ||
                job.sourceCameraKey == null || job.sourceVoiceKey == null ||
                job.cameraMime == null || job.voiceMime == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_SPEECH_GATE_RESUME_NOT_ELIGIBLE");
        }
        // Preserve existing paid provider IDs and raw camera/voice. Claim
        // atomically before queuing anything; a failed claim is never retried.
        int claimed = jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing', stage='Продолжение с оплаченного голоса — проверка',
                   error_message=NULL
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND error_message LIKE 'NEURO_SPEECH_TOO_FAST_OR_SILENT%'
               AND scene_assignment IS NOT NULL
               AND submitting_model IS NULL
               AND jsonb_exists(provider_requests, 'tts')
               AND jsonb_exists(provider_requests, 'chatterbox-speech')
               AND NOT jsonb_exists(provider_requests, 'kling-video-o3')
               AND NOT jsonb_exists(provider_requests, 'lipsync')
            """,jobId,ownerUid);
        if (claimed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_SPEECH_GATE_RESUME_ALREADY_CLAIMED");
        job.state="processing";
        job.stage="Продолжение с оплаченного голоса — проверка";
        job.error=null;
        byRoom.put(job.roomId,job);
        executor.execute(() -> {
            try {
                byte[] camera = objectStore.get(job.sourceCameraKey);
                byte[] voice = objectStore.get(job.sourceVoiceKey);
                // paidStage() finds the two saved provider IDs, so it performs
                // GET only for them; video/lipsync happen only after consent.
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            } catch (Exception error) {
                if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) return;
                job.state="failed";
                job.stage="Ошибка восстановления оплаченного голоса";
                job.error="NEURO_SPEECH_RESUME_INPUT_FAILED: "+error.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * A definitely rejected HTTP 422 did not return any provider request ID.
     * Allows ONE separately authorized retry with the documented HTTPS video
     * reference JSON shape. The already-paid TTS/Chatterbox IDs are retained.
     * Fail closed on any timeout, unknown error, or a recorded Kling ID.
     */
    public synchronized Map<String,Object> resumeAfterKlingValidation(String ownerUid, String jobId,
                                                                        boolean consented) {
        if (!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_KLING_PAYMENT_CONSENT_REQUIRED");
        if (!enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"NEURO_REPLACEMENT_DISABLED");
        if (key==null || key.isBlank()) throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,"GENAPI_API_KEY_NOT_CONFIGURED");
        if (jdbc==null || objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_RESULT_ARCHIVE_NOT_CONFIGURED");
        }
        Job job=loadJobById(jobId);
        if (job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        if (job.kling422Retries>=1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_KLING_422_RETRY_LIMIT_REACHED");
        if (!"failed".equals(job.state) || job.error==null ||
                !job.error.startsWith("GENAPI_HTTP_422") ||
                !VIDEO_MODEL_ID.equals(job.submittingModel) ||
                job.sceneAssignment==null || job.sceneAssignment.isBlank() ||
                job.providerRequests.get("tts")==null ||
                job.providerRequests.get("chatterbox-speech")==null ||
                job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") ||
                job.sourceCameraKey==null || job.sourceVoiceKey==null ||
                job.cameraMime==null || job.voiceMime==null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_KLING_422_RESUME_NOT_ELIGIBLE");
        }
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',stage='Повтор проверки отклонённого Kling JSON',
                   error_message=NULL,submitting_model=NULL,
                   kling_422_retry_count=kling_422_retry_count+1
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND kling_422_retry_count<1
               AND error_message LIKE 'GENAPI_HTTP_422%'
               AND submitting_model='kling-video-o3'
               AND scene_assignment IS NOT NULL
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND NOT jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if (claimed!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_KLING_422_RESUME_ALREADY_CLAIMED");
        job.kling422Retries++;
        job.state="processing";
        job.stage="Повтор проверки отклонённого Kling JSON";
        job.error=null;
        job.submittingModel=null;
        byRoom.put(job.roomId,job);
        executor.execute(() -> {
            try {
                byte[] camera=objectStore.get(job.sourceCameraKey);
                byte[] voice=objectStore.get(job.sourceVoiceKey);
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            } catch(Exception error) {
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.stage="Ошибка восстановления после HTTP 422";
                job.error="NEURO_KLING_422_RESUME_INPUT_FAILED: "+error.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * Controlled, owner-confirmed FINAL test of the fixed Kling O3 model
     * shape for the 31-Oct job. Earlier rejections used the wrong model
     * before any Kling request ID. The new request is explicitly billable.
     * This path cannot reopen generic jobs or loop on future HTTP 422.
     */
    public synchronized Map<String,Object> resumeVerifiedKlingFinal(String ownerUid,String jobId,
                                                                     boolean consented) {
        if(!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_FINAL_VIDEO_AND_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if(!enabled || key==null || key.isBlank() || jdbc==null ||
                objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_PROVIDER_OR_ARCHIVE_NOT_READY");
        }
        // Specific historical order only; other failed orders remain locked.
        if(!"f3c3190a-8f68-4a38-95df-26dc3fe17f0e".equals(jobId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_FINAL_RETRY_NOT_ELIGIBLE");
        }
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(job.kling422Retries!=2 || !"failed".equals(job.state) ||
                job.error==null || !job.error.startsWith("GENAPI_HTTP_422") ||
                !VIDEO_MODEL_ID.equals(job.submittingModel) ||
                job.providerRequests.get("tts")==null ||
                job.providerRequests.get("chatterbox-speech")==null ||
                job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") ||
                job.sceneAssignment==null || job.sourceCameraKey==null ||
                job.sourceVoiceKey==null || job.cameraMime==null || job.voiceMime==null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_FINAL_RETRY_ALREADY_USED_OR_NOT_ELIGIBLE");
        }
        // The no-charge network test MUST succeed on the same source first.
        Map<String,Object> preflight=inspectKlingReference(ownerUid,jobId);
        if(!"REFERENCE_READY_PROVIDER_SCHEMA_NOT_PROVEN".equals(preflight.get("check"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_FINAL_VIDEO_PREFLIGHT_FAILED");
        }
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',stage='Последняя разрешённая попытка Kling O3 Pro',
                   error_message=NULL,submitting_model=NULL,
                   kling_422_retry_count=kling_422_retry_count+1
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND kling_422_retry_count=2
               AND error_message LIKE 'GENAPI_HTTP_422%'
               AND submitting_model='kling-video-o3'
               AND scene_assignment IS NOT NULL
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND NOT jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_FINAL_RETRY_ALREADY_CLAIMED");
        job.kling422Retries=3;
        job.state="processing";
        job.stage="Последняя разрешённая попытка Kling O3 Pro";
        job.error=null;
        job.submittingModel=null;
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                byte[] camera=objectStore.get(job.sourceCameraKey);
                byte[] voice=objectStore.get(job.sourceVoiceKey);
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            }catch(Exception exception){
                if(exception instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.stage="Последняя попытка: ошибка загрузки исходников";
                job.error="NEURO_FINAL_RETRY_INPUT_FAILED: "+exception.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * SCRUM-36: a single user-approved test after the previous three
     * historical attempts have failed without a Kling ID.
     * The request uses the MINIMAL documented five-field payload. Reuses
     * both paid audio IDs and archived webcam. Requires fresh consent.
     * Atomic PostgreSQL CAS guarantees at-most-once execution. NEVER
     * retries automatically on 422/timeouts and never edits legacy jobs.
     */
    public synchronized Map<String,Object> resumeMinimalKlingOnce(String ownerUid,String jobId,
                                                                     boolean consented) {
        if(!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_MINIMAL_KLING_AND_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        if(!enabled || key==null || key.isBlank() || jdbc==null ||
                objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_PROVIDER_OR_ARCHIVE_NOT_READY");
        }
        // Specific historical order only; other failed orders remain locked.
        if(!"f3c3190a-8f68-4a38-95df-26dc3fe17f0e".equals(jobId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_MINIMAL_KLING_ATTEMPT_NOT_ELIGIBLE");
        }
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(job.kling422Retries!=3 || !"failed".equals(job.state) ||
                job.error==null || !job.error.startsWith("GENAPI_HTTP_422") ||
                !VIDEO_MODEL_ID.equals(job.submittingModel) ||
                job.providerRequests.get("tts")==null ||
                job.providerRequests.get("chatterbox-speech")==null ||
                job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                job.providerRequests.containsKey("lipsync") ||
                job.sceneAssignment==null || job.sourceCameraKey==null ||
                job.sourceVoiceKey==null || job.cameraMime==null || job.voiceMime==null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_MINIMAL_KLING_ATTEMPT_NOT_ELIGIBLE");
        }
        // The no-charge network test MUST succeed on the same source first.
        Map<String,Object> preflight=inspectKlingReference(ownerUid,jobId);
        if(!"REFERENCE_READY_PROVIDER_SCHEMA_NOT_PROVEN".equals(preflight.get("check"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_MINIMAL_KLING_VIDEO_PREFLIGHT_FAILED");
        }
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',stage='Единичная попытка Kling с минимальным JSON',
                   error_message=NULL,submitting_model=NULL,
                   kling_422_retry_count=kling_422_retry_count+1
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND kling_422_retry_count=3
               AND error_message LIKE 'GENAPI_HTTP_422%'
               AND submitting_model='kling-video-o3'
               AND scene_assignment IS NOT NULL
               AND jsonb_exists(provider_requests,'tts')
               AND jsonb_exists(provider_requests,'chatterbox-speech')
               AND NOT jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
            """,jobId,ownerUid);
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_MINIMAL_KLING_ATTEMPT_ALREADY_CLAIMED");
        job.kling422Retries=4;
        job.state="processing";
        job.stage="Единичная попытка Kling с минимальным JSON";
        job.error=null;
        job.submittingModel=null;
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                byte[] camera=objectStore.get(job.sourceCameraKey);
                byte[] voice=objectStore.get(job.sourceVoiceKey);
                process(job,camera,job.cameraMime,voice,job.voiceMime,job.startSeconds);
            }catch(Exception exception){
                if(exception instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.stage="Последняя попытка: ошибка загрузки исходников";
                job.error="NEURO_FINAL_RETRY_INPUT_FAILED: "+exception.getClass().getSimpleName();
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * Owner-only FREE preflight for a failed paid scene.
     * This method makes ZERO calls to /networks/*: it only tests that the
     * archived webcam reference is decodable and reachable over signed HTTPS.
     * Never returns a private video, owner ID, or signed S3 URL to the browser.
     */
    public Map<String,Object> inspectKlingReference(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("jobId",jobId);
        result.put("paidCalls",0);
        result.put("generationStarted",false);
        result.put("safeToRetry",false);
        if(job.sceneAssignment==null || job.sourceCameraKey==null ||
                objectStore==null || !objectStore.configured()) {
            result.put("check","MISSING_ARCHIVED_REFERENCE");
            return result;
        }
        try {
            byte[] camera=objectStore.get(job.sourceCameraKey);
            byte[] mp4=transcodeMedia(camera,
                    "video/mp4".equals(job.cameraMime)?"mp4":"webm","mp4",true,job.startSeconds);
            MediaProbe probe=probeMp4(mp4);
            result.put("inputVideo",probe.video);
            result.put("inputSeconds",Math.round(probe.seconds*10.0)/10.0);
            result.put("inputBytes",mp4.length);
            if(!probe.video || probe.seconds<8.0 || probe.seconds>10.7) {
                result.put("check","INVALID_REFERENCE_VIDEO");
                return result;
            }
            String signedUrl=publishSceneCameraReference(job,mp4);
            HttpRequest request=HttpRequest.newBuilder(URI.create(signedUrl))
                    .timeout(Duration.ofSeconds(20)).header("Range","bytes=0-31").GET().build();
            HttpResponse<java.io.InputStream> response=http.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            byte[] header;
            try(java.io.InputStream input=response.body()){
                header=input.readNBytes(16);
            }
            boolean publicAccess=(response.statusCode()==200 || response.statusCode()==206);
            boolean mp4Signature=header.length>=8 &&
                    header[4]=='f' && header[5]=='t' && header[6]=='y' && header[7]=='p';
            result.put("signedUrlReachable",publicAccess);
            result.put("publicGetStatus",response.statusCode());
            result.put("mp4Signature",mp4Signature);
            result.put("model",VIDEO_INPUT_REFERENCE_MODE);
            result.put("durationSeconds",plannedSceneForJob(job).durationSeconds());
            result.put("check",publicAccess && mp4Signature
                    ? "REFERENCE_READY_PROVIDER_SCHEMA_NOT_PROVEN"
                    : "SIGNED_REFERENCE_REJECTED");
        } catch(Exception error) {
            result.put("check","REFERENCE_PREFLIGHT_FAILED");
            result.put("technicalReason",error.getClass().getSimpleName());
        }
        // Even a green S3 check cannot prove the GenAPI generation request is
        // valid. Never release the payment guard from this endpoint.
        return result;
    }

    public byte[] archivedVideo(String ownerUid, String jobId) {
        Job job = findOwnerJob(ownerUid,jobId);
        if (job == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if (!"ready".equals(job.state))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_REPLACEMENT_NOT_READY");
        try {
            if (job.finalVideoKey != null && objectStore != null && objectStore.configured())
                return objectStore.get(job.finalVideoKey);
            if (job.finalVideo != null) return download(job.finalVideo, MAX_RESULT_BYTES);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"NEURO_VIDEO_DOWNLOAD_FAILED",e);
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_VIDEO_UNAVAILABLE");
    }

    private Job existingRoomJob(String roomId) {
        Job current = byRoom.get(roomId);
        if (current != null || jdbc == null) return current;
        List<String> ids = jdbc.query("""
            SELECT job_id FROM neuro_replacement_job
            WHERE room_id=? ORDER BY created_at DESC LIMIT 1
            """, (rs,n) -> rs.getString(1), roomId);
        if (ids.isEmpty()) return null;
        // Load the full checkpoint, including S3 keys and the in-flight paid
        // submission marker. A partial row must never enter the cache.
        Job restored = loadJobById(ids.get(0));
        if (restored == null) return null;
        Job raced = byRoom.putIfAbsent(roomId, restored);
        return raced == null ? restored : raced;
    }


    @Value("${neuro-replacement.pilot.enabled:false}")
    private boolean enabled;

    // Optional one-off read-only owner diagnostic at startup; no GenAPI POST.
    @Value("${NEURO_PREFLIGHT_JOB_ID:}")
    private String startupPreflightJobId;

    @Value("${GENAPI_API_KEY:}")
    private String key;

    // Rollback only for NEW jobs: NEURO_NEW_VIDEO_MODEL=kling-video-o3.
    @Value("${NEURO_NEW_VIDEO_MODEL:wan-3}")
    private String newVideoModel = WAN_VIDEO_MODEL_ID;

    private String newVideoModelId() {
        if(WAN_VIDEO_MODEL_ID.equals(newVideoModel))return WAN_VIDEO_MODEL_ID;
        if(VIDEO_MODEL_ID.equals(newVideoModel))return VIDEO_MODEL_ID;
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "NEURO_NEW_VIDEO_PROVIDER_INVALID_NO_CHARGE");
    }

    private static String videoModelFor(Job job) {
        String model=job.providerRequests.get(JOB_VIDEO_MODEL_KEY);
        if(model==null || VIDEO_MODEL_ID.equals(model))return VIDEO_MODEL_ID;
        if(WAN_VIDEO_MODEL_ID.equals(model))return WAN_VIDEO_MODEL_ID;
        throw new IllegalStateException("NEURO_UNKNOWN_PERSISTED_VIDEO_PROVIDER_NO_CHARGE");
    }

    // Video-character creation and Omni video MUST use the SAME official Kling
    // account. A GenAPI-only key cannot create a cross-provider element_id.
    @Value("${KLING_API_KEY:}")
    private String klingApiKey;
    private static final URI KLING_API = URI.create("https://api-singapore.klingai.com");
    private static final String CHARACTER_MODE = "kling-video-character-v3";
    private static final String GENAPI_REFERENCE_MODE = "genapi-o3-video-identity-reference";
    private static final String GENAPI_VISUAL_REFERENCE_MODEL = "reference-to-video";
    private static final String UPLOAD_MODE = "genapi-upload-video-10";
    // Game owner/bot route must use the same proven Kling O3 reference-to-video
    // pipeline as the successful 09-Nov upload, never legacy video editing.
    private static final String GAME_MODE = "genapi-game-o3-reference-10";
    private static final String UPLOAD_ASSIGNMENT =
            "Повернуться к веб-камере и смотреть прямо в камеру. "+
            "Выразительно сказать «А вы всё ещё кипятите?». "+
            "Сделать короткую паузу. Затем сказать «Тогда мы идём к вам!». "+
            "Показать большой палец, погрозить кулаком, помахать на прощание, "+
            "встать со стула и уйти из кадра.";
    private static boolean isCharacterWorkflow(Job job) {
        String mode=job.providerRequests.get("character-mode");
        return CHARACTER_MODE.equals(mode) || GENAPI_REFERENCE_MODE.equals(mode);
    }

    private static NeuroScenePlan plannedSceneForJob(Job job) {
        if(gamePhotoMode(job)){
            NeuroGamePreset preset=NeuroGamePreset.of(job.sceneAssignment);
            String custom=job.providerRequests.get("__diag.gameCustomScenario");
            if(preset==NeuroGamePreset.CUSTOM&&!"2".equals(job.providerRequests.get("__diag.gameSceneVersion")))
                return NeuroGameCustomScene.planHistorical(custom);
            return preset.scene(custom);
        }
        if(songMode(job)||songNativeMode(job)||photoNativeMode(job))return songScene();
        if(job.sceneAssignment==null || job.sceneAssignment.isBlank())return null;
        if(isCharacterWorkflow(job))
            return NeuroScenePlan.planForCharacter(job.sceneAssignment);
        int maxSeconds=10;
        if(GAME_MODE.equals(job.providerRequests.get("character-mode"))) {
            try {
                maxSeconds=Integer.parseInt(job.providerRequests.getOrDefault(
                        "__diag.maxDurationSeconds","10"));
            }catch(NumberFormatException ignored){maxSeconds=10;}
        }
        return NeuroScenePlan.planWithinSeconds(job.sceneAssignment,maxSeconds);
    }

    /**
     * SCRUM-60. Exact owner-requested keyboard demonstration. The reference
     * never contains a keyboard: Wan generates one foreground prop from BELOW
     * the camera, holds it with both hands ON the head throughout the Russian
     * advertising rap, then lowers it out of view to the invisible desk.
     */
    private static final String KEYBOARD_RAP_REQUEST =
            "Пусть игрок возьмет клавиатуру в руки и поставит себе на голову и будет держать ее руками на голове, " +
            "повернется лицом в камеру и скажет выразительно четко как рекламу - мы на яхте провисели две недели " +
            "(пауза) и все это время ты жуешь коктейли. пусть эту рекламу он говорит как рэп читает, " +
            "потом положит клавиатуру обратно в невидимую зону на стол.";
    private static final String KEYBOARD_RAP_SPOKEN =
            "мы на яхте провисели две недели ... и все это время ты жуешь коктейли";
    private static final String KEYBOARD_RAP_ASSIGNMENT =
            "Клавиатуры НЕТ в исходной записи. Игрок берет одну новую клавиатуру из невидимой зоны " +
            "СНИЗУ кадра, ОБЕИМИ РУКАМИ ставит ее НА ГОЛОВУ и держит обеими руками. " +
            "Поворачивается лицом в камеру и выразительно, четко читает рекламный РЭП: «" +
            KEYBOARD_RAP_SPOKEN + "». После слов две недели делает паузу, без пения. " +
            "После речи ПОЛОЖИТ ТУ ЖЕ клавиатуру СНИЗУ за кадр на невидимый стол; " +
            "предмет полностью виден, не исчезает и не подменяется.";

    private static final String SONG_ROOM_PREFIX="hat-fac7edsongfive";
    private static final String SONG_FIRST="я могууууу почесать яйцо, пока течет мой любимый кетчуп";
    private static final String SONG_SPOKEN=SONG_FIRST+" ... мяу";
    private static final String SONG_ASSIGNMENT="Человек смотрит в камеру и поёт «"+SONG_FIRST+
            "». Затем грозит кулаком в камеру и говорит «мяу».";
    private static boolean songMode(Job job) {
        return job!=null && job.roomId!=null && job.roomId.startsWith(SONG_ROOM_PREFIX) && SONG_ASSIGNMENT.equals(job.sceneAssignment);
    }
    private static String songRoom(String testId) {
        if(testId==null||!testId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_SONG_TEST_ID_INVALID");
        return SONG_ROOM_PREFIX+testId.replace("-","");
    }
    private static NeuroScenePlan songScene() {
        return new NeuroScenePlan(SONG_ASSIGNMENT,SONG_SPOKEN,10,.35,
                "BACKGROUND LOCK: one actor sings the first line, then raises one fist towards the camera and says meow.",
                "Perform ONLY the provided Russian words once. Sing the first line a cappella in a playful melodic voice, "+
                "stretch the vowel in могууууу. Finish the sung line, take a short pause, then say мяу as a spoken playful word, "+
                "not sung. Complete everything within nine seconds, no backing music, no extra words or directions.");
    }
    public Map<String,Object> songConfig() {
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_SONG_WAN_REQUIRED_NO_CHARGE");
        Map<String,Object> q=new LinkedHashMap<>();
        q.put("pipeline","wan5-voice-lipsync-local-clean-v2");
        q.put("requestedAssignment",SONG_ASSIGNMENT);q.put("spokenText",SONG_SPOKEN);
        q.put("durationSeconds",10);q.put("sourceRecordingSeconds",10);
        q.put("wanReferenceSeconds",5);q.put("videoModel",WAN_VIDEO_MODEL_ID);
        q.put("lipSyncEnabled",true);q.put("resolution","720p");
        q.put("priceWanRoubles",375);q.put("priceLipSyncEstimateRoubles",34);
        q.put("priceVoiceEstimateRoubles",2);q.put("priceTotalEstimateRoubles",411);
        q.put("priceIsEstimate",true);q.put("readiness",readiness());
        q.put("providerReady",enabled&&key!=null&&!key.isBlank());return q;
    }
    public Map<String,Object> songByTest(String ownerUid,String testId) {
        Job job=existingRoomJob(songRoom(testId));
        if(!songMode(job)||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_SONG_JOB_NOT_FOUND");
        return snapshot(job);
    }
    public Map<String,Object> startSong(String ownerUid,String testId,boolean consented,MultipartFile video,MultipartFile voice) {
        String room=songRoom(testId);
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_SONG_EXPLICIT_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_SONG_WAN_REQUIRED_NO_CHARGE");
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty()||
                video.getSize()>MAX_VIDEO_BYTES||voice.getSize()>MAX_VOICE_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_SONG_RECORDING_REQUIRED_NO_CHARGE");
        try {
            MediaProbe camera=probeMp4(video.getBytes()),mic=probeMp4(voice.getBytes());
            if(!camera.video||!camera.audio||!mic.audio||
               (camera.seconds>0&&(camera.seconds<9.2||camera.seconds>12))||
               (mic.seconds>0&&(mic.seconds<9.2||mic.seconds>12)))
                throw new IOException("recording length");
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_SONG_RECORD_TEN_SECONDS_NO_CHARGE");
        }
        return start(room,ownerUid,true,video,voice,0,SONG_ASSIGNMENT,10);
    }
    public byte[] songOriginalActing(String ownerUid,String id) {
        Job job=loadJobById(id);
        if(!songMode(job)||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_SONG_JOB_NOT_FOUND");
        try{return objectStore.get("neuro-replacements/"+ownerUid+"/"+id+"-paid-kling.mp4");}
        catch(Exception e){throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_SONG_ACTING_NOT_READY");}
    }

    // SCRUM-65: independent fresh test. Its finished clip is ALWAYS matted
    // on the Immers RTX 4090. Neither Lip Sync nor browser WebGPU is used.
    private static final String KEYBOARD_GPU_ROOM_PREFIX="hat-fac7edkeyboardgpu";
    private static boolean keyboardGpuMode(Job job) {
        return job.roomId.startsWith(KEYBOARD_GPU_ROOM_PREFIX)
                && KEYBOARD_RAP_ASSIGNMENT.equals(job.sceneAssignment);
    }
    private static String keyboardGpuRoom(String testId) {
        if(testId==null || !testId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GPU_KEYBOARD_TEST_ID_INVALID");
        return KEYBOARD_GPU_ROOM_PREFIX+testId.replace("-","");
    }

    // SCRUM-74: separate owner-only experiment. Never shares the server GPU queue.
    private static final String KEYBOARD_NATIVE_ROOM_PREFIX="hat-fac7edkeyboardnative";
    private static boolean keyboardNativeMode(Job job) {
        return job!=null && job.roomId.startsWith(KEYBOARD_NATIVE_ROOM_PREFIX)
                && KEYBOARD_RAP_ASSIGNMENT.equals(job.sceneAssignment);
    }
    private static final String SONG_NATIVE_ROOM_PREFIX="hat-fac7edsongnative";
    private static boolean songNativeMode(Job job) {
        return job!=null && job.roomId.startsWith(SONG_NATIVE_ROOM_PREFIX)
                && SONG_ASSIGNMENT.equals(job.sceneAssignment);
    }
    private static boolean nativeMode(Job job) {
        return keyboardNativeMode(job)||songNativeMode(job)||photoNativeMode(job);
    }
    private static String songNativeRoom(String testId) {
        return SONG_NATIVE_ROOM_PREFIX+songRoom(testId).substring(SONG_ROOM_PREFIX.length());
    }
    private static String keyboardNativeRoom(String testId) {
        // Reuse the UUID validation, not the RTX4090 room namespace.
        return KEYBOARD_NATIVE_ROOM_PREFIX+keyboardGpuRoom(testId)
                .substring(KEYBOARD_GPU_ROOM_PREFIX.length());
    }
    public Map<String,Object> keyboardNativeConfig() {
        Map<String,Object> quote=new LinkedHashMap<>(keyboardRapConfig());
        quote.put("pipeline","wan3-tts-chatterbox-native-audio-browser-webgpu");
        quote.put("lipSyncEnabled",false);
        quote.put("nativeAudioReference",true);
        quote.put("mattingBackend","browser WebGPU");
        int videoRoubles=keyboardRapScene().durationSeconds()*25;
        quote.put("priceWanRoubles",videoRoubles);
        quote.put("priceEstimateRoubles",videoRoubles);
        quote.put("priceVoiceEstimateRoubles",1);
        quote.put("priceTotalEstimateRoubles",videoRoubles+1);
        quote.put("sourceRecordingSeconds",10);
        quote.put("wanReferenceSeconds",9.75);
        quote.put("priceExplanation","Estimate only: 720p output 25 RUB/s; actual audio-reference billing unverified");
        return quote;
    }
    public Map<String,Object> keyboardNativeByTest(String ownerUid,String testId) {
        Job saved=existingRoomJob(keyboardNativeRoom(testId));
        if(saved==null || !ownerUid.equals(saved.ownerUid) || !keyboardNativeMode(saved))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_NATIVE_JOB_NOT_FOUND");
        return snapshot(saved);
    }

    public Map<String,Object> startKeyboardNative(String ownerUid,String testId,
            boolean consented,MultipartFile video,MultipartFile voice) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "NEURO_NATIVE_KEYBOARD_EXPLICIT_PAYMENT_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_NATIVE_KEYBOARD_WAN_NOT_SELECTED_NO_CHARGE");
        keyboardRapScene();
        // The new route accepts exactly one fresh ~10-second camera/voice
        // recording, not the legacy 23/25-second video sample.
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_NATIVE_TEN_SECOND_REFERENCE_REQUIRED_NO_CHARGE");
        try {
            MediaProbe source=probeMp4(video.getBytes());
            MediaProbe mic=probeMp4(voice.getBytes());
            if(!source.video||!source.audio||!mic.audio||
                    (source.seconds>0 && (source.seconds<9.2 || source.seconds>12.0))||
                    (mic.seconds>0 && (mic.seconds<9.2 || mic.seconds>12.0)))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "NEURO_NATIVE_REFERENCE_MUST_BE_ABOUT_10_SECONDS_NO_CHARGE");
        }catch(ResponseStatusException bad){throw bad;}
        catch(Exception invalid){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_NATIVE_CAMERA_OR_MIC_INVALID_NO_CHARGE");
        }
        return start(keyboardNativeRoom(testId),ownerUid,true,video,voice,0,
                KEYBOARD_RAP_ASSIGNMENT,10);
    }

    public Map<String,Object> songNativeConfig() {
        Map<String,Object> quote=new LinkedHashMap<>(keyboardNativeConfig());
        quote.put("requestedAssignment",SONG_ASSIGNMENT);
        quote.put("processedAssignment",SONG_ASSIGNMENT);
        quote.put("spokenText",SONG_SPOKEN);
        quote.put("scenario","song");
        quote.put("promptAdaptation","Fixed song, then fist gesture and spoken meow.");
        quote.put("priceVoiceEstimateRoubles",2);
        quote.put("priceTotalEstimateRoubles",252);
        return quote;
    }
    public Map<String,Object> songNativeByTest(String ownerUid,String testId) {
        Job job=existingRoomJob(songNativeRoom(testId));
        if(!songNativeMode(job)||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_NATIVE_SONG_JOB_NOT_FOUND");
        return snapshot(job);
    }
    public Map<String,Object> startSongNative(String ownerUid,String testId,boolean consented,
            MultipartFile video,MultipartFile voice) {
        String room=songNativeRoom(testId);
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_SONG_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_NATIVE_SONG_WAN_REQUIRED");
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty()||
                video.getSize()>MAX_VIDEO_BYTES||voice.getSize()>MAX_VOICE_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_SONG_RECORDING_REQUIRED");
        try {
            MediaProbe camera=probeMp4(video.getBytes()),mic=probeMp4(voice.getBytes());
            if(!camera.video||!camera.audio||!mic.audio||
                (camera.seconds>0&&(camera.seconds<9.2||camera.seconds>12))||
                (mic.seconds>0&&(mic.seconds<9.2||mic.seconds>12)))
                throw new IOException("recording length");
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_SONG_RECORD_TEN_SECONDS_NO_CHARGE");
        }
        return start(room,ownerUid,true,video,voice,0,SONG_ASSIGNMENT,10);
    }

    private static final String PHOTO_NATIVE_ROOM_PREFIX="hat-fac7edphotonative";
    private static final String GAME_PHOTO_PREFIX="hat-fac7edgamephoto";
    private static boolean gamePhotoMode(Job job) {
        return job!=null && job.roomId.startsWith(GAME_PHOTO_PREFIX);
    }

    private static boolean photoNativeMode(Job job) {
        return gamePhotoMode(job) || (job!=null && job.roomId.startsWith(PHOTO_NATIVE_ROOM_PREFIX)
                && SONG_ASSIGNMENT.equals(job.sceneAssignment));
    }
    public boolean gamePhotoReady() {
        return enabled && key!=null && !key.isBlank() && jdbc!=null && objectStore!=null
                && objectStore.configured() && WAN_VIDEO_MODEL_ID.equals(newVideoModelId());
    }
    public synchronized Map<String,Object> startGamePhotoNative(String ownerUid,String orderId,String preset,String scenario,
                                                                byte[] camera,String mime) {
        NeuroGamePreset.of(preset).scene(scenario);
        String roomId=GAME_PHOTO_PREFIX+songRoom(orderId).substring(SONG_ROOM_PREFIX.length());
        return startPhotoNativeBytes(ownerUid,roomId,true,camera,mime,preset,orderId,scenario,null);
    }
    // Short, size-bounded hot set. Authorization and the durable job state
    // are checked on every request, including cache hits.
    private final Map<String,byte[]> recentClips=new LinkedHashMap<>(8,0.75f,true);
    private int clipBytes;
    private void rememberClip(String key,byte[] bytes){
        if(bytes==null||bytes.length==0||bytes.length>12*1024*1024)return;
        synchronized(recentClips){
            byte[] old=recentClips.put(key,bytes);
            clipBytes+=bytes.length-(old==null?0:old.length);
            while(clipBytes>32*1024*1024||recentClips.size()>8)
                clipBytes-=recentClips.remove(recentClips.keySet().iterator().next()).length;
        }
    }
    public byte[] gamePhotoVideo(String ownerUid,String orderId) {
        String roomId=GAME_PHOTO_PREFIX+songRoom(orderId).substring(SONG_ROOM_PREFIX.length());
        return video(roomId,ownerUid,orderId);
    }
    private static String photoNativeRoom(String testId) {
        return PHOTO_NATIVE_ROOM_PREFIX+songRoom(testId).substring(SONG_ROOM_PREFIX.length());
    }
    public Map<String,Object> photoNativeConfig() {
        Map<String,Object> q=new LinkedHashMap<>(songNativeConfig());
        q.put("scenario","photo");
        q.put("referenceType","images");
        q.put("imageReferenceCount",3);
        q.put("wanReferenceSeconds",0);
        q.put("minimumSourceSeconds",10);
        q.put("maximumSourceSeconds",30);
        q.put("maximumSourceBytes",MAX_VIDEO_BYTES);
        q.put("priceWanRoubles",250);
        q.put("priceEstimateRoubles",250);
        q.put("priceVoiceEstimateRoubles",5);
        q.put("priceTotalEstimateRoubles",255);
        q.put("priceExplanation","Estimate only: 720p output 25 RUB/s, no video reference; image/audio-reference billing unverified");
        return q;
    }
    public Map<String,Object> photoNativeByTest(String ownerUid,String testId) {
        Job job=existingRoomJob(photoNativeRoom(testId));
        if(!photoNativeMode(job)||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_NATIVE_PHOTO_JOB_NOT_FOUND");
        return snapshot(job);
    }
    public synchronized Map<String,Object> startPhotoNative(String ownerUid,String testId,boolean consented,MultipartFile video) {
        if(video==null || video.isEmpty() || video.getSize()>MAX_VIDEO_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_PHOTO_FILE_LIMIT_16MB");
        try {
            return startPhotoNativeBytes(ownerUid,photoNativeRoom(testId),consented,video.getBytes(),
                    video.getContentType(),SONG_ASSIGNMENT,null,null,null);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_PHOTO_READ_FAILED",e);
        }
    }

    private record PhotoInput(String mime,byte[] voice,List<byte[]> images) {}
    private PhotoInput preparePhotoInput(byte[] camera,String rawMime,boolean game,boolean preparing,byte[] separateVoice){
        if(camera==null||camera.length==0||camera.length>MAX_VIDEO_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_PHOTO_FILE_LIMIT_16MB");
        String mime=rawMime==null?"":rawMime.split(";")[0].trim();
        if(!("video/mp4".equals(mime)||"video/webm".equals(mime)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_PHOTO_MP4_OR_WEBM_REQUIRED");
        byte[] voice;
        List<byte[]> images=new ArrayList<>();
        boolean gamePermit=false;
        try {
            if(game){gameFinalizationPermit.acquire();gamePermit=true;}
            MediaProbe media=probeMp4(camera);
            if(!media.video||(separateVoice==null&&!media.audio)||!Double.isFinite(media.seconds)||media.seconds<9.8||media.seconds>30.5)
                throw new IOException("NEURO_NATIVE_PHOTO_NEEDS_10_TO_30_SECONDS_WITH_AUDIO");
            if(separateVoice!=null){
                if(!preparing||!validGameVoice(separateVoice))throw new IOException("NEURO_GAME_REFERENCE_INVALID");
                voice=transcodeMedia(separateVoice,"wav","wav",false,0);
            }else{
                voice=transcodeMedia(camera,"video/mp4".equals(mime)?"mp4":"webm","wav",false,0);
            }
            if(!probeMp4(voice).audio)throw new IOException("NEURO_NATIVE_PHOTO_NO_AUDIO");
            if(preparing && !audibleReference(voice))
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"NEURO_GAME_REFERENCE_SILENT");
            // Three deterministic samples from the same uploaded recording, not a paid video reference.
            for(double fraction:new double[]{0.15,0.45,0.75})
                images.add(extractRoomStillFromCamera(camera,mime,media.seconds*fraction));
        }catch(ResponseStatusException invalid){throw invalid;
        }catch(Exception e){
            if(e instanceof InterruptedException)Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"NEURO_NATIVE_PHOTO_MEDIA_PREFLIGHT_FAILED_NO_CHARGE",e);
        }finally{if(gamePermit)gameFinalizationPermit.release();}
        return new PhotoInput(mime,voice,images);
    }

    // The browser sends exactly 12 s of mono PCM, with no metadata or embedded media.
    static boolean validGameVoice(byte[] wav){
        if(wav.length<44||wav.length>MAX_VOICE_BYTES)return false;
        var b=java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int rate=b.getInt(24);
        return rate>=16000&&rate<=96000&&wav.length==44+24*rate
            &&b.getInt(0)==0x46464952&&b.getInt(4)==wav.length-8&&b.getInt(8)==0x45564157
            &&b.getInt(12)==0x20746d66&&b.getInt(16)==16&&b.getShort(20)==1&&b.getShort(22)==1
            &&b.getInt(28)==rate*2&&b.getShort(32)==2&&b.getShort(34)==16
            &&b.getInt(36)==0x61746164&&b.getInt(40)==wav.length-44;
    }

    // A second, independent check after resampling. Do not pay for silence,
    // a few incidental sounds or a stationary hum even on older clients.
    static boolean audibleReference(byte[] wav)throws Exception{
        try(var stream=javax.sound.sampled.AudioSystem.getAudioInputStream(new java.io.ByteArrayInputStream(wav))){
            int samples=Math.round(stream.getFormat().getSampleRate()/10);
            byte[] frame=new byte[2*samples];
            int audible=0;
            double sum=0,squares=0;
            while(stream.readNBytes(frame,0,frame.length)==frame.length){
                double energy=0;
                for(int i=0;i<frame.length;i+=2){
                    double x=((frame[i]&255)|(frame[i+1]<<8))/32768.0;
                    energy+=x*x;
                }
                double level=Math.sqrt(energy/samples);
                if(level<0.004)continue;
                audible++;
                sum+=level;
                squares+=level*level;
            }
            return audible>=50&&audible*squares>1.01*sum*sum;
        }
    }

    private void savePhotoInput(String prefix,String cameraKey,byte[] camera,PhotoInput input,boolean studio)throws Exception{
        objectStore.put(cameraKey,camera,input.mime());
        objectStore.put(prefix+"-voice.wav",input.voice(),"audio/wav");
        for(int i=0;i<input.images().size();i++)
            objectStore.put(prefix+"-photo-"+i+"-kling-still.jpg",input.images().get(i),"image/jpeg");
        if(studio)objectStore.put(prefix+"-kling-still.jpg",input.images().get(0),"image/jpeg");
    }

    private static final String GAME_SAMPLE="neuro-replacements/game-samples/";
    public static boolean preparedSample(String key){return key!=null&&key.startsWith(GAME_SAMPLE);}
    public void prepareGameSample(String sampleKey,byte[] camera,String mime,byte[] voice){
        if(!preparedSample(sampleKey))throw new IllegalArgumentException();
        PhotoInput input=preparePhotoInput(camera,mime,true,true,voice);
        try{savePhotoInput(sampleKey,sampleKey,camera,input,false);}
        catch(Exception e){
            discardGameSample(sampleKey);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_GAME_REFERENCE_SAVE_FAILED",e);
        }
    }
    public void discardGameSample(String key){
        if(!preparedSample(key))return;
        for(String suffix:List.of("","-voice.wav","-photo-0-kling-still.jpg","-photo-1-kling-still.jpg","-photo-2-kling-still.jpg")){
            try{objectStore.delete(key+suffix);}
            catch(Exception ignored){LOG.warn("Unused game reference cleanup deferred");}
        }
    }
    public synchronized Map<String,Object> startPreparedGamePhoto(String owner,String id,String preset,String scenario,String sampleKey,String mime){
        if(!preparedSample(sampleKey))throw new IllegalArgumentException();
        NeuroGamePreset.of(preset).scene(scenario);
        String room=GAME_PHOTO_PREFIX+songRoom(id).substring(SONG_ROOM_PREFIX.length());
        return startPhotoNativeBytes(owner,room,true,null,mime,preset,id,scenario,sampleKey);
    }

    private Map<String,Object> startPhotoNativeBytes(String ownerUid,String roomId,boolean consented,
            byte[] camera,String rawMime,String assignment,String fixedId,String scenario,String sampleKey) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_PHOTO_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId())||!enabled||key==null||key.isBlank()||jdbc==null||
                objectStore==null||!objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_NATIVE_PHOTO_PROVIDER_NOT_READY");
        Job old=existingRoomJob(roomId);
        if(old!=null){
            if(!ownerUid.equals(old.ownerUid)||!photoNativeMode(old))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_NATIVE_PHOTO_JOB_NOT_FOUND");
            return snapshot(old);
        }
        PhotoInput input=sampleKey==null?preparePhotoInput(camera,rawMime,fixedId!=null,false,null):null;
        String mime=input==null?rawMime:input.mime();
        Job job=new Job(fixedId==null?UUID.randomUUID().toString():fixedId,roomId,ownerUid);
        job.sceneAssignment=assignment;
        job.providerRequests.put("__diag.originalAssignment",assignment);
        if(scenario!=null){job.providerRequests.put("__diag.gameCustomScenario",scenario);job.providerRequests.put("__diag.gameSceneVersion","2");}
        job.providerRequests.put("character-mode",UPLOAD_MODE);
        job.providerRequests.put(JOB_VIDEO_MODEL_KEY,WAN_VIDEO_MODEL_ID);
        job.cameraMime=mime;job.voiceMime="audio/wav";job.startSeconds=0;
        String prefix="neuro-replacements/"+ownerUid+"/"+job.id;
        job.sourceCameraKey=sampleKey==null?prefix+("video/mp4".equals(mime)?"-input.mp4":"-input.webm"):sampleKey;
        job.sourceVoiceKey=(sampleKey==null?prefix:sampleKey)+"-voice.wav";
        job.stage="Загруженная запись проверена, сохранены три фотографии и голос";
        try {
            if(input!=null)savePhotoInput(prefix,job.sourceCameraKey,camera,input,true);
            persist(job);
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_NATIVE_PHOTO_ARCHIVE_FAILED_NO_CHARGE",e);
        }
        byRoom.put(roomId,job);
        if(gamePhotoMode(job)){
            gameExecutor.execute(()->{
                try{process(job,objectStore.get(job.sourceCameraKey),mime,
                        objectStore.get(job.sourceVoiceKey),"audio/wav",0);}
                catch(Exception error){
                    if(error instanceof InterruptedException||Thread.currentThread().isInterrupted())return;
                    job.state="failed";job.stage="Не удалось прочитать архив референсов";
                    job.error="NEURO_GAME_REFERENCE_READ_FAILED";checkpoint(job);
                }
            });
        }else executor.execute(()->process(job,camera,mime,input.voice(),"audio/wav",0));
        return snapshot(job);
    }

    private static boolean nativeSongTempoRecoveryEligible(Job job,String ownerUid) {
        if(job==null||gamePhotoMode(job)||!ownerUid.equals(job.ownerUid)||!(songNativeMode(job)||photoNativeMode(job))||
                !"failed".equals(job.state)||job.submittingModel!=null||job.error==null||
                !job.error.startsWith("NEURO_SPEECH_TOO_FAST_OR_SILENT")||
                !WAN_VIDEO_MODEL_ID.equals(videoModelFor(job))||job.sourceCameraKey==null||
                job.sourceVoiceKey==null||job.cameraMime==null||job.voiceMime==null||
                job.providerRequests.get("tts")==null||job.providerRequests.get("tts").isBlank()||
                job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID)||job.providerRequests.containsKey("lipsync")||
                job.providerRequests.containsKey("__diag.nativeTempoResume"))return false;
        var match=java.util.regex.Pattern.compile("requiredTempo=([0-9]+(?:[.][0-9]+)?)").matcher(job.error);
        if(!match.find())return false;
        double tempo=Double.parseDouble(match.group(1));
        return tempo>MAX_SAFE_SPEECH_TEMPO && tempo<=MAX_NATIVE_SONG_SPEECH_TEMPO;
    }

    public synchronized Map<String,Object> resumeNativeSongTempo(String ownerUid,String jobId,boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_NATIVE_RESUME_EXPLICIT_CONSENT_REQUIRED");
        if(!enabled||key==null||key.isBlank()||jdbc==null||objectStore==null||!objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"NEURO_NATIVE_RESUME_NOT_READY");
        Job job=loadJobById(jobId);
        if(!nativeSongTempoRecoveryEligible(job,ownerUid))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_NATIVE_RESUME_NOT_ELIGIBLE");
        // Load existing source bytes before claiming. Never create another room or source job.
        byte[] camera,voice;
        try {
            camera=objectStore.get(job.sourceCameraKey);
            voice=objectStore.get(job.sourceVoiceKey);
            if(camera==null||camera.length==0||voice==null||voice.length==0)
                throw new IOException("missing archive");
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_NATIVE_RESUME_SOURCE_UNAVAILABLE",e);
        }
        String stage="Восстановление: прежний оплаченный голос, допуск темпа 1.46, затем Wan";
        // Durable CAS: one explicit attempt, no replay of a known or uncertain Wan POST.
        int claimed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing',stage=?,error_message=NULL,
                       provider_requests=jsonb_set(provider_requests,'{__diag.nativeTempoResume}','"1"'::jsonb,true),
                       updated_at=now()
                 WHERE job_id=? AND owner_uid=? AND room_id=? AND state='failed'
                   AND error_message=? AND submitting_model IS NULL
                   AND provider_requests->>'tts'=?
                   AND NOT jsonb_exists(provider_requests,'wan-3')
                   AND NOT jsonb_exists(provider_requests,'lipsync')
                   AND NOT jsonb_exists(provider_requests,'__diag.nativeTempoResume')
                """,stage,jobId,ownerUid,job.roomId,job.error,job.providerRequests.get("tts"));
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_NATIVE_RESUME_ALREADY_CLAIMED");
        Job current=loadJobById(jobId);
        if(current==null)throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,"NEURO_NATIVE_RESUME_CHECKPOINT_MISSING");
        byRoom.put(current.roomId,current);
        // paidStage reuses every persisted provider ID via GET; only missing stages may POST.
        executor.execute(()->process(current,camera,current.cameraMime,voice,current.voiceMime,current.startSeconds));
        return snapshot(current);
    }

    private boolean gpuWorkerRecentlySeen() {
        if(jdbc==null)return false;
        try {
            Boolean online=jdbc.queryForObject("""
                SELECT EXISTS(
                  SELECT 1 FROM neuro_gpu_worker_heartbeat
                  WHERE name='hot-hat-gpu-01'
                    AND updated_at>now()-interval '90 seconds'
                )
                """,Boolean.class);
            return Boolean.TRUE.equals(online);
        }catch(Exception unavailable){return false;}
    }

    /** New outbound queue worker advertises its protocol; never pay into stale GPU code. */
    private boolean gpuWorkerUpgradedRecentlySeen() {
        if(jdbc==null)return false;
        try {
            Boolean ok=jdbc.queryForObject("""
                SELECT EXISTS(
                  SELECT 1 FROM neuro_gpu_worker_heartbeat
                   WHERE name='hot-hat-gpu-01:scrum-69'
                     AND updated_at>now()-interval '90 seconds'
                )
                """,Boolean.class);
            return Boolean.TRUE.equals(ok);
        }catch(Exception unavailable){return false;}
    }

    public Map<String,Object> keyboardGpuConfig() {
        Map<String,Object> quote=new LinkedHashMap<>(keyboardRapConfig());
        quote.put("pipeline","wan3-tts-chatterbox-no-lipsync-rtx4090-only");
        quote.put("lipSyncEnabled",false);
        quote.put("mattingBackend","Immers RTX 4090");
        boolean online=gpuWorkerRecentlySeen();
        boolean workerUpgraded=gpuWorkerUpgradedRecentlySeen();
        quote.put("gpuOnline",online);
        quote.put("gpuWorkerUpgradeReady",workerUpgraded);
        // Lets the owner UI tell "GPU is archived and can be woken" from "GPU is broken".
        quote.put("gpuPower",gpuPower==null?Map.of("managed",false):gpuPower.snapshot());
        // Never authorize paid video/voice when the required server-only GPU
        // isn't seen recently. A local browser fallback is forbidden.
        quote.put("providerReady",Boolean.TRUE.equals(quote.get("providerReady"))
                && online && workerUpgraded);
        // Official GenAPI Wan 3.0: 720p 25 RUB per generated second.
        // 10s Wan=250 RUB. Gemini Flash TTS (4.25/1000 chars) and
        // Chatterbox speech (3 RUB/min) have separate small usage charges.
        int videoRoubles=keyboardRapScene().durationSeconds()*25;
        quote.put("priceWanRoubles",videoRoubles);
        quote.put("priceEstimateRoubles",videoRoubles);
        quote.put("priceVoiceEstimateRoubles",1);
        quote.put("priceTotalEstimateRoubles",videoRoubles+1);
        quote.put("sourceRecordingSeconds",10);
        quote.put("wanReferenceSeconds",9.75);
        quote.put("priceExplanation","Wan 3.0 720p: 25 RUB/second; Gemini Flash TTS and Chatterbox billed separately");
        return quote;
    }

    /** Unshelve the archived RTX 4090 before the owner pays; free of GenAPI charges. */
    public Map<String,Object> wakeKeyboardGpu() {
        Map<String,Object> result=new LinkedHashMap<>(
                gpuPower==null?Map.of("managed",false):gpuPower.requestWake());
        result.put("gpuOnline",gpuWorkerRecentlySeen());
        return result;
    }

    public Map<String,Object> keyboardGpuByTest(String ownerUid,String testId) {
        Job saved=existingRoomJob(keyboardGpuRoom(testId));
        if(saved==null || !ownerUid.equals(saved.ownerUid) || !keyboardGpuMode(saved))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_GPU_KEYBOARD_JOB_NOT_FOUND");
        return snapshot(saved);
    }

    public Map<String,Object> startKeyboardGpu(String ownerUid,String testId,
            boolean consented,MultipartFile video,MultipartFile voice) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "NEURO_GPU_KEYBOARD_EXPLICIT_PAYMENT_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_KEYBOARD_WAN_NOT_SELECTED_NO_CHARGE");
        keyboardRapScene();
        // The new route accepts exactly one fresh ~10-second camera/voice
        // recording, not the legacy 23/25-second video sample.
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GPU_TEN_SECOND_REFERENCE_REQUIRED_NO_CHARGE");
        try {
            MediaProbe source=probeMp4(video.getBytes());
            MediaProbe mic=probeMp4(voice.getBytes());
            if(!source.video||!source.audio||!mic.audio||
                    (source.seconds>0 && (source.seconds<9.2 || source.seconds>12.0))||
                    (mic.seconds>0 && (mic.seconds<9.2 || mic.seconds>12.0)))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "NEURO_GPU_REFERENCE_MUST_BE_ABOUT_10_SECONDS_NO_CHARGE");
        }catch(ResponseStatusException bad){throw bad;}
        catch(Exception invalid){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GPU_CAMERA_OR_MIC_INVALID_NO_CHARGE");
        }
        if(!gpuWorkerRecentlySeen())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_WORKER_OFFLINE_NO_CHARGE");
        if(!gpuWorkerUpgradedRecentlySeen())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_WORKER_UPGRADE_REQUIRED_NO_CHARGE");
        return start(keyboardGpuRoom(testId),ownerUid,true,video,voice,0,
                KEYBOARD_RAP_ASSIGNMENT,10);
    }


    /** Server-only queue: claim one durable job atomically across Railway replicas.
     * A crashed worker's claim expires after ten minutes; no paid POST is repeated.
     */
    public Map<String,Object> claimServerMatte() {
        return claimServerMatte(null);
    }

    public Map<String,Object> claimServerMatte(String workerVersion) {
        if(jdbc!=null) {
            jdbc.update("""
                INSERT INTO neuro_gpu_worker_heartbeat (name,updated_at)
                VALUES ('hot-hat-gpu-01',now())
                ON CONFLICT(name) DO UPDATE SET updated_at=now()
                """);
            if("scrum-69".equals(workerVersion)) {
                jdbc.update("""
                    INSERT INTO neuro_gpu_worker_heartbeat (name,updated_at)
                    VALUES ('hot-hat-gpu-01:scrum-69',now())
                    ON CONFLICT(name) DO UPDATE SET updated_at=now()
                    """);
                // SCRUM-69: the owner explicitly approved recovering this ONE
                // already-paid job. Atomic flag prevents unbounded auto retries
                // even if the repaired GPU fails again. Existing GenAPI IDs and
                // original Wan/S3 bytes are unchanged.
                if(autoRetryJobId!=null && autoRetryJobId.matches(
                        "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                    int rescued=jdbc.update("""
                        UPDATE neuro_replacement_job
                           SET state='processing',
                               stage='RTX 4090: один бесплатный повтор маттинга сохранённого Wan',
                               error_message=NULL,
                               provider_requests=(provider_requests
                                   - '__diag.serverMatteAttempts'
                                   - '__diag.serverMatteError')
                                   || jsonb_build_object(
                                       '__diag.serverMatte','pending',
                                       '__diag.autoRescueUsed',true),
                               updated_at=now()
                         WHERE job_id=?
                           AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                           AND state='failed' AND final_video_key IS NOT NULL
                           AND provider_requests->>'__diag.serverMatte'='failed'
                           AND NOT jsonb_exists(provider_requests,'__diag.autoRescueUsed')
                        """,autoRetryJobId);
                    if(rescued>0)LOG.info(
                            "RTX 4090 one-time recovered already-paid matte job={}",autoRetryJobId);
                }
            }
        }
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_ARCHIVE_UNAVAILABLE");
        // SCRUM-69: old worker only logged exceptions on Immers. Previously it
        // silently re-claimed the SAME paid clip every ten minutes forever.
        // Bound retries, preserve the original MP4 and all GenAPI payment IDs.
        jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='failed',
                       stage='RTX 4090: маттинг не удался; исходный Wan MP4 сохранён',
                       error_message='GPU_MATTE_RETRY_EXHAUSTED: повторная оплата не нужна',
                       provider_requests=jsonb_set(provider_requests,
                           '{__diag.serverMatte}','"failed"'::jsonb,true),
                       updated_at=now()
                 WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND state='processing' AND final_video_key IS NOT NULL
                   AND provider_requests->>'__diag.serverMatte'='claimed'
                   AND updated_at<now()-interval '10 minutes'
                   AND COALESCE((provider_requests->>'__diag.serverMatteAttempts')::int,0)>=2
                """);
        // The old Docker worker can keep polling during cold start, but it
        // MUST NOT claim a manually resumed video: it lacks reliable error
        // callbacks, frame heartbeat and quality checks. The SQL guard uses
        // server-owned constant fragments, never user-controlled text.
        String workerGuard="scrum-69".equals(workerVersion)
                ?"TRUE"
                :"COALESCE(provider_requests->>'__diag.resumeRequiresWorker','')<>'scrum-69'";
        String claimSql="""
                WITH candidate AS (
                  SELECT job_id FROM neuro_replacement_job
                   WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                     AND state='processing' AND final_video_key IS NOT NULL
                     AND COALESCE((provider_requests->>'__diag.serverMatteAttempts')::int,0)<2
                     AND (NEURO_GPU_RESUME_WORKER_GUARD)
                     AND (provider_requests->>'__diag.serverMatte'='pending'
                         OR (provider_requests->>'__diag.serverMatte'='claimed'
                             AND updated_at<now()-interval '10 minutes'))
                   ORDER BY updated_at ASC
                   FOR UPDATE SKIP LOCKED LIMIT 1
                )
                UPDATE neuro_replacement_job AS j
                   SET provider_requests=jsonb_set(
                       jsonb_set(j.provider_requests,
                           '{__diag.serverMatte}','"claimed"'::jsonb,true),
                       '{__diag.serverMatteAttempts}',
                       to_jsonb(COALESCE(
                           (j.provider_requests->>'__diag.serverMatteAttempts')::int,0)+1),true),
                       stage='RTX 4090: серверный маттинг выполняется',
                       updated_at=now()
                  FROM candidate c
                 WHERE j.job_id=c.job_id
                RETURNING j.job_id
                """.replace("NEURO_GPU_RESUME_WORKER_GUARD",workerGuard);
        List<String> claimed=jdbc.query(claimSql,(rs,row)->rs.getString(1));
        if(claimed.isEmpty())return Map.of("available",false);
        return Map.of("available",true,"jobId",claimed.get(0));
    }

    private Job requireServerGpuJob(String id) {
        if(id==null || !id.matches("[0-9a-fA-F-]{36}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GPU_JOB_ID_INVALID");
        Job job=loadJobById(id);
        if(job==null || !keyboardGpuMode(job) || job.finalVideoKey==null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_GPU_JOB_NOT_AVAILABLE");
        return job;
    }

    public byte[] serverMatteSource(String id) {
        Job job=requireServerGpuJob(id);
        String state=job.providerRequests.getOrDefault("__diag.serverMatte","");
        if(!"claimed".equals(state) && !"ready".equals(state))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_NOT_CLAIMED");
        return objectStore.get(job.finalVideoKey);
    }

    /**
     * SCRUM-69: heartbeat only for the machine-authenticated worker which
     * already owns this claim. A ten-minute claim expiry must never cause a
     * second execution while 300 video frames are still being processed.
     * A dead worker stops heartbeating and is retried (at most once).
     */
    public Map<String,Object> heartbeatServerMatte(String id,int frames,int total) {
        requireServerGpuJob(id);
        String stage=frames>0 && total>=frames && total<=1000
                ? "RTX 4090: вырезание фона — кадры "+frames+"/"+total
                : "RTX 4090: обработка кадров, GPU отвечает";
        int changed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET updated_at=now(),stage=?
                 WHERE job_id=? AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND state='processing'
                   AND provider_requests->>'__diag.serverMatte'='claimed'
                """,stage,id);
        if(changed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GPU_MATTE_LEASE_NOT_ACTIVE");
        // This is real GPU frame-processing activity, unlike the empty /next
        // polls. A running 4090 cannot be archived mid-inference.
        if(gpuPower!=null)gpuPower.touchActivity();
        return Map.of("jobId",id,"status","processing");
    }

    /** Worker failure is reported without exposing machine credentials or retrying Wan. */
    public Map<String,Object> failServerMatte(String id,String code) {
        Job job=requireServerGpuJob(id);
        String safe=code==null?"GPU_MATTE_UNKNOWN":code.trim();
        if(!safe.matches("[A-Z0-9_]{5,64}"))safe="GPU_MATTE_UNKNOWN";
        int changed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='failed',
                       stage='RTX 4090: ошибка маттинга; оригинал Wan сохранён',
                       error_message=?,
                       provider_requests=jsonb_set(
                           jsonb_set(provider_requests,
                               '{__diag.serverMatte}','"failed"'::jsonb,true),
                           '{__diag.serverMatteError}',to_jsonb(?::text),true),
                       updated_at=now()
                 WHERE job_id=? AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND state='processing'
                   AND provider_requests->>'__diag.serverMatte'='claimed'
                ""","GPU_MATTE_"+safe+": можно повторить обработку без GenAPI",safe,job.id);
        if(changed==0)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_FAILURE_NOT_CLAIMED");
        if(gpuPower!=null)gpuPower.matteFinished();
        return Map.of("jobId",job.id,"status","failed","code",safe);
    }

    /**
     * Owner is looking at a saved already-paid failed GPU matte. A view should
     * reset the one-hour idle clock if, and ONLY if, the machine was ACTIVE.
     * Do not issue a new Unshelve before the owner presses resume.
     */
    public Map<String,Object> keepActiveWhileReviewingPaidMatte(String ownerUid,String id) {
        Job job=requireServerGpuJob(id);
        if(!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_GPU_JOB_NOT_FOUND");
        if(!"failed".equals(job.state) ||
                !"failed".equals(job.providerRequests.get("__diag.serverMatte")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_MATTE_NOT_FAILED");
        return gpuPower==null?Map.of("managed",false):gpuPower.keepRunningIfActive();
    }

    /** Retry ONLY the saved Wan MP4 and synthesized audio on RTX 4090.
     * No TTS, Chatterbox or video provider paid POST can run through this path.
     */
    public Map<String,Object> retryServerMatte(String ownerUid,String id) {
        Job job=requireServerGpuJob(id);
        if(!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_GPU_JOB_NOT_FOUND");
        if(!"failed".equals(job.state) ||
                !"failed".equals(job.providerRequests.get("__diag.serverMatte")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_MATTE_NOT_FAILED");
        // Owner may request resume while the server is SHELVED. Do NOT require
        // the worker to be online before waking it (11-minute cold start).
        if(gpuPower==null || !Boolean.TRUE.equals(gpuPower.snapshot().get("managed")))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_POWER_UNAVAILABLE_NO_CHARGE");
        if(objectStore==null || !objectStore.configured() ||
                objectStore.get(job.finalVideoKey)==null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_ORIGINAL_WAN_UNAVAILABLE");
        int changed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing',
                       stage='RTX 4090: запуск GPU; ожидаем маттинг сохранённого Wan MP4',
                       error_message=NULL,
                       provider_requests=(provider_requests
                           - '__diag.serverMatteAttempts'
                           - '__diag.serverMatteError') ||
                           jsonb_build_object('__diag.serverMatte','pending',
                               '__diag.resumeRequiresWorker','scrum-69'),
                       updated_at=now()
                 WHERE job_id=? AND owner_uid=?
                   AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND state='failed'
                   AND provider_requests->>'__diag.serverMatte'='failed'
                """,job.id,ownerUid);
        if(changed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_MATTE_RETRY_RACE");
        gpuPower.requestWake();
        return Map.of("jobId",job.id,"status","processing",
                "stage","RTX 4090: запускаю Immers, затем только вырезание фона",
                "gpuOnline",gpuWorkerRecentlySeen(),
                "workerUpgraded",gpuWorkerUpgradedRecentlySeen());
    }

    /**
     * SCRUM-70: Owner-only GPU finish of an EXISTING archived Wan+voice MP4.
     * Deliberately never calls NeuroGpuPowerManager: no Shelve, Unshelve,
     * wake lease, Nova status read or rental-power change.
     *
     * Jobs failing GenAPI media preflight cannot be matted unless their final
     * voiced MP4 is genuinely archived. Do not invent or rebill that video.
     * The worker MUST be the upgraded scrum-69 protocol, preserving inference
     * heartbeat, failure reporting and a VP9 alpha output.
     */
    public Map<String,Object> finishSavedWanMatteWithoutPower(String ownerUid,String id) {
        Job job=loadJobById(id);
        if(job==null || !ownerUid.equals(job.ownerUid) || !keyboardGpuMode(job))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_GPU_PAID_JOB_NOT_FOUND");
        if(job.finalVideoKey==null || job.finalVideoKey.isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GPU_SAVED_WAN_MP4_REQUIRED_NO_CHARGE");
        if(objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GPU_ARCHIVE_UNAVAILABLE");
        String matte=job.providerRequests.getOrDefault("__diag.serverMatte","");
        boolean upgradedWorkerAvailable=gpuWorkerUpgradedRecentlySeen();
        if("ready".equals(matte))
            return Map.of("jobId",id,"status","ready","serverMatte","ready",
                    "noProviderCharge",true,"gpuPowerUntouched",true,
                    "workerReady",upgradedWorkerAvailable);
        if("processing".equals(job.state) &&
                ("pending".equals(matte)||"claimed".equals(matte))) {
            // An explicit owner click renews only a pending queue entry. Never
            // extend a claimed worker lease or reset its attempts. The marker
            // prevents this no-power path from indirectly causing an Unshelve.
            if("pending".equals(matte)) {
                int renewed=jdbc.update("""
                    UPDATE neuro_replacement_job
                       SET updated_at=now(),
                           provider_requests=provider_requests ||
                               jsonb_build_object('__diag.manualGpuOnly',true)
                     WHERE job_id=? AND owner_uid=?
                       AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                       AND final_video_key IS NOT NULL AND state='processing'
                       AND provider_requests->>'__diag.serverMatte'='pending'
                    """,id,ownerUid);
                if(renewed!=1)
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "NEURO_GPU_MATTE_FINISH_RACE_RELOAD_STATUS");
            }
            return Map.of("jobId",id,"status","processing",
                    "serverMatte",matte,"noProviderCharge",true,
                    "gpuPowerUntouched",true,"workerReady",upgradedWorkerAvailable);
        }
        if(!"failed".equals(job.state) && !"interrupted".equals(job.state))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GPU_MATTE_NOT_RESUMABLE");
        byte[] original=objectStore.get(job.finalVideoKey);
        if(original==null || original.length<25_000)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GPU_SAVED_WAN_MP4_UNAVAILABLE_NO_CHARGE");
        int changed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing',
                       stage='RTX 4090: в очереди удаление фона сохранённого Wan MP4',
                       error_message=NULL,
                       provider_requests=(provider_requests
                           - '__diag.serverMatteAttempts'
                           - '__diag.serverMatteError') ||
                           jsonb_build_object('__diag.serverMatte','pending',
                               '__diag.resumeRequiresWorker','scrum-69',
                               '__diag.manualGpuOnly',true),
                       updated_at=now()
                 WHERE job_id=? AND owner_uid=?
                   AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND final_video_key IS NOT NULL
                   AND state IN ('failed','interrupted')
                   AND COALESCE(provider_requests->>'__diag.serverMatte','')<>'ready'
                """,id,ownerUid);
        if(changed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GPU_MATTE_FINISH_RACE_RELOAD_STATUS");
        return Map.of("jobId",id,"status","processing","serverMatte","pending",
                "noProviderCharge",true,"gpuPowerUntouched",true,
                "workerReady",upgradedWorkerAvailable);
    }

    /** GPU-produced WebM is stored as a separate object, not overwriting Wan. */
    public Map<String,Object> acceptServerMatte(String id,MultipartFile upload) {
        Job job=requireServerGpuJob(id);
        if(upload==null || upload.isEmpty() || upload.getSize()>MAX_RESULT_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GPU_ALPHA_SIZE_INVALID");
        if("ready".equals(job.providerRequests.get("__diag.serverMatte")))
            return Map.of("jobId",job.id,"status","ready","duplicate",true);
        if(!"claimed".equals(job.providerRequests.get("__diag.serverMatte")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_ALPHA_NOT_CLAIMED");
        try {
            byte[] bytes=upload.getBytes();
            verifyServerMatteWebm(bytes,plannedSceneForJob(job).durationSeconds());
            String alphaKey="neuro-replacements/"+job.ownerUid+"/"+job.id+"-gpu-alpha.webm";
            objectStore.put(alphaKey,bytes,"video/webm");
            int changed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='ready',stage='Готово: Wan + голос + серверная RTX 4090 без Lip Sync',
                       error_message=NULL,
                       provider_requests=jsonb_set(provider_requests,
                           '{__diag.serverMatte}','"ready"'::jsonb,true),
                       updated_at=now()
                 WHERE job_id=? AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                   AND state='processing'
                   AND provider_requests->>'__diag.serverMatte'='claimed'
                """,job.id);
            if(changed!=1)
                throw new IOException("NEURO_GPU_ALPHA_PERSIST_RACE");
            // SCRUM-68: only AFTER the final alpha is safely stored in S3 and
            // the job is marked ready, allow the idle GPU to be archived.
            // Other pending GPU jobs prevent Shelve; no new provider call.
            if(gpuPower!=null)gpuPower.matteFinished();
            return Map.of("jobId",job.id,"status","ready","bytes",bytes.length);
        }catch(ResponseStatusException e){throw e;}
        catch(Exception e){
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "NEURO_GPU_ALPHA_INVALID_OR_STORAGE_FAILED",e);
        }
    }

    /** Refuse alpha-only metadata spoof: check codec, audio, video duration and
     * decoded alpha bytes on the GPU itself before uploading this result.
     */
    private void verifyServerMatteWebm(byte[] bytes,int expectedSeconds) throws Exception {
        Path path=Files.createTempFile("neuro-gpu-verify-", ".webm");
        try {
            Files.write(path,bytes);
            Process probe=new ProcessBuilder("ffprobe","-v","error","-show_streams",
                    "-show_format","-of","json",path.toString())
                    .redirectErrorStream(true).start();
            if(!probe.waitFor(25,TimeUnit.SECONDS) || probe.exitValue()!=0) {
                probe.destroyForcibly();
                throw new IOException("NEURO_GPU_WEBM_PROBE_FAILED");
            }
            JsonNode info=json.readTree(probe.getInputStream().readAllBytes());
            boolean alpha=false,audio=false;
            for(JsonNode stream:info.path("streams")) {
                if("video".equals(stream.path("codec_type").asText()))
                    alpha="vp9".equals(stream.path("codec_name").asText()) &&
                            "1".equals(stream.path("tags").path("alpha_mode").asText());
                if("audio".equals(stream.path("codec_type").asText()))
                    audio="opus".equals(stream.path("codec_name").asText());
            }
            double seconds=info.path("format").path("duration").asDouble(0);
            if(!alpha || !audio || seconds<expectedSeconds-.7 || seconds>expectedSeconds+.7)
                throw new IOException("NEURO_GPU_WEBM_ALPHA_AUDIO_DURATION_INVALID");
        }finally{Files.deleteIfExists(path);}
    }

    public byte[] ownerServerMatteVideo(String ownerUid,String id) {
        Job job=requireServerGpuJob(id);
        if(!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_GPU_JOB_NOT_FOUND");
        if(!"ready".equals(job.providerRequests.get("__diag.serverMatte")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_GPU_ALPHA_NOT_READY");
        return objectStore.get("neuro-replacements/"+job.ownerUid+"/"+job.id+"-gpu-alpha.webm");
    }

    public byte[] ownerServerWanVideo(String ownerUid,String id) {
        Job job=requireServerGpuJob(id);
        if(!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_GPU_JOB_NOT_FOUND");
        return objectStore.get(job.finalVideoKey);
    }

    private static String keyboardRapRoom(String testId) {
        if(testId==null || !testId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_KEYBOARD_TEST_ID_INVALID");
        return "hat-fac7edkeyboard"+testId.replace("-","");
    }
    private static NeuroScenePlan keyboardRapScene() {
        NeuroScenePlan scene=NeuroScenePlan.planWithinSeconds(KEYBOARD_RAP_ASSIGNMENT,10);
        if(!KEYBOARD_RAP_SPOKEN.equals(scene.spokenText()))
            throw new IllegalStateException("NEURO_KEYBOARD_SPEECH_CHANGED_NO_CHARGE");
        return scene;
    }

    /** No GenAPI POST: a quote and exactly the persisted scene text. */
    public Map<String,Object> keyboardRapConfig() {
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_KEYBOARD_WAN_NOT_SELECTED_NO_CHARGE");
        NeuroScenePlan scene=keyboardRapScene();
        Map<String,Object> config=new LinkedHashMap<>();
        config.put("requestedAssignment",KEYBOARD_RAP_REQUEST);
        config.put("processedAssignment",scene.assignment());
        config.put("spokenText",scene.spokenText());
        config.put("durationSeconds",scene.durationSeconds());
        config.put("videoModel",WAN_VIDEO_MODEL_ID);
        config.put("resolution","720p");
        config.put("priceEstimateRoubles",
                (int)Math.ceil(scene.durationSeconds()*(25.0+200.0/60)+20));
        config.put("priceIsEstimate",true);
        config.put("readiness",readiness());
        config.put("providerReady",enabled && key!=null && !key.isBlank());
        config.put("promptAdaptation",
                scene.videoPrompt().contains("The brief exceeds the time available:")
                    ? "Secondary gestures are deprioritized to fit duration; full dialogue retained."
                    : "No textual simplification; full dialogue and main gestures retained.");
        return config;
    }

    /** Persist a separate Wan identity and full raw webcam+voice BEFORE billing. */
    public Map<String,Object> startKeyboardRap(String ownerUid,String testId,boolean consented,
                                                MultipartFile video,MultipartFile voice) {
        String room=keyboardRapRoom(testId);
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "NEURO_KEYBOARD_EXPLICIT_PAYMENT_CONSENT_REQUIRED");
        if(!WAN_VIDEO_MODEL_ID.equals(newVideoModelId()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_KEYBOARD_WAN_NOT_SELECTED_NO_CHARGE");
        keyboardRapScene();
        return start(room,ownerUid,true,video,voice,0,KEYBOARD_RAP_ASSIGNMENT,10);
    }

    /** Idempotent recovery across refresh/device/network failures. FREE GET. */
    public Map<String,Object> keyboardRapByTestId(String ownerUid,String testId) {
        Job saved=existingRoomJob(keyboardRapRoom(testId));
        if(saved==null || !ownerUid.equals(saved.ownerUid) ||
                !KEYBOARD_RAP_ASSIGNMENT.equals(saved.sceneAssignment))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_KEYBOARD_JOB_NOT_FOUND");
        return snapshot(saved);
    }


    /**
     * SCRUM-61: this is the ONLY allowed recovery of the keyboard/Wan first
     * paid attempt. The two saved TTS/Chatterbox request IDs are read, NEVER
     * re-submitted. No Wan submission is made without a second owner click.
     * Ambiguous HTTP POSTs (submitting_model != NULL) remain blocked.
     */
    // A definitive HTTP 422 from the Wan INPUT validator has no request_id.
    // Only this exact reported conflict can clear the ambiguous-submission
    // marker after an additional owner confirmation. Network timeouts cannot.
    private static boolean definiteWanReferenceSchema422(Job job) {
        return job!=null && "wan-3".equals(job.submittingModel)
                && job.error!=null
                && job.error.startsWith("GenAPI wan-3 submission: GENAPI_HTTP_422 image_url:")
                && job.error.contains("video_urls:")
                && !job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID);
    }


    // GenAPI HTTP 402 is a definitive billing rejection, not a started job.
    // Never confuse it with a timed-out/ambiguous POST. One owner-confirmed
    // retry is the absolute limit for this failed billing attempt.
    private static boolean definitiveWanBalance402(Job job) {
        return job!=null && WAN_VIDEO_MODEL_ID.equals(job.submittingModel)
                && job.error!=null
                && job.error.toLowerCase(java.util.Locale.ROOT)
                    .startsWith("genapi wan-3 submission: genapi_http_402 ")
                && job.error.toLowerCase(java.util.Locale.ROOT)
                    .contains("недостаточно средств")
                && !job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID);
    }

    private static boolean wan402RetryNotExhausted(Job job) {
        return definitiveWanBalance402(job) &&
                "0".equals(job.providerRequests.getOrDefault(
                        "__diag.wan402RetryCount","0"));
    }

    /**
     * READ ONLY: inspect the balance of the *same* secret GENAPI_API_KEY as
     * the actual paid POSTs. Safe owner-only output; no token or full profile.
     * Official API: GET https://api.gen-api.ru/api/v1/user
     */
    public Map<String,Object> genApiBalanceDiagnostic() {
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("source","GenAPI GET /api/v1/user");
        result.put("estimatedWan720p10sRubles",250);
        result.put("charged",false);
        if(key==null||key.isBlank()){
            result.put("available",false);
            result.put("error","GENAPI_API_KEY_MISSING");
            return result;
        }
        try {
            JsonNode user=send(baseRequest(GENAPI.resolve("user"))
                    .timeout(Duration.ofSeconds(18)).GET().build());
            JsonNode balanceNode=user.path("balance");
            if(!balanceNode.isNumber() ||
                    balanceNode.decimalValue().signum()<0) {
                result.put("available",false);
                result.put("error","GENAPI_BALANCE_NOT_NUMERIC");
                return result;
            }
            java.math.BigDecimal balance=balanceNode.decimalValue();
            result.put("available",true);
            result.put("balanceRubles",balance);
            String address=user.path("email").asText("");
            int at=address.indexOf('@');
            result.put("accountHint",at>0 ?
                    address.substring(0,1)+"***"+address.substring(at) :
                    "GenAPI account linked to Railway key");
            result.put("coversPublishedWanVideoPrice",
                    balance.compareTo(java.math.BigDecimal.valueOf(250))>=0);
            result.put("discrepancyIfGenApi402",
                    balance.compareTo(java.math.BigDecimal.valueOf(250))>=0);
            return result;
        }catch(Exception e){
            result.put("available",false);
            result.put("error","GENAPI_ACCOUNT_LOOKUP_"+e.getClass().getSimpleName());
            return result;
        }
    }

    private static boolean keyboardRapVoiceResumeEligible(Job job,String ownerUid) {
        return voiceResumeEligible(job,ownerUid,false);
    }
    private static boolean voiceResumeEligible(Job job,String ownerUid,boolean song) {
        return job!=null && ownerUid!=null && ownerUid.equals(job.ownerUid)
                && "failed".equals(job.state)
                && (song?songMode(job)&&wan402RetryNotExhausted(job):KEYBOARD_RAP_ASSIGNMENT.equals(job.sceneAssignment))
                && GAME_MODE.equals(job.providerRequests.get("character-mode"))
                && WAN_VIDEO_MODEL_ID.equals(videoModelFor(job))
                && (job.submittingModel==null || definiteWanReferenceSchema422(job) ||
                    wan402RetryNotExhausted(job))
                && job.sourceCameraKey!=null && job.sourceVoiceKey!=null
                && job.cameraMime!=null && job.voiceMime!=null
                && job.providerRequests.get("tts")!=null
                && job.providerRequests.get("chatterbox-speech")!=null
                && !job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID)
                && !job.providerRequests.containsKey("lipsync");
    }

    /** Read-only statuses and resume eligibility; NEVER a billable POST. */
    public Map<String,Object> keyboardRapRecoveryQuote(String ownerUid,String jobId) {
        return voiceRecoveryQuote(ownerUid,jobId,false);
    }
    public Map<String,Object> songRecoveryQuote(String ownerUid,String jobId) {
        return voiceRecoveryQuote(ownerUid,jobId,true);
    }
    private Map<String,Object> voiceRecoveryQuote(String ownerUid,String jobId,boolean song) {
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid)||
                !(song?songMode(job):KEYBOARD_RAP_ASSIGNMENT.equals(job.sceneAssignment)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_KEYBOARD_JOB_NOT_FOUND");
        Map<String,Object> quote=new LinkedHashMap<>();
        quote.put("jobId",job.id);
        quote.put("status",job.state);
        quote.put("videoModel",videoModelFor(job));
        quote.put("savedTtsId",job.providerRequests.getOrDefault("tts",""));
        quote.put("savedChatterboxId",job.providerRequests.getOrDefault("chatterbox-speech",""));
        quote.put("savedWanId",job.providerRequests.getOrDefault(WAN_VIDEO_MODEL_ID,""));
        boolean schema422=definiteWanReferenceSchema422(job);
        boolean balance402=definitiveWanBalance402(job);
        boolean billingRetryAllowed=wan402RetryNotExhausted(job);
        quote.put("definitiveSchema422",schema422);
        quote.put("definitiveBalance402",balance402);
        quote.put("wan402RetryCount",job.providerRequests.getOrDefault("__diag.wan402RetryCount","0"));
        quote.put("ambiguousPaidPost",job.submittingModel!=null && !schema422 && !balance402);
        quote.put("costOfStatusCheckRoubles",0);
        boolean eligible=voiceResumeEligible(job,ownerUid,song);
        boolean ready=eligible;
        Map<String,Object> account=balance402?genApiBalanceDiagnostic():Map.of();
        quote.put("railwayApiAccount",account);
        if(song){
            quote.put("remainingEstimateRoubles",409);
            quote.put("wanReferenceSeconds",5);
        }
        if(balance402) {
            Object verified=account.get("coversPublishedWanVideoPrice");
            // A disputed 402 is NEVER automatically retried without first
            // reading the exact API account's wallet on the same key.
            ready=ready && billingRetryAllowed && Boolean.TRUE.equals(verified);
            if(song){
                Object balance=account.get("balanceRubles");
                ready=ready && balance instanceof Number n && n.doubleValue()>=409;
            }
        }
        Map<String,String> stages=new LinkedHashMap<>();
        if(eligible) {
            for(String model:new String[]{"tts","chatterbox-speech"}) {
                String id=job.providerRequests.get(model);
                try {
                    // GET only, with a shorter timeout than the normal
                    // production poll. Provider latency never causes a new POST.
                    JsonNode response=send(baseRequest(GENAPI.resolve("request/get/"+id))
                            .timeout(Duration.ofSeconds(25)).GET().build());
                    String state=response.path("status").asText("unknown").toLowerCase(java.util.Locale.ROOT);
                    stages.put(model,state);
                    if(!"success".equals(state)&&!"completed".equals(state))ready=false;
                }catch(Exception network) {
                    ready=false;
                    stages.put(model,"NETWORK_CHECK_FAILED_"+network.getClass().getSimpleName());
                }
            }
        }
        quote.put("providerStates",stages);
        quote.put("canResume",ready);
        quote.put("nextPaidStage",ready?WAN_VIDEO_MODEL_ID:"");
        if(song){
            quote.put("note",ready?"Запись и оплаченный голос сохранены. Один повтор Wan после 402, затем Lip Sync; оценка оставшихся этапов 409 ₽.":
                    "Продолжение пока заблокировано: проверь статус оплаченного голоса, доступный баланс и лимит ключа. Автоматических повторов нет.");
            return quote;
        }
        quote.put("note",balance402
                ? (!billingRetryAllowed
                  ? "Вторая ошибка HTTP 402: повторные отправки Wan заблокированы для защиты баланса. Нужна сверка биллинга GenAPI."
                  : !Boolean.TRUE.equals(account.get("available"))
                  ? "Не удалось бесплатно проверить баланс GenAPI для ключа Railway. Платный запуск запрещён."
                  : Boolean.TRUE.equals(account.get("coversPublishedWanVideoPrice"))
                  ? "GenAPI ответил HTTP 402 при балансе ключа, превышающем опубликованную стоимость видео 250 ₽. Это расхождение провайдера. Допустима только ОДНА новая попытка после отдельного подтверждения; без повторной оплаты речи."
                  : "На API-ключе Railway баланс ниже опубликованных 250 ₽. Платный Wan запуск запрещён.")
                : ready
                ? (schema422
                   ? "Wan отклонил конфликтующую схему image_url + video_urls с HTTP 422. Видео-ID не создан. Схема исправлена: только video_urls. TTS/Chatterbox сохраняются; повторная отправка Wan только после нового подтверждения."
                   : "Речь уже оплачена, повторной оплаты TTS/Chatterbox не будет. После явного подтверждения продолжится прежний заказ, впервые запустив Wan 3.0.")
                : "Повторная оплата заблокирована. Бесплатно проверь сохранённые ID и статус сервиса.");
        return quote;
    }

    /**
     * One atomic DB claim before resuming. The original video/voice are
     * retrieved from S3; old provider IDs remain immutable and reused by GET.
     */
    public synchronized Map<String,Object> resumeKeyboardRapFromVoiceTimeout(
            String ownerUid,String jobId,boolean consented) {
        return resumeVoiceAfterRejection(ownerUid,jobId,consented,false);
    }
    public synchronized Map<String,Object> resumeSongAfter402(String ownerUid,String jobId,boolean consented) {
        return resumeVoiceAfterRejection(ownerUid,jobId,consented,true);
    }
    private Map<String,Object> resumeVoiceAfterRejection(String ownerUid,String jobId,boolean consented,boolean song) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "NEURO_KEYBOARD_RECOVERY_EXPLICIT_CONSENT_REQUIRED");
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!voiceResumeEligible(job,ownerUid,song))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_KEYBOARD_RECOVERY_NOT_ELIGIBLE_NO_PAID_RETRY");
        if(!enabled || key==null || key.isBlank() || jdbc==null ||
                objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_KEYBOARD_RECOVERY_PROVIDER_OR_ARCHIVE_NOT_READY");
        Map<String,Object> quote=voiceRecoveryQuote(ownerUid,jobId,song);
        if(!Boolean.TRUE.equals(quote.get("canResume")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_KEYBOARD_VOICE_NOT_COMPLETE_NO_NEW_PAYMENT");
        boolean schema422=definiteWanReferenceSchema422(job);
        boolean billing402=definitiveWanBalance402(job);
        String resumeStage=billing402
                ? "Wan: одно подтверждённое продолжение после проверенного HTTP 402"
                : "Восстановление Wan: TTS/Chatterbox сохранены, корректная схема видео";
        // A definitive 402/422 response proves GenAPI rejected the POST
        // *before* creating a task. Ambiguous timeouts are NOT recoverable.
        // For 402, one explicit user-confirmed retry is the hard maximum.
        int claimed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing',stage=?,error_message=NULL,
                       submitting_model=NULL,
                       provider_requests=CASE
                         WHEN submitting_model='wan-3'
                          AND error_message LIKE 'GenAPI wan-3 submission: GENAPI_HTTP_402 %'
                          AND error_message LIKE '%недостаточно средств%'
                         THEN jsonb_set(provider_requests,
                           '{__diag.wan402RetryCount}','"1"'::jsonb,true)
                         ELSE provider_requests
                       END,
                       updated_at=now()
                 WHERE job_id=? AND owner_uid=? AND room_id=? AND state='failed'
                   AND scene_assignment=?
                   AND (
                     submitting_model IS NULL
                     OR (
                       submitting_model='wan-3'
                       AND error_message LIKE 'GenAPI wan-3 submission: GENAPI_HTTP_422 image_url:%'
                       AND error_message LIKE '%video_urls:%'
                     )
                     OR (
                       submitting_model='wan-3'
                       AND error_message LIKE 'GenAPI wan-3 submission: GENAPI_HTTP_402 %'
                       AND error_message LIKE '%недостаточно средств%'
                       AND COALESCE(provider_requests->>'__diag.wan402RetryCount','0')='0'
                     )
                   )
                   AND provider_requests->>'character-mode'=?
                   AND provider_requests->>'__diag.videoModel'=?
                   AND provider_requests->>'tts'=?
                   AND provider_requests->>'chatterbox-speech'=?
                   AND NOT jsonb_exists(provider_requests,'wan-3')
                   AND NOT jsonb_exists(provider_requests,'lipsync')
                   AND source_camera_key IS NOT NULL
                   AND source_voice_key IS NOT NULL
                """,resumeStage,jobId,ownerUid,job.roomId,song?SONG_ASSIGNMENT:KEYBOARD_RAP_ASSIGNMENT,
                GAME_MODE,WAN_VIDEO_MODEL_ID,job.providerRequests.get("tts"),
                job.providerRequests.get("chatterbox-speech"));
        if(claimed!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_KEYBOARD_RECOVERY_ALREADY_CLAIMED");
        Job current=loadJobById(jobId);
        if(current==null)throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "NEURO_KEYBOARD_RECOVERY_CHECKPOINT_MISSING");
        byRoom.put(current.roomId,current);
        executor.execute(()->{
            try{
                // This resumes the original job, no new UUID, no new camera.
                // paidStage() consumes the recorded IDs before any new POST.
                process(current,objectStore.get(current.sourceCameraKey),current.cameraMime,
                        objectStore.get(current.sourceVoiceKey),current.voiceMime,
                        current.startSeconds);
            }catch(Exception error){
                if(error instanceof InterruptedException||Thread.currentThread().isInterrupted())return;
                current.state="failed";
                current.stage="Восстановление оплаченных этапов остановлено";
                current.error="NEURO_KEYBOARD_RECOVERY_SOURCE_OR_PROCESS_FAILURE: "+
                        error.getClass().getSimpleName();
                checkpoint(current);
                LOG.warn("Keyboard Wan original job recovery failed job={} cause={}",
                        jobId,error.getClass().getSimpleName());
            }
        });
        Map<String,Object> response=snapshot(current);
        response.put("recoveryStarted",true);
        response.put("recoveredFromDefinitiveWan422",schema422);
        response.put("recoveredFromDefinitiveWan402",billing402);
        return response;
    }

    private static final String CHARACTER_TASK = "kling-character";
    private static final String ACTING_TASK = "kling-omni";


    @Autowired
    public NeuroReplacementPilotService(ObjectMapper json) {
        this(json, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(25))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    NeuroReplacementPilotService(ObjectMapper json, HttpClient http) {
        this.json = json;
        this.http = http;
    }

    public synchronized Map<String, Object> start(String roomId, String ownerUid, boolean consented,
                                                   MultipartFile video, MultipartFile voice) {
        return start(roomId, ownerUid, consented, video, voice, 0);
    }

    public synchronized Map<String, Object> start(String roomId, String ownerUid, boolean consented,
                                                   MultipartFile video, MultipartFile voice, double windowStartSeconds) {
        return start(roomId, ownerUid, consented, video, voice, windowStartSeconds, null);
    }

    /** Dynamic scene for the owner/bot test. Null preserves paid legacy 15s jobs unchanged. */
    public synchronized Map<String, Object> start(String roomId, String ownerUid, boolean consented,
                                                   MultipartFile video, MultipartFile voice,
                                                   double windowStartSeconds, String assignment) {
        return start(roomId,ownerUid,consented,video,voice,windowStartSeconds,assignment,10);
    }

    public synchronized Map<String, Object> start(String roomId, String ownerUid, boolean consented,
                                                   MultipartFile video, MultipartFile voice,
                                                   double windowStartSeconds, String assignment,
                                                   int maxDurationSeconds) {
        NeuroScenePlan newScene = assignment == null || assignment.isBlank()
                ? null : roomId.startsWith(SONG_NATIVE_ROOM_PREFIX) && SONG_ASSIGNMENT.equals(assignment)
                ? songScene() : previewGameScene(assignment,maxDurationSeconds);
        if (!Double.isFinite(windowStartSeconds) || windowStartSeconds < 0 || windowStartSeconds > 25) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REFERENCE_WINDOW");
        }
        if (!enabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "NEURO_REPLACEMENT_DISABLED");
        if (!consented) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "EXPLICIT_IMAGE_VOICE_PAYMENT_CONSENT_REQUIRED");
        if (key == null || key.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GENAPI_API_KEY_NOT_CONFIGURED");
        Job existing = existingRoomJob(roomId);
        // One payment authorization per room, even after a failed/interrupted task.
        // Return the original checkpoint; never create a second billable job.
        if (existing != null) {
            if (!ownerUid.equals(existing.ownerUid)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
            }
            return snapshot(existing);
        }
        if (video == null || video.isEmpty() || video.getSize() > MAX_VIDEO_BYTES ||
                voice == null || voice.isEmpty() || voice.getSize() > MAX_VOICE_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_CAMERA_OR_VOICE_SAMPLE");
        }
        byte[] videoBytes;
        byte[] voiceBytes;
        try {
            videoBytes = video.getBytes();
            voiceBytes = voice.getBytes();
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "MEDIA_UPLOAD_FAILED");
        }
        String videoMime = video.getContentType() == null ? "" : video.getContentType().split(";")[0].trim();
        String voiceMime = voice.getContentType() == null ? "" : voice.getContentType().split(";")[0].trim();
        if (!(videoMime.equals("video/webm") || videoMime.equals("video/mp4")) ||
                !(voiceMime.equals("audio/webm") || voiceMime.equals("audio/mp4") ||
                        voiceMime.equals("audio/wav") || voiceMime.equals("audio/x-wav"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_MEDIARECORDER_FORMAT");
        }
        // Paid experiments must be downloadable after the game ends.
        // Fail free preflight rather than charging Kling when S3 is missing.
        if (jdbc == null || objectStore == null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_RESULT_ARCHIVE_NOT_CONFIGURED");
        }
        Job job = new Job(UUID.randomUUID().toString(), roomId, ownerUid);
        job.sceneAssignment = newScene == null ? null : newScene.assignment();
        if (newScene != null) {
            job.providerRequests.put("character-mode", GAME_MODE);
            job.providerRequests.put(JOB_VIDEO_MODEL_KEY,newVideoModelId());
            // Keep the player's exact entered text, before whitespace normalization.
            job.providerRequests.put("__diag.originalAssignment", assignment);
            job.providerRequests.put("__diag.maxDurationSeconds",
                    String.valueOf(maxDurationSeconds));
        }
        job.cameraMime=videoMime;
        job.voiceMime=voiceMime;
        job.startSeconds=windowStartSeconds;
        job.sourceCameraKey="neuro-replacements/"+ownerUid+"/"+job.id+"-input-camera"+
                (videoMime.equals("video/mp4")?".mp4":".webm");
        job.sourceVoiceKey="neuro-replacements/"+ownerUid+"/"+job.id+"-input-voice"+
                (voiceMime.contains("wav")?".wav":voiceMime.equals("audio/mp4")?".m4a":".webm");
        try {
            // Paid work MUST NOT start until both references have been archived.
            // Railway restarts can then recover the task using the same inputs.
            if (objectStore == null || !objectStore.configured()) {
                throw new IllegalStateException("NEURO_INPUT_ARCHIVE_NOT_CONFIGURED");
            }
            objectStore.put(job.sourceCameraKey, videoBytes, videoMime);
            objectStore.put(job.sourceVoiceKey, voiceBytes, voiceMime);
            persist(job);
        }
        catch (RuntimeException e) {
            LOG.error("Refusing paid work because durable task storage failed", e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "NEURO_JOB_STORAGE_UNAVAILABLE");
        }
        byRoom.put(roomId, job);
        executor.execute(() -> process(job, videoBytes, videoMime, voiceBytes, voiceMime, windowStartSeconds));
        return snapshot(job);
    }

    /**
     * Free idempotent archive of a newly recorded browser clip. An archived
     * reference is not a paid GenAPI/Kling job and NEVER queues process().
     */
    public synchronized Map<String,Object> archiveStudioReference(String ownerUid,
            String testId,MultipartFile video,MultipartFile voice) {
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_REFERENCE_ARCHIVE_NOT_CONFIGURED");
        if(testId==null || !testId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_FREE_REFERENCE_ID_INVALID");
        String room="hat-fac7edrecord"+testId.replace("-","");
        Job existing=existingRoomJob(room);
        if(existing!=null){
            if(!ownerUid.equals(existing.ownerUid) ||
                    !"true".equals(existing.providerRequests.get("reference-only")))
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "NEURO_FREE_REFERENCE_EXISTS_WITH_OTHER_OWNER_OR_TYPE");
            return snapshot(existing);
        }
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty()||
                video.getSize()>MAX_VIDEO_BYTES||voice.getSize()>MAX_VOICE_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_FREE_REFERENCE_MEDIA_MISSING");
        String vMime=video.getContentType(),aMime=voice.getContentType();
        if(!("video/webm".equals(vMime)||"video/mp4".equals(vMime)) ||
                !("audio/webm".equals(aMime)||"audio/mp4".equals(aMime)||
                "audio/wav".equals(aMime)||"audio/x-wav".equals(aMime)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_FREE_REFERENCE_UNSUPPORTED_MIME");
        try{
            MediaProbe v=probeMp4(video.getBytes());
            MediaProbe a=probeMp4(voice.getBytes());
            if(!v.video||!a.audio || (v.seconds>0&&v.seconds<11.5) ||
                    (a.seconds>0&&a.seconds<11.5))
                throw new IOException("NEURO_REFERENCE_SOURCE_INCOMPLETE");
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_FREE_REFERENCE_SOURCE_INVALID");
        }
        Job job=new Job(UUID.randomUUID().toString(),room,ownerUid);
        job.state="reference";
        job.stage="Исходная запись и голос бесплатно сохранены";
        job.providerRequests.put("reference-only","true");
        job.cameraMime=vMime;job.voiceMime=aMime;
        job.sourceCameraKey="neuro-replacements/"+ownerUid+"/"+job.id+
                ("video/mp4".equals(vMime)?"-input-camera.mp4":"-input-camera.webm");
        job.sourceVoiceKey="neuro-replacements/"+ownerUid+"/"+job.id+
                (aMime.contains("wav")?"-input-voice.wav":
                "audio/mp4".equals(aMime)?"-input-voice.m4a":"-input-voice.webm");
        try{
            objectStore.put(job.sourceCameraKey,video.getBytes(),vMime);
            objectStore.put(job.sourceVoiceKey,voice.getBytes(),aMime);
            persist(job);
            byRoom.put(room,job);
            return snapshot(job);
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_FREE_REFERENCE_ARCHIVE_WRITE_FAILED");
        }
    }

    /**
     * One NEW job for a previously archived recording. Never repurpose the
     * historical paid job or its provider IDs. Client-generated testId is the
     * at-most-once billing identity across refreshes/devices/instances.
     */
    public synchronized Map<String,Object> startVideoCharacterFromArchive(
            String ownerUid,String sourceJobId,String testId,double startSeconds,
            String assignment,boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_KLING_VIDEO_CHARACTER_PAYMENT_CONSENT_REQUIRED");
        if(key==null || key.isBlank() || !enabled)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GENAPI_KEY_OR_FEATURE_NOT_CONFIGURED");
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_CHARACTER_ARCHIVE_NOT_READY");
        if(testId==null || !testId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_TEST_ID_INVALID");
        if(!Double.isFinite(startSeconds)||startSeconds<0||startSeconds>22)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_START_SECONDS_INVALID");
        NeuroScenePlan scene=NeuroScenePlan.planForCharacter(assignment);
        String room="hat-fac7edcharacter"+testId.replace("-","");
        Job existing=existingRoomJob(room);
        if(existing!=null) {
            if(!ownerUid.equals(existing.ownerUid))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
            if(!GENAPI_REFERENCE_MODE.equals(existing.providerRequests.get("character-mode")))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_JOB_MODE_MISMATCH");
            return snapshot(existing);
        }
        Job archived=loadJobById(sourceJobId);
        if(archived==null || !ownerUid.equals(archived.ownerUid) ||
                archived.sourceCameraKey==null || archived.sourceVoiceKey==null ||
                archived.cameraMime==null || archived.voiceMime==null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_CHARACTER_SOURCE_CAMERA_VOICE_NOT_FOUND");
        Job newJob=new Job(UUID.randomUUID().toString(),room,ownerUid);
        newJob.sourceCameraKey=archived.sourceCameraKey;
        newJob.sourceVoiceKey=archived.sourceVoiceKey;
        newJob.cameraMime=archived.cameraMime;
        newJob.voiceMime=archived.voiceMime;
        newJob.sceneAssignment=scene.assignment();
        newJob.providerRequests.put("__diag.originalAssignment", assignment);
        newJob.startSeconds=startSeconds;
        newJob.providerRequests.put("character-mode",GENAPI_REFERENCE_MODE);
        newJob.stage="GenAPI O3: подготовка видеореференса внешности и голоса";
        persist(newJob); // Never a paid POST until durable job is committed.
        byRoom.put(room,newJob);
        executor.execute(()->{
            try {
                process(newJob,objectStore.get(newJob.sourceCameraKey),newJob.cameraMime,
                        objectStore.get(newJob.sourceVoiceKey),newJob.voiceMime,startSeconds);
            } catch(Exception e) {
                if(e instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                newJob.state="failed";
                newJob.error="NEURO_CHARACTER_ARCHIVED_INPUT_FAILED: "+e.getClass().getSimpleName();
                checkpoint(newJob);
            }
        });
        return snapshot(newJob);
    }

    /**
     * Reuse the SAME failed GenAPI reference job after the provider's
     * explicit HTTP 422 start_image_url validation rejection.
     * This prior POST was rejected before a GenAPI task ID was issued.
     * Never retry an ambiguous timeout, an existing paid video task ID,
     * or any other 422. The new POST requires separate informed consent.
     */
    public synchronized Map<String,Object> resumeVideoReferenceStartImage422(
            String ownerUid,String jobId,boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_GENAPI_KLING_PAYMENT_CONSENT_REQUIRED");
        if(!enabled||key==null||key.isBlank()||jdbc==null||
                objectStore==null||!objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GENAPI_OR_ARCHIVE_UNAVAILABLE");
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        boolean definiteRejection=job.error!=null &&
                job.error.contains("GENAPI_HTTP_422 start_image_url:");
        if(!GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode")) ||
                !"failed".equals(job.state)||!definiteRejection||
                !VIDEO_MODEL_ID.equals(job.submittingModel)||
                job.kling422Retries!=0||
                job.providerRequests.containsKey(VIDEO_MODEL_ID)||
                job.providerRequests.containsKey("lipsync")||
                job.sourceCameraKey==null||job.sourceVoiceKey==null||
                job.cameraMime==null||job.voiceMime==null||
                job.sceneAssignment==null||job.sceneAssignment.isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GENAPI_REFERENCE_422_RETRY_NOT_ELIGIBLE");
        // CAS across Railway instances and browser double-clicks. If the
        // provider rejected the parameters, no task ID exists to recover.
        int changed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',
                   stage='Повтор отклонённого GenAPI O3 с обязательным стартовым кадром',
                   error_message=NULL,submitting_model=NULL,
                   kling_422_retry_count=kling_422_retry_count+1
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND provider_requests->>'character-mode'='genapi-o3-video-identity-reference'
               AND error_message LIKE '%GENAPI_HTTP_422 start_image_url:%'
               AND submitting_model='kling-video-o3'
               AND kling_422_retry_count=0
               AND NOT jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
               AND source_camera_key IS NOT NULL
               AND source_voice_key IS NOT NULL
            """,jobId,ownerUid);
        if(changed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_GENAPI_REFERENCE_422_ALREADY_CLAIMED");
        job.kling422Retries=1;
        job.state="processing";
        job.stage="Повтор отклонённого GenAPI O3 с обязательным стартовым кадром";
        job.error=null;
        job.submittingModel=null;
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                process(job,objectStore.get(job.sourceCameraKey),job.cameraMime,
                        objectStore.get(job.sourceVoiceKey),job.voiceMime,job.startSeconds);
            }catch(Exception e){
                if(e instanceof InterruptedException||Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.error="NEURO_GENAPI_RETRY_SOURCE_UNAVAILABLE: "+
                        e.getClass().getSimpleName();
                job.stage="Не удалось возобновить отклонённый GenAPI O3";
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * A second, distinctly identified validation rejection on the SAME
     * archived job. The 1-Nov 422 FILE_ERROR is proven to be a public JPG
     * HTTP 401 while the MP4 was 200. The first retry count is exactly 1
     * (the earlier start_image_url omission), and no GenAPI task ID exists.
     * Before even claiming the retry, require TWO successful public GETs.
     * Only a separately confirmed ONE billable Kling POST may follow.
     */
    public synchronized Map<String,Object> resumeVideoReferenceMedia422(
            String ownerUid,String jobId,boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_GENAPI_NEW_KLING_PAYMENT_CONSENT_REQUIRED");
        if(!enabled||key==null||key.isBlank()||jdbc==null||
                objectStore==null||!objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_GENAPI_OR_ARCHIVE_UNAVAILABLE");
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode"))||
                !"failed".equals(job.state)||job.error==null||
                !job.error.contains("GENAPI_HTTP_422 Ошибка файла")||
                !VIDEO_MODEL_ID.equals(job.submittingModel)||
                job.kling422Retries!=1||job.sourceCameraKey==null||
                job.sourceVoiceKey==null||job.cameraMime==null||
                job.voiceMime==null||job.sceneAssignment==null||
                job.providerRequests.containsKey(VIDEO_MODEL_ID)||
                job.providerRequests.containsKey("lipsync"))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GENAPI_MEDIA_422_NOT_ELIGIBLE");
        Map<String,Object> free=inspectCharacterProviderMedia(ownerUid,jobId);
        if(!"BOTH_REFERENCES_DOWNLOADABLE_NO_PAID_POST".equals(free.get("check")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_GENAPI_MEDIA_FREE_PREFLIGHT_FAILED_"+
                    String.valueOf(free.getOrDefault("technicalReason","UNAVAILABLE"))
                            .replaceAll("[^A-Za-z0-9_-]","_"));
        int claimed=jdbc.update("""
            UPDATE neuro_replacement_job
               SET state='processing',
                   stage='Продолжение отклонённого GenAPI: оба файла проверены бесплатно',
                   error_message=NULL,submitting_model=NULL,
                   kling_422_retry_count=kling_422_retry_count+1
             WHERE job_id=? AND owner_uid=? AND state='failed'
               AND provider_requests->>'character-mode'='genapi-o3-video-identity-reference'
               AND error_message LIKE '%GENAPI_HTTP_422 Ошибка файла%'
               AND submitting_model='kling-video-o3'
               AND kling_422_retry_count=1
               AND NOT jsonb_exists(provider_requests,'kling-video-o3')
               AND NOT jsonb_exists(provider_requests,'lipsync')
               AND source_camera_key IS NOT NULL
               AND source_voice_key IS NOT NULL
            """,jobId,ownerUid);
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_GENAPI_MEDIA_422_ALREADY_CLAIMED");
        job.kling422Retries=2;
        job.state="processing";
        job.stage="Продолжение отклонённого GenAPI: оба файла проверены бесплатно";
        job.error=null;
        job.submittingModel=null;
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{
                process(job,objectStore.get(job.sourceCameraKey),job.cameraMime,
                        objectStore.get(job.sourceVoiceKey),job.voiceMime,job.startSeconds);
            }catch(Exception e){
                if(e instanceof InterruptedException||Thread.currentThread().isInterrupted())return;
                job.state="failed";
                job.error="NEURO_GENAPI_MEDIA_RETRY_SOURCE_UNAVAILABLE";
                job.stage="Ошибка восстановления после проверки файлов";
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    /**
     * Recording studio in /neuro-replacement/: no room, match or bots.
     * testId is the client-generated stable UUID and makes double submits
     * idempotent across refreshes and Railway instances. Each new recording
     * has a new testId; old paid jobs are never overwritten.
     */
    public Map<String,Object> startStudio(String ownerUid,String testId,boolean consented,
                                          MultipartFile video,MultipartFile voice,
                                          String assignment) {
        if(testId==null || !testId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_STUDIO_TEST_ID_INVALID");
        }
        if(assignment==null || assignment.isBlank()){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_STUDIO_ASSIGNMENT_REQUIRED");
        }
        // This room ID is a billing idempotency key, never a real game room.
        String roomId="hat-fac7ed"+testId.replace("-","").substring(0,10);
        if(consented) {
            // Refuse truncated camera/mic samples BEFORE ordering TTS/voice/video.
            if(video==null || voice==null || video.isEmpty() || voice.isEmpty() ||
                    video.getSize()>MAX_VIDEO_BYTES || voice.getSize()>MAX_VOICE_BYTES) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "NEURO_STUDIO_MEDIA_MISSING_OR_TOO_LARGE");
            }
            try {
                MediaProbe camera=probeMp4(video.getBytes());
                MediaProbe microphone=probeMp4(voice.getBytes());
                if(!camera.video || !camera.audio || !microphone.audio ||
                        // Browser WebM/MediaRecorder may omit duration metadata.
                        // Accept that unknown case; the browser timer enforces 12s.
                        camera.seconds>0 && (camera.seconds<11.5 || camera.seconds>31) ||
                        microphone.seconds>0 && (microphone.seconds<11.5 || microphone.seconds>31)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "NEURO_STUDIO_RECORD_AT_LEAST_12_SECONDS_WITH_VOICE");
                }
            } catch(ResponseStatusException failure) {
                throw failure;
            } catch(Exception invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "NEURO_STUDIO_CAMERA_OR_MIC_DECODE_FAILED");
            }
        }
        return start(roomId,ownerUid,consented,video,voice,0,assignment);
    }


    /** Read-only quote and fixed scenario; no provider POST. */
    public Map<String,Object> uploadConfig() {
        NeuroScenePlan plan=NeuroScenePlan.plan(UPLOAD_ASSIGNMENT);
        String model=newVideoModelId();
        double videoRate=WAN_VIDEO_MODEL_ID.equals(model)?25.0:84.0;
        return Map.of("assignment",plan.assignment(),"spokenText",plan.spokenText(),
                "durationSeconds",plan.durationSeconds(),"maximumSourceBytes",MAX_VIDEO_BYTES,
                "priceEstimateRoubles",(int)Math.ceil(plan.durationSeconds()*(videoRate+200.0/60)+20),
                "priceIsEstimate",true,"readiness",readiness(),
                "videoModel",model,"videoResolution",
                WAN_VIDEO_MODEL_ID.equals(model)?"720p":"Kling O3 Pro",
                "providerReady",enabled && key!=null && !key.isBlank());
    }

    /** Resolve client UUID if the paid POST response was lost. */
    public Map<String,Object> uploadByTestId(String ownerUid,String testId) {
        if(testId==null||!testId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_UPLOAD_TEST_ID_INVALID");
        Job job=existingRoomJob("hat-fac7edupload"+testId.replace("-",""));
        if(job==null||!ownerUid.equals(job.ownerUid)||
                !UPLOAD_MODE.equals(job.providerRequests.get("character-mode")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_UPLOAD_JOB_NOT_FOUND");
        return snapshot(job);
    }

    /**
     * Resume ONLY the already-authorized one-video pipeline after our
     * artificial 30-minute wait timed out. GenAPI may still be processing
     * the paid Kling ID, and a timeout is not a provider failure.
     *
     * Never repeat the Kling POST. First FREE GET that saved provider ID.
     * Claim the failed DB row atomically only when GenAPI says success;
     * this prevents browser refresh, multiple tabs, or Railway replicas
     * from making two TTS/Chatterbox/LipSync submissions.
     *
     * The owner's first explicit consent for the full pipeline is recorded
     * by UPLOAD_MODE; callers cannot use this to revive arbitrary paid jobs.
     */
    public synchronized Map<String,Object> resumeTimedOutUpload(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid)||
                !UPLOAD_MODE.equals(job.providerRequests.get("character-mode")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_UPLOAD_JOB_NOT_FOUND");
        if("ready".equals(job.state)||"processing".equals(job.state)||
                "queued".equals(job.state))return snapshot(job);
        String videoModel=videoModelFor(job);
        String klingId=job.providerRequests.get(videoModel);
        if(!"failed".equals(job.state) || job.error==null ||
                !job.error.startsWith("GenAPI "+videoModel+" timeout") ||
                klingId==null||!klingId.matches("[A-Za-z0-9_-]{1,100}") ||
                job.submittingModel!=null ||
                job.sourceCameraKey==null||job.sourceVoiceKey==null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_UPLOAD_RESUME_ONLY_SAVED_KLING_TIMEOUT");
        if(jdbc==null||objectStore==null||!objectStore.configured()||
                key==null||key.isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_UPLOAD_RECOVERY_NOT_READY");
        try {
            JsonNode provider=send(baseRequest(GENAPI.resolve("request/get/"+klingId))
                    .GET().build()); // free GET only; no paid Kling submission
            String status=provider.path("status").asText("").toLowerCase(java.util.Locale.ROOT);
            if(!"success".equals(status)&&!"completed".equals(status)){
                Map<String,Object> waiting=snapshot(job);
                waiting.put("providerStatus",status);
                waiting.put("recoveryStarted",false);
                return waiting;
            }
            // Never resume the pipeline if no valid trusted result is present.
            JsonNode result=provider.path("result");
            String url=result.isArray()&&!result.isEmpty()
                    ? result.get(0).asText(""):result.asText("");
            validatedResultUri(url);
            int claimed=jdbc.update("""
                UPDATE neuro_replacement_job
                   SET state='processing',stage='GenAPI видео завершено: восстанавливаю исходный оплаченный запуск',
                       error_message=NULL,updated_at=now()
                 WHERE job_id=? AND owner_uid=? AND state='failed'
                   AND error_message LIKE ?
                   AND jsonb_extract_path_text(provider_requests, ?) = ?
                   AND provider_requests->>'character-mode'=?
                   AND submitting_model IS NULL
                """,jobId,ownerUid,"GenAPI "+videoModel+" timeout%",videoModel,klingId,UPLOAD_MODE);
            Job current=loadJobById(jobId);
            if(claimed!=1) return snapshot(current==null?job:current);
            if(current==null)throw new IOException("NEURO_RESUME_CHECKPOINT_LOST");
            byRoom.put(current.roomId,current);
            executor.execute(()->{
                try {
                    process(current,objectStore.get(current.sourceCameraKey),current.cameraMime,
                            objectStore.get(current.sourceVoiceKey),current.voiceMime,
                            current.startSeconds);
                }catch(Exception e){
                    current.state="failed";
                    current.stage="Не удалось восстановить исходный архив";
                    current.error="NEURO_RESUME_INPUT_UNAVAILABLE";
                    checkpoint(current);
                }
            });
            Map<String,Object> response=snapshot(current);
            response.put("recoveryStarted",true);
            return response;
        }catch(ResponseStatusException error){throw error;}
        catch(Exception failure){
            LOG.warn("Free provider recovery check failed job={} type={}",
                    jobId,failure.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "NEURO_UPLOAD_PROVIDER_RECOVERY_CHECK_FAILED");
        }
    }

    /**
     * Single recorded MP4/WebM (20-30 sec) is BOTH voice and identity
     * reference. Archive before paid GenAPI calls. Stable client testId
     * prevents duplicate billing after refresh, double click or timeout.
     */
    public synchronized Map<String,Object> startUploadedVideo(
            String ownerUid,String testId,boolean consented,MultipartFile video) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "NEURO_UPLOAD_IMAGE_VOICE_PAYMENT_CONSENT_REQUIRED");
        if(testId==null||!testId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_UPLOAD_TEST_ID_INVALID");
        String roomId="hat-fac7edupload"+testId.replace("-","");
        Job old=existingRoomJob(roomId);
        if(old!=null){
            if(!ownerUid.equals(old.ownerUid)||
                    !UPLOAD_MODE.equals(old.providerRequests.get("character-mode")))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_UPLOAD_JOB_CONFLICT");
            return snapshot(old); // never re-submit paid stages
        }
        if(!enabled||key==null||key.isBlank()||jdbc==null||
                objectStore==null||!objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_UPLOAD_PROVIDER_OR_ARCHIVE_NOT_READY");
        if(video==null||video.isEmpty()||video.getSize()>MAX_VIDEO_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_UPLOAD_SOURCE_TOO_LARGE");
        String mime=video.getContentType()==null?"":video.getContentType().split(";")[0].trim();
        if(!("video/mp4".equals(mime)||"video/webm".equals(mime)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_UPLOAD_MP4_OR_WEBM_REQUIRED");
        byte[] camera,voice;
        try{
            camera=video.getBytes();
            MediaProbe info=probeMp4(camera);
            if(!info.video||!info.audio||!Double.isFinite(info.seconds)||
                    info.seconds<20||info.seconds>30.5)
                throw new IOException("NEURO_UPLOAD_NEEDS_20_TO_30_SECONDS_WITH_SPEECH");
            // FREE extraction of the exact person's voice from uploaded video.
            voice=transcodeMedia(camera,"video/mp4".equals(mime)?"mp4":"webm",
                    "wav",false,0);
            if(voice.length<25000||voice.length>MAX_VOICE_BYTES||
                    !probeMp4(voice).audio)throw new IOException("NEURO_UPLOAD_NO_VOICE");
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "NEURO_UPLOAD_MEDIA_PREFLIGHT_FAILED_NO_CHARGE");
        }
        NeuroScenePlan scene=NeuroScenePlan.plan(UPLOAD_ASSIGNMENT);
        requireGenApiVisualPromptWithinLimit(scene);
        if(scene.durationSeconds()>10)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "NEURO_UPLOAD_SCENE_EXCEEDS_TEN_SECONDS");
        Job job=new Job(UUID.randomUUID().toString(),roomId,ownerUid);
        job.sceneAssignment=scene.assignment();
        job.providerRequests.put("__diag.originalAssignment", UPLOAD_ASSIGNMENT);
        job.cameraMime=mime;job.voiceMime="audio/wav";job.startSeconds=0;
        job.providerRequests.put("character-mode",UPLOAD_MODE);
        job.providerRequests.put(JOB_VIDEO_MODEL_KEY,newVideoModelId());
        String prefix="neuro-replacements/"+ownerUid+"/"+job.id;
        job.sourceCameraKey=prefix+("video/mp4".equals(mime)?"-input.mp4":"-input.webm");
        job.sourceVoiceKey=prefix+"-voice.wav";
        job.stage="Исходный 25-секундный образец проверен. Подготовка GenAPI.";
        try{
            objectStore.put(job.sourceCameraKey,camera,mime);
            objectStore.put(job.sourceVoiceKey,voice,"audio/wav");
            persist(job);
        }catch(Exception e){
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_UPLOAD_ARCHIVE_FAILED_NO_CHARGE");
        }
        byRoom.put(roomId,job);
        executor.execute(()->process(job,camera,mime,voice,"audio/wav",0));
        return snapshot(job);
    }

    public Map<String,Object> statusByJob(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        return snapshot(job);
    }

    public Map<String, Object> status(String roomId, String ownerUid, String jobId) {
        return snapshot(find(roomId, ownerUid, jobId));
    }

    public byte[] video(String roomId, String ownerUid, String jobId) {
        Job job = find(roomId, ownerUid, jobId);
        if (!"ready".equals(job.state) || (job.finalVideo == null && job.finalVideoKey == null)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "NEURO_REPLACEMENT_NOT_READY");
        }
        try {
            if (job.finalVideoKey != null && objectStore != null && objectStore.configured()) {
                if(gamePhotoMode(job)){
                    synchronized(recentClips){
                        byte[] cached=recentClips.get(job.finalVideoKey);
                        if(cached!=null)return cached;
                    }
                    byte[] media=objectStore.get(job.finalVideoKey);
                    rememberClip(job.finalVideoKey,media);
                    return media;
                }
                return objectStore.get(job.finalVideoKey);
            }
            return download(job.finalVideo, MAX_RESULT_BYTES);
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "NEURO_REPLACEMENT_DOWNLOAD_FAILED");
        }
    }

    private Job find(String roomId, String ownerUid, String jobId) {
        // Resolve from the durable checkpoint first. Cached room jobs may be
        // stale on this Railway instance while another worker progresses.
        Job job = findOwnerJob(ownerUid, jobId);
        if (job == null) job = existingRoomJob(roomId);
        if (job == null || !job.id.equals(jobId) ||
                !job.roomId.equals(roomId) || !job.ownerUid.equals(ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "NEURO_REPLACEMENT_JOB_NOT_FOUND");
        }
        return job;
    }

    private Map<String, Object> snapshot(Job job) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobId", job.id);
        result.put("status", job.state);
        result.put("stage", job.stage);
        result.put("ready", "ready".equals(job.state));
        result.put("durationSeconds", job.sceneAssignment == null ? VIDEO_DURATION_SECONDS
                : plannedSceneForJob(job).durationSeconds());
        // Owner-only metadata for the history/video archive: an exact account of
        // what was ordered. Older paid 15s jobs remain identifiable, not rewritten.
        result.put("sceneAssignment", job.sceneAssignment);
        result.put("originalAssignment",
                job.providerRequests.getOrDefault("__diag.originalAssignment",job.sceneAssignment));
        result.put("effectiveAssignment", job.sceneAssignment);
        result.put("kling422RetryCount", job.kling422Retries);
        result.put("videoModel",videoModelFor(job));
        result.put("noLipSync",keyboardGpuMode(job)||nativeMode(job));
        result.put("nativeAudioReference",nativeMode(job));
        result.put("clientMatte",nativeMode(job));
        if(nativeMode(job))result.put("nativeScenario",photoNativeMode(job)?"photo":songNativeMode(job)?"song":"keyboard");
        if(photoNativeMode(job)){result.put("referenceType","images");result.put("wanReferenceSeconds",0);result.put("imageReferenceCount",3);}
        if(nativeSongTempoRecoveryEligible(job,job.ownerUid)){
            result.put("nativeTempoResumeAvailable",true);
            result.put("nativeTempoResumeWanEstimateRoubles",photoNativeMode(job)?250:500);
            result.put("nativeTempoResumeChatterboxNeeded",!job.providerRequests.containsKey("chatterbox-speech"));
        }
        if(songMode(job)){result.put("songLocalMatte",true);result.put("wanReferenceSeconds",5);}
        result.put("serverMatte",keyboardGpuMode(job)
                ? job.providerRequests.getOrDefault("__diag.serverMatte","waiting-for-wan")
                : "not-applicable");
        result.put("serverMatteReady",keyboardGpuMode(job)
                && "ready".equals(job.providerRequests.get("__diag.serverMatte")));
        // A media-preflight HTTP 502 may precede Wan creation. Only a
        // persisted final MP4 can ever be submitted to background removal.
        result.put("wanMp4Saved",keyboardGpuMode(job)
                && job.finalVideoKey!=null && !job.finalVideoKey.isBlank());
        result.put("originalAvailable",job.sourceCameraKey!=null && !job.sourceCameraKey.isBlank());
        // Both saved camera and separate microphone are needed for the 8s
        // video-character sample. No raw S3 keys are exposed to the client.
        result.put("characterSourceAvailable",job.sourceCameraKey!=null &&
                !job.sourceCameraKey.isBlank() && job.sourceVoiceKey!=null &&
                !job.sourceVoiceKey.isBlank());
        result.put("originalMime",job.cameraMime);

        result.put("characterMode",isCharacterWorkflow(job));
        result.put("characterProvider",WAN_VIDEO_MODEL_ID.equals(videoModelFor(job))
                ? "GenAPI Wan 3.0 reference-to-video 720p" :
                (GENAPI_REFERENCE_MODE.equals(
                job.providerRequests.get("character-mode")) ||
                GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
                UPLOAD_MODE.equals(job.providerRequests.get("character-mode")))?"GenAPI O3 reference-to-video":
                CHARACTER_MODE.equals(job.providerRequests.get("character-mode"))?
                "Official Kling video element":"legacy");
        result.put("sceneType",job.roomId.startsWith("hat-fac7ed") ? "studio" :
                job.sceneAssignment == null ? "legacy-pilot" : "custom");
        if (job.sceneAssignment != null) {
            NeuroScenePlan scene = plannedSceneForJob(job);
            result.put("spokenText", scene.spokenText());
            result.put("backgroundLocked", scene.videoPrompt().contains("BACKGROUND LOCK"));
            result.put("speechStyle",scene.speechStyle());
            String original=job.providerRequests.getOrDefault("__diag.originalAssignment",
                    job.sceneAssignment);
            boolean compressed=scene.videoPrompt().contains("The brief exceeds the time available:");
            result.put("assignmentAdjusted",compressed || !java.util.Objects.equals(original,scene.assignment()));
            result.put("promptAdaptation",compressed
                    ? "Secondary gestures are deprioritized to fit duration; full dialogue retained."
                    : java.util.Objects.equals(original,scene.assignment())
                    ? "No textual simplification; provider instructions add identity and timing."
                    : "Whitespace normalized; provider instructions add identity and timing.");
            result.put("providerPrompt",job.providerRequests.getOrDefault("__diag.providerPrompt",
                    GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
                    UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
                    GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode"))
                    ? buildGenApiVisualPrompt(scene) : scene.videoPrompt()));
            result.put("providerPromptChars",
                    ((String)result.get("providerPrompt")).length());
            if(GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
                    UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
                    GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode")))
                result.put("providerPromptLimit",MAX_GENAPI_VISUAL_PROMPT_CHARS);
        }
        // Expose provider IDs to the authenticated owner while still processing.
        // They can recover the paid work in GenAPI if Railway restarts.
        Map<String,String> publicIds=new LinkedHashMap<>();
        job.providerRequests.forEach((name,id)->{
            if(!name.startsWith("__diag."))publicIds.put(name,id);
        });
        result.put("providerRequests", publicIds);
        result.put("voiceRescuePhase",job.providerRequests.getOrDefault(VOICE_RESCUE_PHASE,""));
        result.put("timeline", timeline(job));
        if (job.error != null) {
            result.put("error", job.error);
        }
        return result;
    }

    /** Owner-only exact 7.5-second identity video sent as Kling element.
     * Unlike /original this is the actual prepared O3 MP4. No provider POST.
     */
    public byte[] identityReferenceClip(String ownerUid, String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!(GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
             UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
             GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode"))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_VIDEO_REFERENCE_NOT_AVAILABLE");
        String keyPath="neuro-replacements/"+ownerUid+"/"+jobId+"-kling-reference.mp4";
        try {
            byte[] bytes=objectStore.get(keyPath);
            verifyKlingElementReference(bytes,keyboardGpuMode(job)||nativeMode(job),songMode(job));
            return bytes;
        } catch(Exception exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_REFERENCE_CLIP_NOT_YET_READY");
        }
    }

    /** Archived starting frame actually used by GenAPI O3, when this job uses one. */
    public byte[] identityStartFrame(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!(GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
             UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
             GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode"))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_START_IMAGE_NOT_APPLICABLE");
        try {
            byte[] image=objectStore.get(preparedSample(job.sourceCameraKey)?job.sourceCameraKey+"-photo-0-kling-still.jpg":
                    "neuro-replacements/"+ownerUid+"/"+jobId+"-kling-still.jpg");
            if(image==null || image.length<2048 || (image[0]&255)!=0xff ||
               (image[1]&255)!=0xd8)
                throw new IOException("INVALID_JPEG");
            return image;
        }catch(Exception error){
            throw new ResponseStatusException(HttpStatus.CONFLICT,"NEURO_START_IMAGE_NOT_YET_READY");
        }
    }

    /** Downloadable owner-only diagnostic: timestamps, stage IDs/costs, exact
     * plan and media links. Read-only GET to GenAPI; never a paid POST. Raw
     * signed URLs and bearer tokens are intentionally excluded.
     */
    public Map<String,Object> diagnosticReport(String ownerUid,String jobId){
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        Map<String,Object> report=new LinkedHashMap<>();
        report.put("reportFormat","hot-hat-neuro-diagnostics-v2");
        report.put("generatedAt",java.time.Instant.now().toString());
        report.put("job",snapshot(job));
        report.put("roomId",job.roomId);
        report.put("timeEvents",timeline(job));
        report.put("originalAssignment",job.providerRequests.getOrDefault("__diag.originalAssignment",job.sceneAssignment));
        report.put("effectiveAssignment",job.sceneAssignment);
        report.put("selectedWindowStartSeconds",job.startSeconds);
        report.put("sourceCameraMime",job.cameraMime);
        report.put("sourceVoiceMime",job.voiceMime);
        report.put("errorMessage",job.error);
        report.put("submittingModelAtCheckpoint",job.submittingModel);
        report.put("kling422RetryCount",job.kling422Retries);
        report.put("currentStage",job.stage);
        report.put("currentStatus",job.state);
        report.put("checkpointEventsCount",timeline(job).size());
        Map<String,Object> archivedMedia=new LinkedHashMap<>();
        archivedMedia.put("originalCameraArchived",job.sourceCameraKey!=null);
        archivedMedia.put("originalVoiceArchived",job.sourceVoiceKey!=null);
        archivedMedia.put("finalVideoArchived",job.finalVideoKey!=null);
        archivedMedia.put("providerVideoRequestRecorded",job.providerRequests.containsKey(videoModelFor(job)));
        archivedMedia.put("startingFrameExpected",GAME_MODE.equals(job.providerRequests.get("character-mode")) ||
                UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
                GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode")));
        report.put("mediaChecks",archivedMedia);
        Map<String,Object> submissionTrace=new LinkedHashMap<>();
        job.providerRequests.forEach((name,value)->{
            if(name.startsWith("__diag.providerState.") || name.startsWith("__diag.providerAt.") ||
               name.startsWith("__diag.providerSubmittedAt.")) submissionTrace.put(name,value);
        });
        report.put("providerLifecycle",submissionTrace);
        if(job.sceneAssignment!=null){
            NeuroScenePlan scene=plannedSceneForJob(job);
            report.put("providerPrompt",job.providerRequests.getOrDefault("__diag.providerPrompt",
                    buildGenApiVisualPrompt(scene)));
            report.put("providerPromptChars",
                    ((String)report.get("providerPrompt")).length());
            report.put("providerPromptLimit",MAX_GENAPI_VISUAL_PROMPT_CHARS);
            report.put("assignmentAdjusted",snapshot(job).get("assignmentAdjusted"));
            report.put("promptAdaptation",snapshot(job).get("promptAdaptation"));
            report.put("durationSeconds",scene.durationSeconds());
            report.put("speechStartSeconds",scene.speechStartSeconds());
            report.put("spokenText",scene.spokenText());
            report.put("speechStyle",scene.speechStyle());
        }
        String base="/api/v2/admin/neuro-replacements/"+job.id;
        report.put("mediaEndpoints",Map.of("original",base+"/original",
                "identityReference",base+"/reference-clip",
                "startingFrame",base+"/starting-frame",
                "paidKling",base+"/paid-kling","finalVideo",base+"/video"));
        report.put("mediaInputArchived",job.sourceCameraKey!=null &&
                job.sourceVoiceKey!=null);
        Map<String,Object> provider;
        try {
            provider=inspectProvider(ownerUid,jobId);
        } catch(Exception unavailable) {
            // Never lose the diagnostic report merely because GenAPI status
            // GET is unavailable, times out or temporarily returns an error.
            provider=Map.of("check","GENAPI_LIVE_STATUS_UNAVAILABLE",
                    "reason",unavailable.getClass().getSimpleName(),
                    "savedRequestIds",snapshot(job).get("providerRequests"));
        }
        report.put("genApi",provider);
        double total=0.0;int chargedStages=0;
        Object stageMap=provider.get("providerRequests");
        if(stageMap instanceof Map<?,?> stages){
            for(Object stage:stages.values()){
                if(stage instanceof Map<?,?> detail && detail.get("cost") instanceof Number number){
                    total+=number.doubleValue();chargedStages++;
                }
            }
        }
        report.put("confirmedStageCosts",chargedStages);
        report.put("providerReportedCostRub",chargedStages==4?Math.round(total*100.0)/100.0:null);
        report.put("warning","Costs show only GenAPI GET values; null means unknown. "+
                "Provider progress is not proof of completed video. "+
                "No new paid generation was submitted by this report.");
        return report;
    }

    /** Exact official Kling endpoints, never forward an arbitrary provider URL. */
    private JsonNode klingRequest(String method,String path,Object payload) throws Exception {
        if(klingApiKey==null||klingApiKey.isBlank())
            throw new IOException("NEURO_KLING_OFFICIAL_KEY_MISSING");
        HttpRequest.Builder request=HttpRequest.newBuilder(
                KLING_API.resolve(path)).timeout(Duration.ofSeconds(55))
                .header("Authorization","Bearer "+klingApiKey)
                .header("Content-Type","application/json");
        request.method(method,"GET".equals(method)?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)));
        HttpResponse<String> response=http.send(request.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if(response.statusCode()!=200)
            throw new IOException("KLING_HTTP_"+response.statusCode());
        JsonNode node=json.readTree(response.body());
        if(node.path("code").asInt(-1)!=0)
            throw new IOException("KLING_API_REJECTED_CODE_"+node.path("code").asText());
        return node.path("data");
    }

    /** Idempotent external submission with ambiguous POST never repeated. */
    private String klingPaidStage(Job job,String stage,String path,Object params) throws Exception {
        String id=job.providerRequests.get(stage);
        if(id!=null && !id.isBlank())return id;
        if(job.submittingModel!=null)
            throw new IOException("NEURO_AMBIGUOUS_PAID_POST_DO_NOT_REPEAT_"+stage);
        job.submittingModel=stage;
        persist(job); // STOP if database failed before a remotely billable POST.
        JsonNode data=klingRequest("POST",path,params);
        id=data.path("task_id").asText();
        if(id.isBlank())throw new IOException("KLING_TASK_ID_NOT_RETURNED_DO_NOT_REPEAT");
        job.providerRequests.put(stage,id);
        job.submittingModel=null;
        persist(job); // An incomplete checkpoint must never invite resubmission.
        return id;
    }

    /** GET only after saved request ID, also survives worker/deployment restarts. */
    private JsonNode awaitKling(String path,String taskId,boolean element) throws Exception {
        if(taskId==null || !taskId.matches("[A-Za-z0-9_-]{6,120}"))
            throw new IOException("KLING_TASK_ID_INVALID");
        for(int n=0;n<160;n++){
            JsonNode data=klingRequest("GET",path+"/"+taskId,null);
            String state=data.path("task_status").asText();
            if("succeed".equals(state))return data;
            if("failed".equals(state))throw new IOException(
                    "KLING_"+(element?"CHARACTER":"VIDEO")+"_FAILED "+
                            data.path("task_status_msg").asText().replaceAll("[\\r\\n]"," "));
            if(!"submitted".equals(state) && !"processing".equals(state))
                throw new IOException("KLING_UNKNOWN_TASK_STATUS_"+state);
            Thread.sleep(5000);
        }
        // Existing ID persists. A deploy will resume via GET; never POST twice.
        throw new IOException("KLING_TASK_POLL_TIMEOUT_RESUME_EXISTING_ID");
    }

    private Map<String,Object> klingVideoCharacterFields(String referenceUrl,String id) {
        if(!referenceUrl.startsWith("https://")||!referenceUrl.contains("/input.mp4"))
            throw new IllegalArgumentException("NEURO_CHARACTER_REFERENCE_URL_INVALID");
        return Map.of(
                "element_name","Hat"+id.replace("-","").substring(0,13),
                "element_description","Same real adult webcam speaker, consistent face and voice",
                "reference_type","video_refer",
                "element_video_list",Map.of("refer_videos",List.of(Map.of("video_url",referenceUrl))),
                "external_task_id","character-"+id
        );
    }

    private Map<String,Object> klingOmniCharacterFields(long elementId,String roomUrl,
                                                         NeuroScenePlan scene,String id) {
        if(elementId<=0||roomUrl==null||!roomUrl.startsWith("https://"))
            throw new IllegalArgumentException("NEURO_CHARACTER_ELEMENT_OR_ROOM_INVALID");
        String prompt=scene.videoPrompt()
                .replace("@Video1","<<<element_1>>>")
                .replace("Use <<<element_1>>> only","Use <<<element_1>>> only")
                + " <<<element_1>>> is the ACTOR. <<<image_1>>> is the exact locked webcam ROOM."+
                  " Brand-new movements, gestures and expressions. Never replay reference actions.";
        return Map.of(
                "model_name","kling-v3-omni",
                "prompt",prompt,
                "image_list",List.of(Map.of("image_url",roomUrl)),
                "element_list",List.of(Map.of("element_id",elementId)),
                "mode","pro",
                "sound","off",
                "multi_shot",false,
                "duration",String.valueOf(scene.durationSeconds()),
                "aspect_ratio","16:9",
                "external_task_id","acting-"+id
        );
    }

    private String completedKlingVideoUrl(JsonNode data) throws Exception {
        JsonNode videos=data.path("task_result").path("videos");
        if(!videos.isArray()||videos.isEmpty())
            throw new IOException("KLING_VIDEO_RESULT_MISSING");
        String url=videos.path(0).path("url").asText();
        validatedKlingResultUri(url);
        return url;
    }

    /** Official Kling result origins only; never treat an arbitrary URL as safe. */
    private URI validatedKlingResultUri(String url) throws IOException {
        try {
            URI uri=URI.create(url);
            String host=uri.getHost()==null?"":uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean trusted=host.equals("klingai.com")||host.endsWith(".klingai.com")||
                    host.equals("kechuangai.com")||host.endsWith(".kechuangai.com")||
                    host.equals("klingai.cn")||host.endsWith(".klingai.cn")||
                    host.equals("ksyun.com")||host.endsWith(".ksyun.com");
            if(!"https".equals(uri.getScheme())||!trusted||
                    uri.getRawUserInfo()!=null||uri.getPort()!=-1)
                throw new IllegalArgumentException();
            return uri;
        }catch(RuntimeException e){
            throw new IOException("UNTRUSTED_KLING_RESULT_ORIGIN");
        }
    }

    private byte[] downloadKling(String url) throws Exception {
        HttpRequest req=HttpRequest.newBuilder(validatedKlingResultUri(url))
                .timeout(Duration.ofSeconds(90)).GET().build();
        HttpResponse<byte[]> resp=http.send(req,HttpResponse.BodyHandlers.ofByteArray());
        if(resp.statusCode()!=200 || resp.body()==null ||
                resp.body().length<512 || resp.body().length>MAX_RESULT_BYTES)
            throw new IOException("KLING_MP4_DOWNLOAD_FAILED");
        return resp.body();
    }

    /**
     * GenAPI-only 3rd variant: video is a VISUAL identity reference, never
     * a moving target to edit/imitate. Unlike official Kling advanced custom
     * elements, this does NOT create a persistent element_id.
     *
     * All spending uses the one already configured GENAPI_API_KEY. Video is
     * a separate paid O3 request with a durable GenAPI ID; after owner
     * visual review the existing saved TTS, voice transfer and Lip Sync
     * pipeline completes the result. Explicit approval is mandatory.
     */
    private record NeuroVoiceReady(String audioUrl,double tempo,byte[] verifiedGameAudio) {}

    // Studio jobs use a synthetic room ID. Resolve the real room and game through
    // the order and verify the requester, target sample and WAV together.
    private List<String> comparisonKeys(String order,String requester,String waveKey){
        return jdbc.queryForList("""
            SELECT r.object_key FROM neuro_game_order o
             JOIN neuro_game_reference t ON t.room_id=o.room_id AND t.game_number=o.game_number
                AND t.player_uid=o.target_uid AND t.object_key=o.reference_key
             JOIN neuro_game_reference r ON r.room_id=o.room_id AND r.game_number=o.game_number
                AND r.player_uid=o.requester_uid
             WHERE o.id=? AND o.requester_uid=? AND o.target_uid<>o.requester_uid
               AND (o.reference_key||'-voice.wav')=? AND r.object_key<>o.reference_key
               AND r.object_key LIKE 'neuro-replacements/game-samples/%'
            """,String.class,order,requester,waveKey);
    }

    private byte[] gameVoiceInput(Job job,byte[] target){
        if(jdbc==null||objectStore==null||!gamePhotoMode(job))return target;
        try {
            var keys=comparisonKeys(job.id,job.ownerUid,job.sourceVoiceKey);
            if(keys.size()==1){
                byte[] clean=GameVoiceBand.isolated(target,objectStore.get(keys.get(0)+"-voice.wav"));
                LOG.info("NEURO_VOICE_INPUT job={} filtered={} guide={}",job.id,clean!=target,GameVoiceBand.guide(clean));
                return clean;
            }
        }catch(Exception e){
            LOG.warn("Voice overlap check skipped job={} reason={}",job.id,e.getClass().getSimpleName());
        }
        return target;
    }

    /**
     * Order cheap TTS/voice FIRST and verify both audio durations BEFORE
     * submitting paid Kling for game/upload. Paid IDs are reused via GET;
     * this helper cannot resubmit a stage whose ID is already persisted.
     *
     * A 42s Chatterbox result for 8s video must never burn the video budget.
     */
    private NeuroVoiceReady prepareVerifiedNeuroVoice(Job job,NeuroScenePlan scene,
                                                       byte[] referenceVoice,String voiceMime)
            throws Exception {
        byte[] selected=gamePhotoMode(job)&&"audio/wav".equals(voiceMime)?gameVoiceInput(job,referenceVoice):referenceVoice;
        job.state="processing";
        job.stage="GenAPI Gemini TTS: проверяю точную короткую речь";checkpoint(job);
        String tts=gameSpeech(job,scene,gamePhotoMode(job)?GameVoiceBand.guide(selected):"Puck");
        job.stage=keyboardGpuMode(job)
                ? "Проверка длительности TTS перед Chatterbox и Wan 3"
                : "Проверка длины TTS до Chatterbox и Kling";
        checkpoint(job);
        double maxTempo=(songNativeMode(job)||photoNativeMode(job))?MAX_NATIVE_SONG_SPEECH_TEMPO:MAX_SAFE_SPEECH_TEMPO;
        gameStep(job,"verify_tts");
        byte[] line=gamePhotoMode(job)?downloadGameResult(job,tts,MAX_VOICE_BYTES):null;
        byte[] checked=line==null?null:gameMedia(job,()->checkGameLine(job,scene,line,"guide"));
        byte[] refVoice=gameMedia(job,()->{
            if(line==null)verifyExpressiveSpeechDuration(tts,scene,maxTempo);
            else verifySpeechBytes(checked,scene,maxTempo);
            // The game input is already preflight-validated PCM WAV.
            if(gamePhotoMode(job)&&voiceMime.equals("audio/wav"))return selected;
            return transcodeMedia(referenceVoice,voiceMime.contains("wav")?"wav":
                    voiceMime.equals("audio/mp4")?"m4a":"webm","wav",false,0);
        });
        job.stage="GenAPI Chatterbox: переношу индивидуальный голос";checkpoint(job);
        String guideKey="neuro-replacements/"+job.ownerUid+"/"+job.id+"-guide-lipsync-voice.wav";
        if(checked!=null && checked!=line)objectStore.put(guideKey,checked,"audio/wav");
        String guideUrl=checked!=null&&checked!=line?cleanGenApiInputUrl(job,guideKey,"wav"):tts;
        String transferred=paidStage(job,"chatterbox-speech",
                ()->submitMultipart("chatterbox-speech",
                        Map.of("source_audio_url",guideUrl),
                        "target_voice_audio_url","reference.wav","audio/wav",refVoice));
        job.stage=keyboardGpuMode(job)
                ? "Проверка полного голоса и темпа перед Wan 3"
                : "Проверка полного голоса и темпа до Kling";
        checkpoint(job);
        gameStep(job,"verify_voice");
        byte[] transferredBytes=gamePhotoMode(job)?downloadGameResult(job,transferred,MAX_VOICE_BYTES):null;
        byte[] verified=transferredBytes==null?null:gameMedia(job,()->checkGameLine(job,scene,transferredBytes,"voice"));
        double tempo=gameMedia(job,()->verified==null?verifyExpressiveSpeechDuration(transferred,scene,maxTempo):
                verifySpeechBytes(verified,scene,maxTempo));
        return new NeuroVoiceReady(transferred,tempo,verified);
    }

    // No re-synthesis on a failed check. Local ASR isolates the complete
    // requested line before conversion, and verifies the converted signal too.
    private byte[] checkGameLine(Job job,NeuroScenePlan scene,byte[] line,String step)throws Exception{
        if(!Files.exists(Path.of("/opt/hh/line.py")))return line; // offline tests
        Path input=Files.createTempFile("hh-line-",".audio"),out=Files.createTempFile("hh-cut-",".wav");
        try{
            Files.write(input,line);
            Process check=new ProcessBuilder("/opt/yt-dlp/bin/python","/opt/hh/line.py",input.toString(),out.toString(),
                scene.assignment().equals("boiling")?"boiling":"other",step)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try(var stdin=check.getOutputStream()){stdin.write(scene.spokenText().getBytes(StandardCharsets.UTF_8));}
            if(!check.waitFor(30,TimeUnit.SECONDS)){
                check.destroyForcibly();throw new IOException("NEURO_SPEECH_CHECK_TIMEOUT");
            }
            LOG.info("NEURO_LINE_CHECK order={} step={} result={}",job.id,step,check.exitValue());
            if(check.exitValue()==2)throw new IOException("NEURO_SPEECH_UNEXPECTED_DIALOGUE");
            if(check.exitValue()!=0)throw new IOException("NEURO_SPEECH_CHECK_FAILED");
            long size=Files.size(out);
            if(size>MAX_VOICE_BYTES)throw new IOException("NEURO_SPEECH_CHECK_SIZE");
            return size>44?Files.readAllBytes(out):line;
        }finally{Files.deleteIfExists(input);Files.deleteIfExists(out);}
    }

    static String gameDelivery(NeuroScenePlan scene){
        String style=scene.speechStyle();
        String mode=style.contains("Do not sing")?"Удивлённый вопрос и уверенный ответ":
            style.contains("German accent")?"Шутливое пение с немецким акцентом":
            style.contains("a cappella")?"Напевно, без сопровождения":
            style.contains("rap")?"Ритмичный речитатив":"Живая разговорная речь";
        if(style.contains("softly"))mode+=", шёпотом";
        if(style.contains("indignant"))mode+=", возмущённо";
        if(style.contains("sad tone"))mode+=", грустно";
        if(style.contains("playful tone"))mode+=", весело";
        if(style.contains("projected"))mode+=", громко";
        if(style.contains("solemn"))mode+=", торжественно";
        if(style.contains("surprised")&&!style.contains("Do not sing"))mode+=", удивлённо";
        // No directions, meta-dialogue or English fragments in the preset
        // payload. A model reading its own style hint spoils the actual line.
        if("boiling".equals(scene.assignment()))return "Рекламная интонация";
        if(style.contains("phrase 1")){
            var parts=java.util.regex.Pattern.compile("phrase ([1-3]) (sung|spoken)").matcher(style);
            while(parts.find())mode+=", фраза "+parts.group(1)+("sung".equals(parts.group(2))?" нараспев":" разговорно");
        }
        return mode;
    }

    static byte[] silentGameAudio()throws IOException{
        byte[] samples=new byte[24000*2*10];
        var output=new java.io.ByteArrayOutputStream();
        try(var input=new javax.sound.sampled.AudioInputStream(new java.io.ByteArrayInputStream(samples),
                new javax.sound.sampled.AudioFormat(24000,16,1,true,false),samples.length/2)){
            javax.sound.sampled.AudioSystem.write(input,javax.sound.sampled.AudioFileFormat.Type.WAVE,output);
        }
        return output.toByteArray();
    }
    private static final java.util.concurrent.Semaphore faceChecks=new java.util.concurrent.Semaphore(2);
    private static double quietCut(byte[] video,double end,double cut,Map<String,String> diag)throws InterruptedException{
        double safe=Math.min(cut,end+.15);
        diag.put("__diag.jaw","short");
        if(!Files.exists(Path.of("/opt/hh/quiet.py"))||!faceChecks.tryAcquire(6,TimeUnit.SECONDS))return safe;
        Path source=null;
        Process worker=null;
        try{
            source=Files.createTempFile("neuro-motion-",".mp4");
            Files.write(source,video);
            worker=new ProcessBuilder("/opt/yt-dlp/bin/python","/opt/hh/quiet.py",source.toString(),
                    Double.toString(end),Double.toString(cut)).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if(worker.waitFor(10,TimeUnit.SECONDS)&&worker.exitValue()==0){
                double stop=Double.parseDouble(new String(worker.getInputStream().readNBytes(64),java.nio.charset.StandardCharsets.UTF_8).trim());
                if(Double.isFinite(stop)&&stop>=end&&stop<=cut){
                    diag.put("__diag.jaw",stop<cut?"trimmed":"held");
                    return stop;
                }
            }
        }catch(IOException|NumberFormatException ignored){/* keep only a short release */}
        finally{
            if(worker!=null&&worker.isAlive())worker.destroyForcibly();
            faceChecks.release();
            try{if(source!=null)Files.deleteIfExists(source);}catch(IOException ignored){}
        }
        return safe;
    }

    static double gameCut(NeuroScenePlan scene,double end){
        if(!(end>0))return scene.durationSeconds();
        boolean heart=scene.videoPrompt().contains("MANDATORY HAND HEART");
        return Math.min(scene.durationSeconds(),Math.max(heart?2.0:1.65,end+(heart?.55:.32)));
    }

    private String gameSpeech(Job job,NeuroScenePlan scene,String guide) throws Exception {
        // A terminal zero-cost rejection is the only result which permits another
        // synthesis. Keep both IDs, including across a restart during submission.
        String rejected=job.providerRequests.get("__diag.ttsRejectedFree");
        if(rejected==null || !rejected.equals(job.providerRequests.get("tts"))){
            try{
                return paidStage(job,"tts",()->submitJson(TTS_MODEL_ID,Map.of(
                    "prompt",scene.spokenText(),"voice",guide,"style_instructions",gamePhotoMode(job)?gameDelivery(scene):scene.speechStyle(),
                    "language_code","Russian (Russia)","model","gemini-2.5-flash-tts","output_format","mp3")));
            }catch(FreeSpeechRejection e){
                if(!gamePhotoMode(job))throw e;
                job.providerRequests.put("__diag.ttsRejectedFree",job.providerRequests.get("tts"));
                checkpoint(job);
            }
        }
        job.stage="Готовим озвучку с упрощёнными параметрами";
        return paidStage(job,"tts-simple",()->submitJson(TTS_MODEL_ID,Map.of(
                "prompt",scene.spokenText(),"voice",guide,
                "style_instructions","Произнеси реплику дословно, естественным разговорным голосом.",
                "language_code","Russian (Russia)","model","gemini-2.5-flash-tts","output_format","mp3")));
    }
    private static final class FreeSpeechRejection extends IOException {
        FreeSpeechRejection(String id){super("NEURO_GAME_TTS_PARAMETERS request_id="+id);}
    }
    static boolean rejectedFreeSpeech(JsonNode data,String id){
        var cost=data.path("cost");
        return "error".equals(data.path("status").asText()) && id.equals(data.path("id").asText())
            && cost.isNumber() && cost.decimalValue().signum()==0
            && data.path("is_moderation_error").isBoolean() && !data.path("is_moderation_error").booleanValue()
            && data.path("result").path(0).asText("").startsWith("Параметры сформированы некорректно.");
    }

    /** Serialize native game finalization and preserve the original billable ID. */
    private void finishGamePhotoWan(Job job, NeuroScenePlan scene, byte[] camera,
                                    String cameraMime, String videoUrl) throws Exception {
        gameStep(job,"media_queued");
        gameFinalizationPermit.acquire();
        try {
            gameStep(job,"read_paid_video");
            String prefix="neuro-replacements/"+job.ownerUid+"/"+job.id;
            byte[] acting;
            try{acting=objectStore.get(prefix+"-paid-kling.mp4");}
            catch(Exception missing){acting=null;}
            if(acting==null||acting.length<256){
                gameStep(job,"download_video");
                acting=downloadGameResult(job,videoUrl,MAX_RESULT_BYTES);
                gameStep(job,"validate_video");
                MediaProbe media=probeMp4(acting);
                if(!media.video||media.seconds<scene.durationSeconds()-0.8||
                        media.seconds>scene.durationSeconds()+0.8||media.seconds>10.05)
                    throw new IOException("NEURO_GENAPI_REFERENCE_VIDEO_DURATION_INVALID "+media.seconds);
                gameStep(job,"save_original");
                objectStore.put(prefix+"-paid-kling.mp4",acting,"video/mp4");
            }
            gameStep(job,"compare_source");
            job.stage="Проверяю и сохраняю уже оплаченное видео";
            checkpoint(job);
            double copy=measureSourceCopySsim(camera,cameraMime,acting,job.startSeconds);
            if(copy>=MAX_ACCEPTED_SOURCE_COPY_SSIM)
                throw new IOException("NEURO_GENAPI_REFERENCE_COPIED_SOURCE "+copy);
            // Keep the exact target-specific dialogue submitted for lip sync. The
            // video model may synthesize a different voice in its own soundtrack.
            gameStep(job,"mux_audio");
            byte[] aligned=objectStore.get(prefix+"-lipsync-voice.wav");
            double audibleEnd=lastAudibleWavSecond(aligned);
            if(!(audibleEnd>0)&&!scene.spokenText().isBlank())throw new IOException("NEURO_SPEECH_SILENT");
            double cut=GameSceneDirector.cut(scene,audibleEnd,job.providerRequests);
            if(audibleEnd>0 && cut-audibleEnd>.15)
                cut=quietCut(acting,audibleEnd,cut,job.providerRequests);
            job.providerRequests.put("__diag.cutSeconds",String.valueOf(cut));
            acting=muxWanAndVoice(acting,aligned,cut);
            gameStep(job,"verify_final");
            MediaProbe trimmed=probeMp4(acting);
            if(!trimmed.audio||!trimmed.video||!Double.isFinite(trimmed.seconds)||
                    trimmed.seconds<Math.max(cut-.20,audibleEnd-.06)||trimmed.seconds>cut+.45)
                throw new IOException("NEURO_SCENE_RESULT_LENGTH_OR_TRACKS_INVALID");
            if(probeMp4(acting).seconds>10.0)acting=capGamePhotoDuration(acting);
            MediaProbe finalMedia=probeMp4(acting);
            if(finalMedia.seconds>10.0)throw new IOException("NEURO_GAME_RESULT_OVER_TEN_SECONDS");
            if(!finalMedia.audio)throw new IOException("NEURO_NATIVE_WAN_AUDIO_MISSING");
            String finalKey=prefix+".mp4";
            gameStep(job,"save_final");
            objectStore.put(finalKey,acting,"video/mp4");
            job.finalVideo=videoUrl;
            job.finalVideoKey=finalKey;
            job.stage="Видео с подготовленной голосовой дорожкой сохранено";
            job.state="ready";
            job.error=null;
            checkpoint(job);
            rememberClip(finalKey,acting);
            LOG.info("NEURO_ARCHIVE order={} bytes={} audio={} duration={}",job.id,acting.length,finalMedia.audio,finalMedia.seconds);
        } finally {gameFinalizationPermit.release();}
    }

    private void processGenApiVisualReference(Job job,byte[] camera,
                                               String cameraMime,byte[] voice,
                                               String voiceMime) {
        String videoModel=videoModelFor(job);
        boolean usingWan=WAN_VIDEO_MODEL_ID.equals(videoModel);
        boolean simpleUpload=UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
                GAME_MODE.equals(job.providerRequests.get("character-mode"));
        boolean ownerReviewed=simpleUpload ||
                "Владелец одобрил видеоперсонажа и движения".equals(job.stage);
        try{
            NeuroScenePlan scene=plannedSceneForJob(job);
            if(key==null||key.isBlank())
                throw new IOException("NEURO_GENAPI_KEY_MISSING");
            // A saved game Wan ID is authoritative. On process restart do not
            // re-download speech or rebuild/validate already submitted inputs.
            if(gamePhotoMode(job) && job.providerRequests.containsKey(videoModel)){
                String recovered=paidStage(job,videoModel,()->{
                    throw new IOException("NEURO_GAME_EXISTING_WAN_ID_REQUIRED");
                });
                finishGamePhotoWan(job,scene,camera,cameraMime,recovered);
                return;
            }
            // Bot-room and simple upload have no separate visual-review gate.
            // Before spending ~448 RUB on 8s Kling, first generate/verify
            // small-cost speech, including its actual duration and tempo.
            // If TTS/voice is 42s as in c1aec325, reject without Kling POST.
            // Validate server-only Wan video reference BEFORE any billable TTS.
            NeuroVoiceReady preparedVoice=simpleUpload && !keyboardGpuMode(job) && !nativeMode(job) && !songMode(job)
                    ? prepareVerifiedNeuroVoice(job,scene,voice,voiceMime)
                    : null;
            String referenceKey="neuro-replacements/"+job.ownerUid+"/"+job.id+
                    "-kling-reference.mp4";
            if(!photoNativeMode(job)&&!job.providerRequests.containsKey(videoModel)){
                job.stage=usingWan
                        ? "Готовлю видеореференс внешности для Wan 3"
                        : "Готовлю видеореференс внешности для GenAPI O3";
                checkpoint(job);
                byte[] sample=songMode(job)
                        ? prepareVideoCharacterPreviewBytes(camera,cameraMime,voice,voiceMime,job.startSeconds,5.0)
                        : (keyboardGpuMode(job)||nativeMode(job))
                        ? prepareVideoCharacterPreviewBytes(camera,cameraMime,
                                  voice,voiceMime,job.startSeconds,9.75)
                        : prepareVideoCharacterPreviewBytes(camera,cameraMime,
                                  voice,voiceMime,job.startSeconds);
                objectStore.put(referenceKey,sample,"video/mp4");
            }
            // GenAPI validates start_image_url as REQUIRED whenever
            // model=reference-to-video (observed definitive HTTP 422 in
            // 25e45c7a-64a1-45ad-b080-973e9ad20009). The 8s VIDEO remains
            // an independent appearance reference; the one still frame
            // anchors the opening camera, lighting and person.
            // Both assets must exist BEFORE any remotely billable POST.
            String stillKey="neuro-replacements/"+job.ownerUid+"/"+job.id+
                    "-kling-still.jpg";
            if(!photoNativeMode(job)&&!job.providerRequests.containsKey(videoModel)){
                byte[] still=extractRoomStillFromCamera(camera,cameraMime,
                        job.startSeconds+2.0);
                objectStore.put(stillKey,still,"image/jpeg");
            }
            job.stage=usingWan ? "GenAPI Wan 3.0 720p: новая сцена по референсам" :
                    "GenAPI Kling O3: генерирую НОВУЮ сцену с обязательным стартовым кадром";
            checkpoint(job);
            // Do not put a remotely billable task in submittingModel until
            // BOTH public media URLs passed independent unauthenticated GET.
            // 2026-11-01 real incident: JPG was 401, MP4 was 200; GenAPI
            // returned 422 FILE_ERROR and no video task ID.
            // Validate the actual transcoded element sample, not merely the
            // player's original WebM. Kling O3 video-character references
            // require a compatible 3-8s MP4 with stable 24fps/1080p.
            List<String> photoUrls=new ArrayList<>();
            String cleanVideo=null,cleanImage=null;
            if(photoNativeMode(job)){
                String prefix=preparedSample(job.sourceCameraKey)?job.sourceCameraKey:"neuro-replacements/"+job.ownerUid+"/"+job.id;
                for(int i=0;i<3;i++){
                    String url=cleanGenApiInputUrl(job,prefix+"-photo-"+i+"-kling-still.jpg","jpg");
                    // Game Wan validates the actual bytes below. Test public links only if used.
                    if(!gamePhotoMode(job)||!usingWan)checkGenApiMediaDownload(url,"image/jpeg");
                    photoUrls.add(url);
                }
            }else{
                verifyKlingElementReference(objectStore.get(referenceKey),keyboardGpuMode(job)||nativeMode(job),songMode(job));
                cleanVideo=cleanGenApiInputUrl(job,referenceKey,"mp4");
                cleanImage=cleanGenApiInputUrl(job,stillKey,"jpg");
                checkGenApiMediaDownload(cleanVideo,"video/mp4");
                checkGenApiMediaDownload(cleanImage,"image/jpeg");
            }
            boolean silent=gamePhotoMode(job)&&scene.spokenText().isBlank();
            if(!silent && preparedVoice==null && (keyboardGpuMode(job)||nativeMode(job)))
                preparedVoice=prepareVerifiedNeuroVoice(job,scene,voice,voiceMime);
            if(!silent&&songMode(job)&&preparedVoice==null)preparedVoice=prepareVerifiedNeuroVoice(job,scene,voice,voiceMime);
            // Build and validate the COMPLETE provider body BEFORE paidStage
            // marks submittingModel. A free local validation failure must
            // never be mistaken for an ambiguous paid POST.
            Map<String,Object> klingFields;
            if(silent){
                if(!usingWan)throw new IOException("NEURO_NATIVE_WAN_REQUIRED");
                String path="neuro-replacements/"+job.ownerUid+"/"+job.id+"-lipsync-voice.wav";
                objectStore.put(path,silentGameAudio(),"audio/wav");
                GameSceneDirector.prepare(scene,job.providerRequests,json);
                klingFields=wanPhotoNativeFields(job,scene,photoUrls,null);
                job.stage="Готовлю сцену без слов";
            } else if(nativeMode(job)) {
                if(!usingWan || preparedVoice==null)
                    throw new IOException("NEURO_NATIVE_WAN_AND_VOICE_REQUIRED");
                // Use the complete aligned WAV BEFORE the expensive video POST.
                gameStep(job,"align_voice");
                NeuroVoiceReady audioReady=preparedVoice;
                String speech=gameMedia(job,()->audioReady.verifiedGameAudio()==null
                        ?alignSpeechToActingTimeline(job,audioReady.audioUrl(),scene,audioReady.tempo())
                        :alignVerifiedSpeech(job,audioReady.verifiedGameAudio(),scene,audioReady.tempo()));
                if(!gamePhotoMode(job))checkGenApiMediaDownload(speech,"audio/wav");
                else GameSceneDirector.prepare(scene,job.providerRequests,json);
                klingFields=photoNativeMode(job)?wanPhotoNativeFields(job,scene,photoUrls,speech):
                        wanNativeReferenceFields(scene,cleanVideo,cleanImage,speech);
                job.stage="GenAPI Wan 3: видео и артикуляция по готовой аудиодорожке";
            } else {
                klingFields=usingWan
                    ? wanReferenceFields(scene,cleanVideo,cleanImage)
                    : genApiVisualReferenceFields(scene,cleanVideo,cleanImage);
            }
            job.providerRequests.put("__diag.providerPrompt",
                    (String)klingFields.get("prompt"));
            job.providerRequests.put("__diag.requestedDurationSeconds",
                    String.valueOf(scene.durationSeconds()));
            checkpoint(job);
            // Build the lossless payload before arming the paid submission guard.
            gameStep(job,"prepare_wan");
            Map<String,Object> direct=gamePhotoMode(job)&&usingWan ? gameWanFiles(job,klingFields) : null;
            String videoUrl=paidStage(job,videoModel,
                    ()->direct!=null ? submitGameWanFiles(job,direct,klingFields)
                            : submitJson(videoModel,klingFields));
            if(gamePhotoMode(job)){
                finishGamePhotoWan(job,scene,camera,cameraMime,videoUrl);
                return;
            }
            String paidKey="neuro-replacements/"+job.ownerUid+"/"+job.id+
                    "-paid-kling.mp4";
            byte[] acting;
            try{acting=objectStore.get(paidKey);}
            catch(Exception missing){acting=null;}
            if(acting==null||acting.length<256){
                acting=download(videoUrl,MAX_RESULT_BYTES);
                MediaProbe media=probeMp4(acting);
                if(!media.video||media.seconds<scene.durationSeconds()-0.8||
                        media.seconds>scene.durationSeconds()+0.8||
                        (simpleUpload && media.seconds>10.05))
                    throw new IOException("NEURO_GENAPI_REFERENCE_VIDEO_DURATION_INVALID "+
                            media.seconds+"s expected "+scene.durationSeconds()+"s");
                objectStore.put(paidKey,acting,"video/mp4");
            }
            if(!job.providerRequests.containsKey("lipsync")){
                double copy=measureSourceCopySsim(camera,cameraMime,acting,job.startSeconds);
                if(copy>=MAX_ACCEPTED_SOURCE_COPY_SSIM)
                    throw new IOException("NEURO_GENAPI_REFERENCE_COPIED_SOURCE "+
                            String.format(java.util.Locale.ROOT,"%.4f",copy)+
                            "; no paid Lip Sync submitted");
                if(!ownerReviewed){
                    job.state="review";
                    job.stage="Просмотри новые жесты в GenAPI "+videoModel+" MP4 перед Lip Sync";
                    checkpoint(job);
                    return;
                }
            }
            if(nativeMode(job)) {
                // Preserve Wan's actual audio; never mask a mismatch with a later mux.
                // Audio-reference support does not guarantee verbatim speech.
                verifyPlayableMp4(acting,scene.durationSeconds());
                if(gamePhotoMode(job) && probeMp4(acting).seconds>10.0)
                    acting=capGamePhotoDuration(acting);
                if(gamePhotoMode(job) && probeMp4(acting).seconds>10.0)
                    throw new IOException("NEURO_GAME_RESULT_OVER_TEN_SECONDS");
                if(!probeMp4(acting).audio)
                    throw new IOException("NEURO_NATIVE_WAN_AUDIO_MISSING");
                String finalKey="neuro-replacements/"+job.ownerUid+"/"+job.id+".mp4";
                objectStore.put(finalKey,acting,"video/mp4");
                job.finalVideo=videoUrl;
                job.finalVideoKey=finalKey;
                job.stage="Wan MP4 с нативным звуком сохранён; WebGPU маттинг на устройстве";
                job.state="ready";
                job.error=null;
                checkpoint(job);
                return;
            }
            job.state="processing";
            if(preparedVoice==null)
                preparedVoice=prepareVerifiedNeuroVoice(job,scene,voice,voiceMime);
            String aligned=alignSpeechToActingTimeline(job,
                    preparedVoice.audioUrl(),scene,preparedVoice.tempo());
            if(keyboardGpuMode(job)) {
                // The voice is synthesized by the EXISTING GenAPI TTS and
                // Chatterbox stages. We only mux that voice onto Wan; the actor
                // mouth animation comes from Wan itself (not a lip-sync claim).
                String alignedKey="neuro-replacements/"+job.ownerUid+"/"+job.id+
                        "-lipsync-voice.wav";
                job.stage="Без Lip Sync: сохраняю оригинальные движения Wan и синтезированный голос";
                checkpoint(job);
                byte[] withVoice=muxWanAndVoice(acting,objectStore.get(alignedKey),
                        scene.durationSeconds());
                verifyPlayableMp4(withVoice,scene.durationSeconds());
                String finalKey="neuro-replacements/"+job.ownerUid+"/"+job.id+".mp4";
                objectStore.put(finalKey,withVoice,"video/mp4");
                job.finalVideo=videoUrl;
                job.finalVideoKey=finalKey;
                // Persist queue state before reporting. If GPU is asleep the
                // job stays processing: NO local/client fallback and NO extra
                // GenAPI charge or paid POST.
                job.providerRequests.put("__diag.serverMatte","pending");
                job.stage="RTX 4090: удаление фона готового Wan MP4 в очереди";
                job.state="processing";
                job.error=null;
                checkpoint(job);
                return;
            }
            // GenAPI must be able to GET and HEAD the full WAV before paid Lip Sync.
            checkGenApiMediaDownload(aligned,"audio/wav");
            job.stage="GenAPI Lip Sync: синхронизирую губы с новой речью";checkpoint(job);
            String finished=paidStage(job,"lipsync",()->submitJson("lipsync",Map.of(
                    "video_url",videoUrl,"audio_url",aligned,
                    "model","lipsync-1.9.0-beta","sync_mode",LIPSYNC_SYNC_MODE)));
            byte[] finalVideo=recoverPaidLipSyncVideo(job,finished);
            if(songMode(job)){
                String audioKey="neuro-replacements/"+job.ownerUid+"/"+job.id+"-lipsync-voice.wav";
                finalVideo=muxWanAndVoice(finalVideo,objectStore.get(audioKey),scene.durationSeconds());
            }
            verifyPlayableMp4(finalVideo,scene.durationSeconds());
            if(simpleUpload && probeMp4(finalVideo).seconds>10.05)
                throw new IOException("NEURO_UPLOAD_RESULT_OVER_TEN_SECONDS");
            String finalKey="neuro-replacements/"+job.ownerUid+"/"+job.id+".mp4";
            objectStore.put(finalKey,finalVideo,"video/mp4");
            job.finalVideo=finished;
            job.finalVideoKey=finalKey;
            job.stage="Нейроподмена через GenAPI готова";
            job.state="ready";
            job.error=null;
            checkpoint(job);
        }catch(Exception e){
            if(e instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
            job.state="failed";
            String message=String.valueOf(e.getMessage());
            job.error=message.substring(0,Math.min(message.length(),350));
            job.providerRequests.put("__diag.lastFailedStage",job.stage);
            job.providerRequests.put("__diag.lastFailureClass",e.getClass().getSimpleName());
            // A local preflight refusal before paidStage is not a paid task.
            // If any POST could have begun, preserve the non-retry warning.
            boolean providerMayHaveBeenCharged=job.submittingModel!=null ||
                    job.providerRequests.containsKey(videoModel) ||
                    job.providerRequests.containsKey("tts") ||
                    job.providerRequests.containsKey("chatterbox-speech") ||
                    job.providerRequests.containsKey("lipsync");
            job.stage=providerMayHaveBeenCharged
                    ? "GenAPI Нейроподмена: ошибка, оплаченные ID не повторять"
                    : "GenAPI: проверка до оплаты не пройдена; генерация не запускалась";
            checkpoint(job);
            if(gamePhotoMode(job)){
                LOG.warn("NEURO_FAILURE order={} step={} stageCode={} transport={} type={} receiptPending={}",
                    job.id,job.providerRequests.get("__diag.gameStep"),gameErrorCode(e),transportKind(e),
                    e.getClass().getSimpleName(),job.submittingModel);
            }else LOG.warn("GenAPI visual reference job={} failed with {}",job.id,e.getClass().getSimpleName());
        }
    }

    /**
     * Kling O3 reference-to-video (image/element based), NOT the separate
     * video-to-video-reference/edit modes. Its video-identity reference is
     * supplied as an element's video_url, referenced by @Element1 in text.
     * Sending a top-level video_url alongside start_image_url selects an
     * incompatible input combination in O3 adapters and was the only
     * unverified field combination in the failed 57031657 provider request.
     *
     * The camera clip remains a VISUAL identity reference, not an instruction
     * to repeat the original source motion; the single JPG anchors the room.
     * All media URLs are validated by free public GET before paid submission.
     * This field layout still requires real GenAPI verification before claiming
     * the final MP4 is ready; never auto-retry a previously failed provider ID.
     */
    // This is the ACTUAL text for GenAPI O3. The generic scene.videoPrompt()
    // is longer and must not be sent with another redundant identity suffix.
    // Keep the full assignment and exact spoken words, not an arbitrary substring.
    private static final int MAX_GENAPI_VISUAL_PROMPT_CHARS = 2500;

    private static String buildGenApiVisualPrompt(NeuroScenePlan scene) {
        boolean backgroundLocked=scene.videoPrompt().contains("BACKGROUND LOCK");
        boolean keyboard=scene.videoPrompt().contains("ACTION PRIORITY 1");
        boolean putsKeyboardBack=scene.videoPrompt().contains("ACTION PRIORITY 2");
        boolean rap=scene.speechStyle().contains("Russian rap");
        return "Photorealistic single continuous webcam take, exactly "+
                scene.durationSeconds()+" seconds. @Element1 is the same real "+
                "person: keep face, hair, age, clothing, skin and body. "+
                "Identity reference only; perform NEW actions, not the source gestures. "+
                "The supplied first frame anchors the room. Exactly one actor, "+
                "stable anatomy, natural hands, eyes, blinking and expression. "+
                (backgroundLocked
                    ? "BACKGROUND LOCK: keep the wall, furniture, objects, "+
                      "lighting, camera position, lens and framing unchanged. "
                    : "Change the background only as directed in the assignment. ")+
                "No cuts, captions, costume changes or extra people. "+
                (keyboard
                    ? "ACTION PRIORITY 1: keyboard is NOT required in reference "+
                      "video or first frame. GENERATE one plausible solid "+
                      "computer keyboard as a new MOVING foreground prop; "+
                      "do not add it to the room. The actor reaches both hands "+
                      "BELOW the bottom edge, lifts the keyboard continuously "+
                      "INTO frame, rests it on top of the head and holds it "+
                      "with both hands, facing camera during the full line. "+
                      "No floating, popping, duplicate keyboards or extra hands. "
                    : "")+
                (putsKeyboardBack
                    ? "ACTION PRIORITY 2: after the line, move the SAME "+
                      "keyboard continuously DOWN and OUT through the bottom "+
                      "edge to the unseen desk; no vanishing mid-frame. "
                    : "")+
                "Start the actions immediately and finish speech before the "+
                "last second. Original Russian acting instructions in order: "+
                scene.assignment()+
                " Only spoken Russian words: «"+scene.spokenText()+"». "+
                (rap
                    ? "Perform the line as expressive spoken advertising rap "+
                      "with the specified pause. "
                    : "Perform the line naturally, with the specified pauses. ")+
                "Lips match speech precisely. Avoid extra speech, jerky "+
                "movement, fake prop handling or frozen poses. If time is "+
                "short, keep all spoken words and main physical actions, "+
                "omit only secondary gestures.";
    }

    private static void requireGenApiVisualPromptWithinLimit(NeuroScenePlan scene) {
        if(buildGenApiVisualPrompt(scene).length()>MAX_GENAPI_VISUAL_PROMPT_CHARS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_GENAPI_PROVIDER_PROMPT_TOO_LONG");
    }

    /** Free bot-room preflight: validate EXACT paid O3 prompt before consent. */
    public NeuroScenePlan previewGameScene(String assignment,int maxDurationSeconds) {
        NeuroScenePlan scene=NeuroScenePlan.planWithinSeconds(assignment,maxDurationSeconds);
        requireGenApiVisualPromptWithinLimit(scene);
        return scene;
    }

    private Map<String,Object> genApiVisualReferenceFields(NeuroScenePlan scene,
            String videoUrl,String startImageUrl) {
        if(scene==null||videoUrl==null||startImageUrl==null||
                !videoUrl.startsWith("https://")||!videoUrl.contains("/input.mp4")||
                !startImageUrl.startsWith("https://")||
                !startImageUrl.contains("/input.jpg"))
            throw new IllegalArgumentException("NEURO_GENAPI_VIDEO_AND_START_IMAGE_REQUIRED");
        String prompt=buildGenApiVisualPrompt(scene);
        if(prompt.length()>MAX_GENAPI_VISUAL_PROMPT_CHARS)
            throw new IllegalArgumentException("NEURO_GENAPI_PROVIDER_PROMPT_TOO_LONG");
        return Map.of(
                "model",GENAPI_VISUAL_REFERENCE_MODEL,
                "prompt",prompt,
                "duration",String.valueOf(scene.durationSeconds()),
                "start_image_url",startImageUrl,
                // Only one video element per O3 request. It preserves the
                // video-character reference without routing to motion edit.
                "elements",List.of(Map.of("video_url",videoUrl)),
                "pro",true,
                "generate_audio",false,
                "aspect_ratio","16:9",
                "translate_input",false
        );
    }

    /**
     * Wan 3.0 GenAPI reference-to-video: video_urls (identity) ONLY.
     * The PROVIDER'S DEFINITIVE 422 rejects image_url alongside video_urls.
     * We still archive/offer the original JPG for owner download, but NEVER
     * send it as image_url/end_image_url in the same paid Wan request.
     * Gemini TTS, Chatterbox and Lip Sync preserve the exact Russian voice.
     */
    private Map<String,Object> wanReferenceFields(NeuroScenePlan scene,
                                                   String videoUrl,String startImageUrl) {
        if(scene==null||videoUrl==null||startImageUrl==null||
                !videoUrl.startsWith("https://")||!videoUrl.contains("/input.mp4")||
                !startImageUrl.startsWith("https://")||
                !startImageUrl.contains("/input.jpg"))
            throw new IllegalArgumentException("NEURO_WAN_REFERENCES_INVALID_NO_CHARGE");
        String prompt=buildGenApiVisualPrompt(scene)
                .replace("@Element1","the person in the attached reference video")
                .replace("The supplied first frame anchors the room. ",
                         "Keep the room framing and lighting from the identity video. ")
                + " Reference is IDENTITY only; perform entirely NEW movements." +
                " The identity video itself is the sole visual reference; " +
                "do NOT replay the video unchanged. Animate plausible mouth " +
                "opening and closing during the Russian spoken line. The actual " +
                "synthesized voice will be overlaid later without Lip Sync.";
        if(SONG_ASSIGNMENT.equals(scene.assignment())) {
            prompt="Photorealistic continuous 10-second webcam clip of the same real person from the identity video. "+
                    "Preserve face, hair, clothes, original room, lighting and fixed camera. No cuts or other people. "+
                    "From 0.35 to about 8 seconds look into the camera and sing the Russian line a cappella: «"+SONG_FIRST+
                    "». Stretch the vowel in могууууу; natural singing mouth, expressive eyes and breathing. "+
                    "After the sung line raise one clenched fist toward the camera in a playful warning, then say «мяу» "+
                    "before the clip ends. One realistic hand, consistent fingers, natural depth and occlusion. "+
                    "If a hand passes in front of the face it must remain in FRONT of the mouth, never draw lips over it. "+
                    "Do not copy reference movements. No extra words, captions, props or scene changes. "+
                    "Audio will be synthesized separately and Lip Sync applied afterwards.";
        }
        if(prompt.length()>MAX_GENAPI_VISUAL_PROMPT_CHARS+300)
            throw new IllegalArgumentException("NEURO_WAN_PROMPT_TOO_LONG_NO_CHARGE");
        return Map.of(
                "prompt",prompt,
                "video_urls",List.of(videoUrl),
                // GenAPI 422: image_url and video_urls are mutually exclusive.
                // JPG is archived for owner but never included in this body.
                "duration",scene.durationSeconds(),
                "resolution","720p",
                "aspect_ratio","16:9",
                "audio",false,
                "enable_prompt_expansion",false
        );
    }

    private Map<String,Object> wanNativeReferenceFields(NeuroScenePlan scene,
            String videoUrl,String startImageUrl,String audioUrl) {
        if(audioUrl==null || !audioUrl.startsWith("https://") || !audioUrl.contains(".wav"))
            throw new IllegalArgumentException("NEURO_NATIVE_AUDIO_REFERENCE_INVALID");
        Map<String,Object> fields=new LinkedHashMap<>(wanReferenceFields(scene,videoUrl,startImageUrl));
        String prompt=((String)fields.get("prompt")).replace(
                "Animate plausible mouth opening and closing during the Russian spoken line. The actual synthesized voice will be overlaid later without Lip Sync.",
                "Follow the supplied Russian speech audio exactly, including timing, pauses, voice and phonemes. Generate synchronized lips, cheeks and jaw together with the video. Do not add words, music or a second voice.");
        if(SONG_ASSIGNMENT.equals(scene.assignment())) {
            prompt=prompt.replace("Audio will be synthesized separately and Lip Sync applied afterwards.",
                    "Use the supplied singing audio as the exact performance timeline. Match the sung vowels, mouth, breathing, pauses and voice. After the sung line, raise the fist toward the camera, then speak the final meow in sync with the audio. No added music, voices or words. Preserve natural face and hand occlusion.");
        }
        if(prompt.length()>MAX_GENAPI_VISUAL_PROMPT_CHARS+300)
            throw new IllegalArgumentException("NEURO_NATIVE_WAN_PROMPT_TOO_LONG_NO_CHARGE");
        fields.put("prompt",prompt);
        fields.put("audio_urls",List.of(audioUrl));
        fields.put("audio",true);
        return fields;
    }

    private Map<String,Object> wanPhotoNativeFields(NeuroScenePlan scene,List<String> images,String audioUrl) {
        return wanPhotoNativeFields(null,scene,images,audioUrl);
    }
    private Map<String,Object> wanPhotoNativeFields(Job job,NeuroScenePlan scene,List<String> images,String audioUrl) {
        boolean silent=gamePhotoMode(job)&&scene.spokenText().isBlank();
        if(images==null||images.size()!=3||images.stream().anyMatch(u->u==null||!u.startsWith("https://")||!u.endsWith(".jpg"))||
                (!silent&&(audioUrl==null||!audioUrl.startsWith("https://")||!audioUrl.endsWith(".wav"))))
            throw new IllegalArgumentException("NEURO_NATIVE_PHOTO_REFERENCES_INVALID");
        if(silent)return Map.of("prompt",GameSceneDirector.prompt(scene,job.providerRequests,json),
                "image_urls",List.copyOf(images),"duration",scene.durationSeconds(),"resolution","720p",
                "aspect_ratio","16:9","audio",false,"enable_prompt_expansion",false);
        String prompt=gamePhotoMode(job)?GameSceneDirector.prompt(scene,job.providerRequests,json):"Photorealistic continuous 10-second fixed webcam clip of the SAME person in all three reference photographs. "+
                "Use the photographs only for identity, face, hair, clothing, room, lighting and framing. No cuts or other people. "+
                "Look directly into the camera and sing the Russian line a cappella: «"+SONG_FIRST+"». "+
                "Stretch the vowel in могууууу. Follow the supplied singing audio exactly: match its timing, voice, breathing, "+
                "vowels, lips, jaw and cheeks. After the sung line raise one clenched fist toward the camera in a playful warning, "+
                "then say «мяу» in sync with the audio before the clip ends. Keep lips closed and jaw relaxed whenever audio is silent, including after мяу. Never mime further speech. Natural hands, fingers and face occlusion. "+
                "Do not add words, voices, music, captions or props. Generate all movement together with audio.";
        if(gamePhotoMode(job)){
            String end=job.providerRequests.get("__diag.gameSpeechEndSeconds");
            if(end!=null&&end.matches("[0-9]{1,2}[.][0-9]"))
                prompt+=" Audio timing: the last audible syllable is approximately at "+end+
                        " seconds. After that point, lips remain naturally closed and jaw still until the end; silent facial expressions and hand gestures only. The audio is authoritative.";
        }
        return Map.of("prompt",prompt,"image_urls",List.copyOf(images),"audio_urls",List.of(audioUrl),
                "duration",scene.durationSeconds(),"resolution","720p","aspect_ratio","16:9",
                "audio",true,"enable_prompt_expansion",false);
    }

    private void processVideoCharacter(Job job,byte[] camera,String cameraMime,
                                       byte[] voice,String voiceMime) {
        boolean ownerReviewed="Владелец одобрил видеоперсонажа и движения".equals(job.stage);
        try{
            NeuroScenePlan scene=NeuroScenePlan.planForCharacter(job.sceneAssignment);
            if(klingApiKey==null || klingApiKey.isBlank())
                throw new IOException("NEURO_OFFICIAL_KLING_KEY_NOT_CONFIGURED");
            if(!job.providerRequests.containsKey(CHARACTER_TASK)){
                job.stage="Готовлю 8 секунд лица, мимики и голоса";
                checkpoint(job);
                byte[] sample=prepareVideoCharacterPreviewBytes(camera,cameraMime,voice,voiceMime,
                        job.startSeconds);
                String keyPath="neuro-replacements/"+job.ownerUid+"/"+job.id+
                        "-kling-reference.mp4";
                objectStore.put(keyPath,sample,"video/mp4");
            }
            String referenceKey="neuro-replacements/"+job.ownerUid+"/"+job.id+
                    "-kling-reference.mp4";
            String referenceUrl=job.providerRequests.containsKey(CHARACTER_TASK)?null:
                    cleanGenApiInputUrl(job,referenceKey,"mp4");
            job.stage="Kling создаёт видеоперсонажа из лица и голоса";
            checkpoint(job);
            String charId=klingPaidStage(job,CHARACTER_TASK,
                    "/v1/general/advanced-custom-elements",
                    referenceUrl==null?Map.of():klingVideoCharacterFields(referenceUrl,job.id));
            JsonNode elementResult=awaitKling("/v1/general/advanced-custom-elements",charId,true);
            long elementId=elementResult.path("task_result").path("elements")
                    .path(0).path("element_id").asLong();
            if(elementId<=0)throw new IOException("KLING_VIDEO_CHARACTER_ELEMENT_ID_MISSING");
            if(!job.providerRequests.containsKey(ACTING_TASK)){
                String cameraMp4Key="neuro-replacements/"+job.ownerUid+"/"+job.id+
                        "-kling-still.jpg";
                // Representative room + frame still preserves background.
                byte[] still=extractRoomStillFromCamera(camera,cameraMime,
                        job.startSeconds+2);
                objectStore.put(cameraMp4Key,still,"image/jpeg");
                String roomUrl=cleanGenApiInputUrl(job,cameraMp4Key,"jpg");
                job.stage="Kling 3.0 Omni генерирует НОВЫЕ жесты";
                checkpoint(job);
                klingPaidStage(job,ACTING_TASK,"/v1/videos/omni-video",
                        klingOmniCharacterFields(elementId,roomUrl,scene,job.id));
            }
            JsonNode render=awaitKling("/v1/videos/omni-video",
                    job.providerRequests.get(ACTING_TASK),false);
            String videoUrl=completedKlingVideoUrl(render);
            byte[] paidVideo;
            String paidKey="neuro-replacements/"+job.ownerUid+"/"+job.id+"-paid-kling.mp4";
            try{paidVideo=objectStore.get(paidKey);}
            catch(Exception notCached){paidVideo=null;}
            if(paidVideo==null||paidVideo.length<256){
                paidVideo=downloadKling(videoUrl);
                MediaProbe info=probeMp4(paidVideo);
                if(!info.video||Math.abs(info.seconds-scene.durationSeconds())>0.8)
                    throw new IOException("NEURO_CHARACTER_ACTING_VIDEO_LENGTH_INVALID");
                objectStore.put(paidKey,paidVideo,"video/mp4");
            }
            if(job.providerRequests.get("lipsync")==null){
                double copy=measureSourceCopySsim(camera,cameraMime,paidVideo,job.startSeconds);
                if(copy>=MAX_ACCEPTED_SOURCE_COPY_SSIM)
                    throw new IOException("NEURO_CHARACTER_VIDEO_COPIED_SOURCE_NO_LIPSYNC");
                if(!ownerReviewed){
                    job.state="review";
                    job.stage="Просмотри новый Kling MP4 и подтверди все жесты перед Lip Sync";
                    checkpoint(job);
                    return;
                }
            }
            // Only after video is VISUALLY approved do we pay for new
            // audio and Lip Sync. Never use the original spoken dialogue.
            job.state="processing";
            job.stage="Синтез русской речи для проверенного видео";
            checkpoint(job);
            String tts=paidStage(job,"tts",()->submitJson(TTS_MODEL_ID,Map.of(
                    "prompt",scene.spokenText(),"voice","Puck",
                    "style_instructions",scene.speechStyle(),
                    "language_code","Russian (Russia)",
                    "model","gemini-2.5-flash-tts","output_format","mp3")));
            byte[] refVoice=transcodeMedia(voice,
                    voiceMime.contains("wav")?"wav":voiceMime.equals("audio/mp4")?"m4a":"webm",
                    "wav",false,0);
            job.stage="Перенос голоса по старому оригиналу";checkpoint(job);
            String transferred=paidStage(job,"chatterbox-speech",
                    ()->submitMultipart("chatterbox-speech",Map.of("source_audio_url",tts),
                            "target_voice_audio_url","reference.wav","audio/wav",refVoice));
            double tempo=verifyExpressiveSpeechDuration(transferred,scene);
            String aligned=alignSpeechToActingTimeline(job,transferred,scene,tempo);
            checkGenApiMediaDownload(aligned,"audio/wav");
            job.stage="Lip Sync";checkpoint(job);
            String finalVideo=paidStage(job,"lipsync",()->submitJson("lipsync",Map.of(
                    "video_url",videoUrl,"audio_url",aligned,
                    "model","lipsync-1.9.0-beta","sync_mode",LIPSYNC_SYNC_MODE)));
            byte[] finalBytes=recoverPaidLipSyncVideo(job,finalVideo);
            String archiveKey="neuro-replacements/"+job.ownerUid+"/"+job.id+".mp4";
            objectStore.put(archiveKey,finalBytes,"video/mp4");
            job.finalVideo=finalVideo;
            job.finalVideoKey=archiveKey;
            job.stage="Готовая Нейроподмена 3.0";
            job.state="ready";
            job.error=null;
            checkpoint(job);
        }catch(Exception e){
            if(e instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
            job.state="failed";
            job.error=String.valueOf(e.getMessage()).substring(0,
                    Math.min(350,String.valueOf(e.getMessage()).length()));
            job.stage="Ошибка Нейроподмены 3.0; существующие платные ID сохранены";
            checkpoint(job);
            LOG.warn("Character stage failed job={} reason={}",job.id,e.getClass().getSimpleName());
        }
    }

    /** Owner-only, atomic approval: no new Kling or character charges. */
    public synchronized Map<String,Object> approveCharacterActing(String ownerUid,
            String jobId,boolean consented) {
        if(!consented)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "EXPLICIT_CHARACTER_LIPSYNC_PAYMENT_CONSENT_REQUIRED");
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        boolean directKling=CHARACTER_MODE.equals(
                job.providerRequests.get("character-mode"));
        boolean genApiReference=GENAPI_REFERENCE_MODE.equals(
                job.providerRequests.get("character-mode"));
        if(!(directKling||genApiReference) ||
                !"review".equals(job.state) ||
                !(directKling
                    ? job.providerRequests.containsKey(CHARACTER_TASK) &&
                      job.providerRequests.containsKey(ACTING_TASK)
                    : job.providerRequests.containsKey(VIDEO_MODEL_ID)) ||
                job.providerRequests.containsKey("lipsync"))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_CHARACTER_ACTING_NOT_REVIEWABLE");
        int claimed=jdbc.update("""
          UPDATE neuro_replacement_job
             SET state='processing',stage='Владелец одобрил видеоперсонажа и движения'
           WHERE job_id=? AND owner_uid=? AND state='review'
             AND (
               (provider_requests->>'character-mode'='kling-video-character-v3'
                AND jsonb_exists(provider_requests,'kling-character')
                AND jsonb_exists(provider_requests,'kling-omni'))
               OR
               (provider_requests->>'character-mode'='genapi-o3-video-identity-reference'
                AND jsonb_exists(provider_requests,'kling-video-o3'))
             )
             AND NOT jsonb_exists(provider_requests,'lipsync')
          """,jobId,ownerUid);
        if(claimed!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,
                "NEURO_CHARACTER_ALREADY_APPROVED");
        job.state="processing";
        job.stage="Владелец одобрил видеоперсонажа и движения";
        byRoom.put(job.roomId,job);
        executor.execute(()->{
            try{process(job,objectStore.get(job.sourceCameraKey),job.cameraMime,
                    objectStore.get(job.sourceVoiceKey),job.voiceMime,job.startSeconds);}
            catch(Exception error){
                if(error instanceof InterruptedException || Thread.currentThread().isInterrupted())return;
                job.state="failed";job.error="NEURO_CHARACTER_REVIEW_INPUT_FAILED";
                checkpoint(job);
            }
        });
        return snapshot(job);
    }

    public byte[] paidCharacterActing(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(!isCharacterWorkflow(job) ||
                !(job.providerRequests.containsKey(ACTING_TASK) ||
                  job.providerRequests.containsKey(VIDEO_MODEL_ID)))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "NEURO_CHARACTER_ACTING_NOT_READY");
        if(GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode")))
            return paidKlingPreview(ownerUid,jobId); // old GenAPI task ID GET only
        return objectStore.get("neuro-replacements/"+ownerUid+"/"+jobId+"-paid-kling.mp4");
    }

    private void process(Job job, byte[] camera, String cameraMime, byte[] voice, String voiceMime, double startSeconds) {
        if(GENAPI_REFERENCE_MODE.equals(job.providerRequests.get("character-mode")) ||
                UPLOAD_MODE.equals(job.providerRequests.get("character-mode")) ||
                GAME_MODE.equals(job.providerRequests.get("character-mode"))) {
            processGenApiVisualReference(job,camera,cameraMime,voice,voiceMime);
            return;
        }
        if(CHARACTER_MODE.equals(job.providerRequests.get("character-mode"))) {
            processVideoCharacter(job,camera,cameraMime,voice,voiceMime);
            return;
        }
        // Owner review is persisted as a stage before this run is queued.
        boolean actingReviewApproved="Владелец подтвердил движения Kling".equals(job.stage);
        try {
            NeuroScenePlan scene = plannedSceneForJob(job);
            int expectedSeconds = scene == null ? VIDEO_DURATION_SECONDS : scene.durationSeconds();
            job.state = "processing";
            checkpoint(job);
            // Browser MediaRecorder usually gives WebM. Kling's video editor
            // requires MP4/MOV; Chatterbox is most reliable with PCM WAV.
            // Convert both *before* starting any billable GenAPI task.
            job.stage = "Подготовка записи";
            checkpoint(job);
            // Only the best ten seconds selected locally by the player device
            // leave our backend. The full observation is never sent to Kling.
            byte[] klingCamera = transcodeMedia(camera,
                    cameraMime.equals("video/mp4") ? "mp4" : "webm", "mp4", true, startSeconds);
            // Keep the full observed voice sample (up to 30s) for better
            // timbre, habitual articulation and breathing reference. The
            // camera reference remains a short, high-quality 10s selection.
            byte[] chatterboxVoice = transcodeMedia(voice,
                    voiceMime.contains("wav") ? "wav" : voiceMime.equals("audio/mp4") ? "m4a" : "webm",
                    "wav", false, 0);
            job.stage = "Подготовка речи";
            checkpoint(job);
            // "tts" is the durable logical checkpoint key used by legacy
            // paid jobs. New tasks use expressive native-Russian Gemini TTS;
            // old paid TTS IDs are always read with GET, never billed again.
            String tts = paidStage(job, "tts", () -> submitJson(TTS_MODEL_ID, Map.of(
                    "prompt", scene == null ? SPOKEN_TEXT : scene.spokenText(),
                    "voice", "Puck",
                    "style_instructions", scene == null ? SPEECH_STYLE : scene.speechStyle(),
                    "language_code", "Russian (Russia)",
                    "model", "gemini-2.5-flash-tts",
                    "output_format", "mp3")));
            job.stage = "Копирование голоса";
            checkpoint(job);
            String voiceUrl = paidStage(job, "chatterbox-speech", () -> submitMultipart(
                    "chatterbox-speech", Map.of("source_audio_url", tts),
                    "target_voice_audio_url", "reference.wav", "audio/wav", chatterboxVoice));
            // Cheap speech models run before expensive O3. If the generated
            // Russian voice rushes through both phrases in ~3 seconds, reject
            // it before paying for new video and lip sync.
            job.stage = "Проверка дикции и темпа речи";
            checkpoint(job);
            double speechTempo = verifyExpressiveSpeechDuration(voiceUrl, scene);
            // Prepare AND validate the actual Lip Sync audio before buying Kling.
            // A generated voice may contain real speech beyond the estimated scene
            // window: the FFmpeg atempo filter preserves pitch and all phonemes.
            // If the voice cannot fit at a restrained tempo, fail without a video POST.
            String preflightAlignedVoice = scene != null &&
                    !job.providerRequests.containsKey("lipsync")
                    ? alignSpeechToActingTimeline(job, voiceUrl, scene, speechTempo) : null;
            job.stage = scene == null ? "Новая игра актёра: поворот, речь, палец, взмах, уход"
                    : "Новая игра актёра по заданию пользователя";
            checkpoint(job);
            // Never copy the source's hair-scratching movement; use the
            // original webcam shot as a reference for face/person/room only.
            boolean videoWasPaidBeforeThisRun = job.providerRequests.containsKey(VIDEO_MODEL_ID);
            // The GenAPI O3 reference mode accepts a public HTTPS video_url.
            // A signed S3 object avoids the 31-Oct multipart/422 ambiguity and
            // uses true JSON booleans. The video is PRIVATE except for a 2h
            // pre-signed read URL, never embedded as base64 in a request.
            String cameraReferenceUrl = scene == null ? null
                    : job.providerRequests.containsKey(VIDEO_MODEL_ID) ? null
                    : publishSceneStillReference(job, klingCamera);
            String videoUrl = paidStage(job, VIDEO_MODEL_ID,
                    () -> scene == null
                            ? submitMultipart(VIDEO_MODEL_ID, klingEditFields(null),
                                    "video_url", "webcam.mp4", "video/mp4", klingCamera)
                            : submitJson(VIDEO_MODEL_ID,
                                    klingJsonReferenceFields(scene,cameraReferenceUrl)));
            // For newly purchased reference-mode performances require the
            // promised 15s file before paying for lip synchronization.
            // Older paid edit-video jobs are still recoverable by their IDs.
            if (!videoWasPaidBeforeThisRun) {
                byte[] directed = download(videoUrl,MAX_RESULT_BYTES);
                MediaProbe videoInfo = probeMp4(directed);
                if (!videoInfo.video || videoInfo.seconds < expectedSeconds - 0.7
                        || videoInfo.seconds > expectedSeconds + 0.7) {
                    throw new IOException("NEURO_DIRECTED_ACTING_VIDEO_LENGTH_INVALID " +
                            videoInfo.seconds + "s; Lip Sync not ordered");
                }
            }
            // The paid 31-Oct O3 clip copied its source frame-for-frame.
            // Never pay Lip Sync for another source replay, including when
            // resuming an older already-paid Kling ID.
            if(scene != null && !job.providerRequests.containsKey("lipsync")) {
                byte[] directed=download(videoUrl,MAX_RESULT_BYTES);
                double similarity=measureSourceCopySsim(
                        camera,cameraMime,directed);
                if(similarity >= MAX_ACCEPTED_SOURCE_COPY_SSIM) {
                    throw new IOException("NEURO_KLING_SOURCE_COPY_DETECTED ssim="+
                            String.format(java.util.Locale.ROOT,"%.4f",similarity)+
                            "; no Lip Sync ordered");
                }
                // Studio is a test, not an automatic game. Real actions
                // must be approved by the owner BEFORE another paid step.
                if(job.roomId.startsWith("hat-fac7ed") && !actingReviewApproved) {
                    job.state="review";
                    job.stage="Проверь новые жесты в оплаченном Kling MP4. Lip Sync не заказан";
                    checkpoint(job);
                    return;
                }
            }
            job.stage = "Согласование речи и жестов";
            checkpoint(job);
            // The new actor looks at the webcam first, so speech must not
            // start while his face is still turning. Prepare an exact 15s
            // soundtrack with a 1.5s lead and silence after the catchphrase.
            // Old paid Lip Sync IDs are never submitted again, so do not
            // regenerate/swap their original provider input on recovery.
            String alignedVoiceUrl = job.providerRequests.containsKey("lipsync")
                    ? voiceUrl : preflightAlignedVoice != null
                    ? preflightAlignedVoice : alignSpeechToActingTimeline(job, voiceUrl, scene, speechTempo);
            job.stage = "Синхронизация губ";
            checkpoint(job);
            String finalVideo = paidStage(job, "lipsync", () -> submitJson("lipsync", Map.of(
                    "video_url", videoUrl, "audio_url", alignedVoiceUrl,
                    "model", "lipsync-1.9.0-beta", "sync_mode", LIPSYNC_SYNC_MODE)));
            validatedResultUri(finalVideo);
            job.finalVideo = finalVideo;
            if (objectStore != null && objectStore.configured()) {
                byte[] archive = recoverPaidLipSyncVideo(job, finalVideo);
                String archiveKey = "neuro-replacements/" + job.ownerUid + "/" + job.id + ".mp4";
                objectStore.put(archiveKey, archive, "video/mp4");
                job.finalVideoKey = archiveKey;
                checkpoint(job);
            } else {
                LOG.warn("Neuro MP4 durable archive unavailable: S3 not configured, job={}", job.id);
            }
            job.stage = "Готово";
            job.state = "ready";
            checkpoint(job);
            LOG.info("Neuro finished job={} room={} providerRequests={}", job.id, job.roomId, job.providerRequests);
        } catch (Exception error) {
            // Railway shutdown interrupts the polling thread. That is NOT a
            // provider failure: leave a resumable processing checkpoint in
            // PostgreSQL for the next app instance, with the same request ID.
            if (error instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                LOG.info("Neuro worker paused for deployment; will resume from existing GenAPI ID: {}", job.id);
                return;
            }
            job.state = "failed";
            job.stage = "Ошибка генерации";
            // CompletionException -> RuntimeException -> provider IOException.
            // Unwrap all layers so the model, request ID and original reason
            // survive all the way to the owner's test UI.
            Throwable root = error;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String message = String.valueOf(root.getMessage());
            job.error = message.length() > 350 ? message.substring(0, 350) : message;
            checkpoint(job);
            LOG.warn("Neuro replacement failed: room={} job={} providerRequests={} reason={}",
                    job.roomId, job.id, job.providerRequests, job.error);
        }
    }

    /**
     * A FREE preview of the 3.0 video-character reference. The character
     * element is created from video + synchronized voice, NOT from the
     * original moving footage as a generation motion reference.
     *
     * Official Kling advanced-custom-elements accepts a SINGLE 3-8s
     * 1080p MP4 with audible speech. GenAPI's public O3 adapter documents
     * elements[] for existing IDs, but does not document creation of a
     * video_refer element. Do NOT submit a speculative billable GenAPI POST.
     */
    public byte[] prepareVideoCharacterPreview(MultipartFile video,MultipartFile voice,double startSeconds) {
        if(!Double.isFinite(startSeconds)||startSeconds<0||startSeconds>22)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_REFERENCE_START_INVALID");
        if(video==null||voice==null||video.isEmpty()||voice.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_CAMERA_AND_VOICE_REQUIRED");
        String videoMime=video.getContentType(),voiceMime=voice.getContentType();
        if(videoMime==null || !(videoMime.equals("video/webm")||videoMime.equals("video/mp4")) ||
                voiceMime==null || !(voiceMime.equals("audio/webm")||
                    voiceMime.equals("audio/mp4")||voiceMime.equals("audio/wav")||
                    voiceMime.equals("audio/x-wav")) ||
                video.getSize()>MAX_VIDEO_BYTES || voice.getSize()>MAX_VOICE_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_REFERENCE_MEDIA_INVALID");
        try {
            return prepareVideoCharacterPreviewBytes(
                    video.getBytes(),videoMime,voice.getBytes(),voiceMime,startSeconds);
        } catch(IOException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "NEURO_CHARACTER_SOURCE_READ_FAILED");
        }
    }

    /**
     * Reuse an owner-owned, already archived recording and its separately
     * archived voice sample. This never creates a job or touches GenAPI.
     */
    public byte[] prepareArchivedVideoCharacterPreview(String ownerUid,
                                                       String jobId,double startSeconds) {
        if(jdbc==null || objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_CHARACTER_ARCHIVE_NOT_READY");
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(job.sourceCameraKey==null || job.sourceVoiceKey==null ||
                job.cameraMime==null || job.voiceMime==null)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_CHARACTER_ARCHIVED_CAMERA_OR_VOICE_MISSING");
        if(!Double.isFinite(startSeconds) || startSeconds<0 || startSeconds>22)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_REFERENCE_START_INVALID");
        try {
            byte[] camera=objectStore.get(job.sourceCameraKey);
            byte[] voice=objectStore.get(job.sourceVoiceKey);
            return prepareVideoCharacterPreviewBytes(camera,job.cameraMime,
                    voice,job.voiceMime,startSeconds);
        }catch(ResponseStatusException error) {
            throw error;
        }catch(Exception error) {
            LOG.warn("Archive character preview failed job={} reason={}",
                    jobId,error.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "NEURO_CHARACTER_ARCHIVE_SAMPLE_UNAVAILABLE");
        }
    }

    private byte[] prepareVideoCharacterPreviewBytes(byte[] videoBytes,String videoMime,
                                                      byte[] voiceBytes,String voiceMime,
                                                      double startSeconds) {
        return prepareVideoCharacterPreviewBytes(
                videoBytes,videoMime,voiceBytes,voiceMime,startSeconds,7.5);
    }

    private byte[] prepareVideoCharacterPreviewBytes(byte[] videoBytes,String videoMime,
                                                      byte[] voiceBytes,String voiceMime,
                                                      double startSeconds,double clipSeconds) {
        if(clipSeconds!=7.5 && clipSeconds!=9.75 && clipSeconds!=5.0)
            throw new IllegalArgumentException("NEURO_REFERENCE_DURATION_INVALID");
        if(videoBytes==null || voiceBytes==null || videoBytes.length==0 ||
                voiceBytes.length==0 || videoBytes.length>MAX_VIDEO_BYTES ||
                voiceBytes.length>MAX_VOICE_BYTES ||
                videoMime==null || !(videoMime.equals("video/webm")||videoMime.equals("video/mp4")) ||
                voiceMime==null || !(voiceMime.equals("audio/webm")||
                    voiceMime.equals("audio/mp4")||voiceMime.equals("audio/wav")||
                    voiceMime.equals("audio/x-wav")))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "NEURO_CHARACTER_ARCHIVED_MEDIA_INVALID");
        if(!characterTranscodePermit.tryAcquire())
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "NEURO_CHARACTER_PREVIEW_BUSY_RETRY_LATER");
        Path camera=null,microphone=null,output=null;
        try{
            camera=Files.createTempFile("neuro-character-video-",
                    videoMime.equals("video/mp4")?".mp4":".webm");
            microphone=Files.createTempFile("neuro-character-voice-",
                    voiceMime.contains("wav")?".wav":voiceMime.equals("audio/mp4")?".m4a":".webm");
            output=Files.createTempFile("neuro-character-preview-",".mp4");
            Files.write(camera,videoBytes);
            Files.write(microphone,voiceBytes);
            // Measured on the real 25s webcam: old FFmpeg settings consumed
            // 363 MB RSS, while this 1-thread pipeline used ~112 MB RSS.
            // A JVM + 363 MB native worker approached Railway's 1 GB cap,
            // dropping the HTTP socket (502 / browser "Failed to fetch").
            // Limit native workers and avoid Lanczos's intermediate buffers.
            Process proc=new ProcessBuilder("ffmpeg","-hide_banner",
                    "-loglevel","error","-nostdin","-y",
                    "-filter_threads","1","-threads","1",
                    "-ss",String.valueOf(startSeconds),"-i",camera.toString(),
                    "-ss",String.valueOf(startSeconds),"-i",microphone.toString(),
                    // Kling O3 video element maximum is 8 seconds. AAC caused -t 8
                    // to yield 8.005s in the owner sample, violating the limit.
                    "-t",String.valueOf(clipSeconds),"-map","0:v:0","-map","1:a:0",
                    "-vf","scale=1920:1080:force_original_aspect_ratio=decrease:flags=bilinear,"+
                            "pad=1920:1080:(ow-iw)/2:(oh-ih)/2,fps=24,setsar=1",
                    "-c:v","libx264","-preset","ultrafast","-tune","zerolatency",
                    "-threads:v","1","-crf","26","-pix_fmt","yuv420p",
                    "-c:a","aac","-ac","1","-ar","48000","-b:a","96k",
                    "-movflags","+faststart",output.toString()).redirectErrorStream(true).start();
            if(!proc.waitFor(45,TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("NEURO_CHARACTER_PREVIEW_TRANSCODE_TIMEOUT");
            }
            if(proc.exitValue()!=0)
                throw new IOException("NEURO_CHARACTER_PREVIEW_TRANSCODE_INVALID");
            byte[] sample=Files.readAllBytes(output);
            MediaProbe info=probeMp4(sample);
            boolean acceptable=clipSeconds==5.0?validSongReferenceDuration(info.seconds):clipSeconds==9.75
                    ? validWanGpuReferenceDuration(info.seconds)
                    : validKlingElementDuration(info.seconds);
            if(!info.video || !info.audio || !acceptable ||
                    sample.length>22*1024*1024 || sample.length<25_000)
                throw new IOException("NEURO_CHARACTER_PREVIEW_DURATION_OR_AUDIO_INVALID");
            return sample;
        }catch(InterruptedException error){
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "NEURO_CHARACTER_PREVIEW_INTERRUPTED");
        }catch(Exception error){
            LOG.warn("Free 8s character sample failed: {}",error.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "NEURO_CHARACTER_PREVIEW_FAILED_CHECK_CAMERA_VOICE_AND_DURATION");
        }finally{
            if(camera!=null)try{Files.deleteIfExists(camera);}catch(IOException ignored){}
            if(microphone!=null)try{Files.deleteIfExists(microphone);}catch(IOException ignored){}
            if(output!=null)try{Files.deleteIfExists(output);}catch(IOException ignored){}
            characterTranscodePermit.release();
        }
    }

    /**
     * Free FFprobe audit of the EXACT H.264/AAC 8-second video that will be
     * sent as an O3 identity element (not the potentially low-quality WebM).
     * Don't let GenAPI bill or queue tasks from invalid reference media.
     */
    /** Exact provider max 8s: do not round 8.005 down to 8. */
    private static boolean validKlingElementDuration(double seconds) {
        return Double.isFinite(seconds)&&seconds>=7.25&&seconds<8.0;
    }
    private static boolean validWanGpuReferenceDuration(double seconds) {
        // Approx. ten seconds, under Wan's 15-second identity limit.
        return Double.isFinite(seconds)&&seconds>=9.5&&seconds<=10.1;
    }

    private void verifyKlingElementReference(byte[] mp4) throws Exception {
        verifyKlingElementReference(mp4,false);
    }

    private static boolean validSongReferenceDuration(double seconds) {
        return Double.isFinite(seconds)&&seconds>=4.90&&seconds<=5.01;
    }
    private void verifyKlingElementReference(byte[] mp4,boolean wanGpu) throws Exception {
        verifyKlingElementReference(mp4,wanGpu,false);
    }
    private void verifyKlingElementReference(byte[] mp4,boolean wanGpu,boolean song) throws Exception {
        if(mp4==null||mp4.length<25_000||mp4.length>22*1024*1024)
            throw new IOException("NEURO_KLING_ELEMENT_SAMPLE_SIZE_INVALID_NO_CHARGE");
        Path file=Files.createTempFile("neuro-o3-element-audit-", ".mp4");
        try{
            Files.write(file,mp4);
            Process probe=new ProcessBuilder("ffprobe","-v","error",
                    "-show_entries","format=duration:stream=codec_name,codec_type,width,height,avg_frame_rate",
                    "-of","json",file.toString())
                    .redirectErrorStream(true).start();
            if(!probe.waitFor(15,TimeUnit.SECONDS)){
                probe.destroyForcibly();
                throw new IOException("NEURO_KLING_ELEMENT_FFPROBE_TIMEOUT_NO_CHARGE");
            }
            if(probe.exitValue()!=0)
                throw new IOException("NEURO_KLING_ELEMENT_FFPROBE_FAILED_NO_CHARGE");
            JsonNode data=json.readTree(probe.getInputStream());
            double seconds=data.path("format").path("duration").asDouble(0);
            if(!(song?validSongReferenceDuration(seconds):wanGpu ? validWanGpuReferenceDuration(seconds)
                    : validKlingElementDuration(seconds)))
                throw new IOException("NEURO_REFERENCE_DURATION_INVALID_NO_CHARGE");
            boolean video=false,audio=false;
            for(JsonNode stream:data.path("streams")){
                String type=stream.path("codec_type").asText("");
                if("video".equals(type)){
                    int w=stream.path("width").asInt(),h=stream.path("height").asInt();
                    String rate=stream.path("avg_frame_rate").asText("0/0");
                    String[] parts=rate.split("/",-1);
                    double fps=0;
                    if(parts.length==2){
                        double denominator=Double.parseDouble(parts[1]);
                        if(denominator>0)fps=Double.parseDouble(parts[0])/denominator;
                    }
                    video="h264".equals(stream.path("codec_name").asText()) &&
                            w==1920&&h==1080&&fps>=23.95&&fps<=60.05;
                }
                if("audio".equals(type))
                    audio="aac".equals(stream.path("codec_name").asText());
            }
            if(!video||!audio)
                throw new IOException("NEURO_KLING_ELEMENT_CODEC_GEOMETRY_OR_FPS_INVALID_NO_CHARGE");
        }finally{
            Files.deleteIfExists(file);
        }
    }

    /** No live Kling/GenAPI POST: expose exact integration blocker. */
    public Map<String,Object> videoCharacterCapability() {
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("variant","genapi-o3-video-reference");
        result.put("referenceSeconds",7.5);
        result.put("sourceVideoAndVoice",true);
        result.put("freeLocalVideoPreview",true);
        result.put("genApiO3AcceptsExistingElements",true);
        result.put("genApiVideoCharacterCreationVerified",false);
        result.put("officialKlingApiConfigured",klingApiKey!=null && !klingApiKey.isBlank());
        boolean configured=key!=null && !key.isBlank() && enabled &&
                jdbc!=null && objectStore!=null && objectStore.configured();
        result.put("paidGenerationEnabled",configured);
        result.put("provider","Existing GenAPI key only: Kling Video O3 reference-to-video, " +
                "Gemini TTS, Chatterbox and Lip Sync");
        result.put("referenceMode","reference-to-video");
        result.put("persistentKlingVideoElementCreated",false);
        result.put("providerDurationVerified",false);
        result.put("costEstimateRoublesPerSecond",84);
        result.put("reason",configured?"GENAPI_O3_VISUAL_REFERENCE_AVAILABLE":
                "NEURO_GENAPI_KEY_OR_BACKEND_NOT_READY");
        result.put("requiredProviderOperation",
                "GenAPI Kling O3 reference-to-video with 8-second visual reference -> " +
                "owner reviews acting -> GenAPI Gemini TTS/Chatterbox/Lip Sync");
        result.put("warning","Reference-to-video is documented, but exact scene fidelity and " +
                "12-15-second provider acceptance require a real, separately approved test.");
        result.put("noPaidPostsDuringPreflight",true);
        return result;
    }

    /**
     * Normalizes browser media without contacting GenAPI or consuming credits.
     * FFmpeg is installed in the Railway runtime image. Uploads are capped
     * before and after transcoding so a malformed video cannot exhaust RAM.
     */
    /** O3 reference-to-video creates a new directed 15s performance. */
    // Keep pre-existing owner pilot and its non-paying regression tests intact.
    private Map<String, String> klingEditFields() { return klingEditFields(null); }

    private Map<String, String> klingEditFields(NeuroScenePlan scene) {
        return Map.of(
                "model", scene == null ? VIDEO_ACTING_MODE : VIDEO_INPUT_REFERENCE_MODE,
                "prompt", scene == null ? VIDEO_PROMPT : scene.videoPrompt(),
                "duration", String.valueOf(scene == null ? VIDEO_DURATION_SECONDS : scene.durationSeconds()),
                "aspect_ratio", "16:9",
                "pro", "true",
                "generate_audio", "false",
                "keep_audio", "false"
        );
    }

    /**
     * Capture exactly ONE source frame. The model must not receive the 10s
     * moving source as a motion reference. Runs locally before any paid POST.
     */
    private byte[] extractKlingStill(byte[] cameraMp4) throws Exception {
        Path input=Files.createTempFile("neuro-still-source-", ".mp4");
        Path output=Files.createTempFile("neuro-still-output-", ".jpg");
        try {
            Files.write(input,cameraMp4);
            Process ffmpeg=new ProcessBuilder("ffmpeg","-hide_banner","-loglevel","error",
                    "-nostdin","-y","-ss","2.5","-i",input.toString(),
                    "-frames:v","1","-vf","scale=1280:720:flags=lanczos",
                    "-q:v","3",output.toString()).redirectErrorStream(true).start();
            if(!ffmpeg.waitFor(25,TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IOException("NEURO_STILL_EXTRACTION_TIMEOUT");
            }
            byte[] jpg=Files.readAllBytes(output);
            if(ffmpeg.exitValue()!=0 || jpg.length<2048 || jpg.length>3*1024*1024 ||
                    (jpg[0]&255)!=0xff || (jpg[1]&255)!=0xd8) {
                throw new IOException("NEURO_STILL_EXTRACTION_INVALID");
            }
            return jpg;
        }finally{
            Files.deleteIfExists(input);
            Files.deleteIfExists(output);
        }
    }

    /**
     * Preserve the player's true body/face proportions. The 2026-11-10 bot
     * test stretched a 4:3 webcam JPEG directly to 1280x720 while the 7.5s
     * identity clip used aspect-safe 16:9 letterboxing. GenAPI received two
     * incompatible reference geometries. Produce a 16:9 JPEG using the SAME
     * scale-to-fit + center padding geometry, never stretch the camera.
     */
    private static String roomStillAspectSafeFilter() {
        return "scale=1280:720:force_original_aspect_ratio=decrease:flags=bilinear,"+
                "pad=1280:720:(ow-iw)/2:(oh-ih)/2,setsar=1";
    }

    /** A still room reference directly from WebM; never transcode 10s HD MP4 just for a JPEG. */
    private byte[] extractRoomStillFromCamera(byte[] camera,String mime,double second) throws Exception {
        Path input=Files.createTempFile("neuro-character-room-",
                "video/mp4".equals(mime)?".mp4":".webm");
        Path output=Files.createTempFile("neuro-character-room-",".jpg");
        try{
            Files.write(input,camera);
            Process ffmpeg=new ProcessBuilder("ffmpeg","-hide_banner",
                    "-loglevel","error","-nostdin","-y","-threads","1",
                    "-ss",String.valueOf(second),"-i",input.toString(),
                    "-frames:v","1","-vf",roomStillAspectSafeFilter(),
                    "-q:v","3",output.toString()).redirectErrorStream(true).start();
            if(!ffmpeg.waitFor(30,TimeUnit.SECONDS)){
                ffmpeg.destroyForcibly();
                throw new IOException("NEURO_CHARACTER_ROOM_FRAME_TIMEOUT");
            }
            byte[] bytes=Files.readAllBytes(output);
            if(ffmpeg.exitValue()!=0||bytes.length<2048||bytes.length>3*1024*1024||
                    (bytes[0]&255)!=0xff||(bytes[1]&255)!=0xd8)
                throw new IOException("NEURO_CHARACTER_ROOM_FRAME_INVALID");
            return bytes;
        }finally{
            Files.deleteIfExists(input);
            Files.deleteIfExists(output);
        }
    }

    /** Publish a single JPEG for image-to-video. No movement frames leave this step. */
    private String publishSceneStillReference(Job job,byte[] cameraMp4) throws Exception {
        if (objectStore==null || !objectStore.configured() || jdbc==null) {
            throw new IOException("NEURO_STILL_REFERENCE_ARCHIVE_UNAVAILABLE");
        }
        String keyPath="neuro-replacements/"+job.ownerUid+"/"+job.id+"-kling-still.jpg";
        objectStore.put(keyPath,extractKlingStill(cameraMp4),"image/jpeg");
        return cleanGenApiInputUrl(job,keyPath,"jpg");
    }

    /** Save an already transcoded 720p reference before a paid JSON POST. */
    private String publishSceneCameraReference(Job job, byte[] mp4) throws Exception {
        if (objectStore==null || !objectStore.configured() || jdbc==null) {
            throw new IOException("NEURO_VIDEO_REFERENCE_ARCHIVE_UNAVAILABLE");
        }
        String keyPath="neuro-replacements/"+job.ownerUid+"/"+job.id+"-kling-reference.mp4";
        objectStore.put(keyPath,mp4,"video/mp4");
        return cleanGenApiInputUrl(job,keyPath,"mp4");
    }

    /** Signed-by-capability public path without a query, for both MP4 and WAV. */
    private String cleanGenApiInputUrl(Job job,String keyPath,String extension) throws Exception {
        if(!("mp4".equals(extension)||"wav".equals(extension)||"jpg".equals(extension)) ||
                jdbc==null || objectStore==null || !objectStore.configured()) {
            throw new IOException("NEURO_CLEAN_MEDIA_REFERENCE_INVALID");
        }
        String token=UUID.randomUUID().toString().replace("-","")+
                UUID.randomUUID().toString().replace("-","");
        String origin=referencePublicOrigin==null?"":referencePublicOrigin.trim();
        URI publicOrigin=URI.create(origin);
        if(!"https".equals(publicOrigin.getScheme()) ||
                publicOrigin.getHost()==null ||
                publicOrigin.getRawQuery()!=null ||
                publicOrigin.getRawFragment()!=null ||
                publicOrigin.getPort()!=-1 ||
                publicOrigin.getRawPath()!=null && !publicOrigin.getRawPath().isEmpty() &&
                        !"/".equals(publicOrigin.getRawPath())) {
            throw new IOException("NEURO_REFERENCE_PUBLIC_ORIGIN_INVALID");
        }
        jdbc.update("DELETE FROM neuro_kling_video_reference WHERE expires_at < now()");
        jdbc.update("""
                INSERT INTO neuro_kling_video_reference
                    (access_token, job_id, object_key, expires_at)
                VALUES (?, ?, ?, now() + interval '6 hours')
                """,token,job.id,keyPath);
        return origin.replaceAll("/+$","")+
                "/api/v2/public/neuro-references/"+token+"/input."+extension;
    }

    /**
     * Free public GET preflight that exactly mirrors an unauthenticated
     * GenAPI media fetch. A green local S3 check is NOT enough: the 1-Nov
     * 422 FILE_ERROR came from Spring Security returning 401 on input.jpg.
     * Check status, media type, and binary header before ANY billable POST.
     */
    private void checkGenApiMediaDownload(String publicUrl,String expectedType)
            throws Exception {
        checkGenApiMediaDownload(publicUrl,expectedType,null);
    }

    private static Duration remainingTime(Long deadline,Duration limit) throws IOException {
        if(deadline==null)return limit;
        long nanos=deadline-System.nanoTime();
        if(nanos<=0)throw new IOException("NEURO_GAME_VIDEO_SUBMISSION_DEADLINE");
        return Duration.ofNanos(Math.min(nanos,limit.toNanos()));
    }

    private void checkGenApiMediaDownload(String publicUrl,String expectedType,Long deadline)
            throws Exception {
        if(publicUrl==null ||
                !("video/mp4".equals(expectedType)||"image/jpeg".equals(expectedType)||
                  "audio/wav".equals(expectedType)))
            throw new IOException("NEURO_MEDIA_PREFLIGHT_INVALID_TYPE");
        URI url=URI.create(publicUrl);
        String baseHost=URI.create(referencePublicOrigin.trim()).getHost();
        if(!"https".equals(url.getScheme()) || baseHost==null ||
                !baseHost.equalsIgnoreCase(url.getHost()) ||
                url.getPort()!=-1 || url.getRawUserInfo()!=null ||
                url.getRawQuery()!=null || url.getRawFragment()!=null ||
                !url.getPath().matches(
                    "/api/v2/public/neuro-references/[a-f0-9]{64}/input\\.(mp4|jpg|wav)"))
            throw new IOException("NEURO_MEDIA_PREFLIGHT_URL_INVALID");
        HttpRequest request=HttpRequest.newBuilder(url)
                .timeout(remainingTime(deadline,Duration.ofSeconds(35)))
                .GET().build();
        HttpResponse<java.io.InputStream> response=http.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        byte[] first;
        long total;
        try(java.io.InputStream stream=response.body()){
            first=stream.readNBytes(16);
            total=first.length;
            byte[] buffer=new byte[8192];
            int count;
            while((count=stream.read(buffer))!=-1){
                total+=count;
                if(total>("audio/wav".equals(expectedType)?MAX_VOICE_BYTES:MAX_RESULT_BYTES))
                    throw new IOException("NEURO_MEDIA_PREFLIGHT_TOO_LARGE");
            }
        }
        int status=response.statusCode();
        if(status!=200)
            throw new IOException("NEURO_MEDIA_PREFLIGHT_UNREACHABLE_"+
                    expectedType.replace("/","_")+"_HTTP_"+status);
        String type=response.headers().firstValue("Content-Type").orElse("")
                .toLowerCase(java.util.Locale.ROOT);
        if(!type.startsWith(expectedType))
            throw new IOException("NEURO_MEDIA_PREFLIGHT_WRONG_CONTENT_TYPE");
        boolean valid="image/jpeg".equals(expectedType)
                ? first.length>=3 && (first[0]&0xff)==0xff &&
                  (first[1]&0xff)==0xd8 && (first[2]&0xff)==0xff
                : "audio/wav".equals(expectedType)
                ? first.length>=12 && first[0]=='R' && first[1]=='I' &&
                  first[2]=='F' && first[3]=='F' &&
                  first[8]=='W' && first[9]=='A' &&
                  first[10]=='V' && first[11]=='E'
                : first.length>=8 && first[4]=='f' && first[5]=='t' &&
                  first[6]=='y' && first[7]=='p';
        if(!valid || total < ("audio/wav".equals(expectedType)?10000:
                "image/jpeg".equals(expectedType)?2048:25000))
            throw new IOException("NEURO_MEDIA_PREFLIGHT_INVALID_OR_SHORT_FILE");
        // GenAPI may probe a reference using HEAD, even though fetching
        // the actual MP4/JPEG via GET succeeded. On 02-Nov paid task
        // 57179646, reference HEAD returned 401 while GET was 200.
        // Reject the input BEFORE any paid Kling POST if either method fails.
        HttpRequest headRequest=HttpRequest.newBuilder(url)
                .timeout(remainingTime(deadline,Duration.ofSeconds(20)))
                .method("HEAD",HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<Void> head=http.send(headRequest,
                HttpResponse.BodyHandlers.discarding());
        if(head.statusCode()!=200)
            throw new IOException("NEURO_MEDIA_PREFLIGHT_HEAD_REJECTED_"+
                    expectedType.replace("/","_")+"_HTTP_"+head.statusCode());
        String headType=head.headers().firstValue("Content-Type")
                .orElse("").toLowerCase(java.util.Locale.ROOT);
        if(!headType.startsWith(expectedType))
            throw new IOException("NEURO_MEDIA_PREFLIGHT_HEAD_WRONG_CONTENT_TYPE");
    }

    /** Owner-only free check, no API provider or paid model POST. */
    public Map<String,Object> inspectCharacterProviderMedia(String ownerUid,
                                                              String jobId) {
        Job job=loadJobById(jobId);
        if(job==null||!ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        String characterMode=job.providerRequests.get("character-mode");
        if(!GENAPI_REFERENCE_MODE.equals(characterMode) && !UPLOAD_MODE.equals(characterMode))
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NEURO_MEDIA_PREFLIGHT_NOT_REFERENCE_MODE");
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("jobId",jobId);
        result.put("paidCalls",0);
        String prefix="neuro-replacements/"+job.ownerUid+"/"+job.id;
        try{
            byte[] video=objectStore.get(prefix+"-kling-reference.mp4");
            byte[] jpeg=objectStore.get(prefix+"-kling-still.jpg");
            // Use the exact strict 7.25s <= duration < 8s validation
            // that guards the paid Kling POST. The former 7.7-8.3s
            // diagnostic rejected our corrected 7.5s input as invalid.
            verifyKlingElementReference(video);
            if(jpeg==null||jpeg.length<2048||
                    (jpeg[0]&255)!=0xff||(jpeg[1]&255)!=0xd8)
                throw new IOException("NEURO_MEDIA_PREFLIGHT_STORED_FILES_INVALID");
            String videoLink=cleanGenApiInputUrl(job,prefix+"-kling-reference.mp4","mp4");
            String jpegLink=cleanGenApiInputUrl(job,prefix+"-kling-still.jpg","jpg");
            checkGenApiMediaDownload(videoLink,"video/mp4");
            checkGenApiMediaDownload(jpegLink,"image/jpeg");
            result.put("videoPublicGet",200);
            result.put("startImagePublicGet",200);
            result.put("check","BOTH_REFERENCES_DOWNLOADABLE_NO_PAID_POST");
        }catch(Exception err){
            result.put("check","REFERENCE_MEDIA_PREFLIGHT_BLOCKED");
            String safe=String.valueOf(err.getMessage())
                    .replaceAll("https?://\\S+","[url]");
            result.put("technicalReason",safe.substring(0,Math.min(190,safe.length())));
        }
        return result;
    }

    /** Strict capability URL: no open bucket, no arbitrary key input. */
    public byte[] publicKlingReference(String token) {
        return publicProviderReference(token,"mp4");
    }

    public byte[] publicVoiceReference(String token) {
        return publicProviderReference(token,"wav");
    }

    public byte[] publicKlingStill(String token) {
        return publicProviderReference(token,"jpg");
    }

    private byte[] publicProviderReference(String token,String extension) {
        if (token==null || !token.matches("[a-f0-9]{64}") || jdbc==null ||
                objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_REFERENCE_NOT_FOUND");
        }
        List<String> matches=jdbc.query("""
            SELECT object_key FROM neuro_kling_video_reference
             WHERE access_token=? AND expires_at>now()
            """,(rs,row)->rs.getString(1),token);
        if(matches.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "NEURO_REFERENCE_EXPIRED_OR_NOT_FOUND");
        String keyPath=matches.get(0);
        boolean authorizedType=extension.equals("wav")
                ? keyPath.endsWith("-lipsync-voice.wav")
                : extension.equals("jpg") ? keyPath.endsWith("-kling-still.jpg")
                : extension.equals("mp4") &&
                  (keyPath.endsWith("-kling-reference.mp4") ||
                   keyPath.endsWith("-paid-kling.mp4"));
        if (!keyPath.startsWith("neuro-replacements/") || !authorizedType) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_REFERENCE_INVALID");
        }
        byte[] mp4=objectStore.get(keyPath);
        int maxBytes=extension.equals("wav") ? MAX_VOICE_BYTES :
                keyPath.endsWith("-paid-kling.mp4") ? MAX_RESULT_BYTES : MAX_VIDEO_BYTES;
        if(mp4==null || mp4.length<256 || mp4.length>maxBytes) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_REFERENCE_MEDIA_INVALID");
        }
        return mp4;
    }

    /** Original complete camera and microphone take from private S3. */
    public byte[] originalVideo(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        if(job.sourceCameraKey==null || objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_ORIGINAL_NOT_ARCHIVED");
        }
        return objectStore.get(job.sourceCameraKey);
    }


    /**
     * Read-only source-copy diagnosis. The 31-Oct paid clip scored 0.978 SSIM
     * versus the source (sampled 2fps / 320x180) and copied every gesture.
     * This deliberately tests only the obvious source replay, NOT whether
     * all newly requested gestures were performed correctly.
     */
    public Map<String,Object> paidActingQuality(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        if(job.sourceCameraKey==null ||
                !(job.providerRequests.containsKey(VIDEO_MODEL_ID) ||
                  job.providerRequests.containsKey(ACTING_TASK)) ||
                objectStore==null || !objectStore.configured())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_ACTING_CHECK_NOT_AVAILABLE");
        try {
            byte[] source=objectStore.get(job.sourceCameraKey);
            byte[] kling=paidKlingPreview(ownerUid,jobId); // paid GenAPI GET or cached direct Kling
            MediaProbe video=probeMp4(kling);
            int expected=job.sceneAssignment==null?VIDEO_DURATION_SECONDS:
                    plannedSceneForJob(job).durationSeconds();
            boolean durationValid=video.video && Double.isFinite(video.seconds) &&
                    video.seconds>=expected-0.7 && video.seconds<=expected+0.7;
            if(!durationValid) {
                // The owner may still download and inspect the paid MP4, but
                // no further billable voice/lip-sync stage is allowed.
                Map<String,Object> result=new LinkedHashMap<>();
                result.put("jobId",jobId);
                result.put("paidCalls",0);
                result.put("copyDetected",false);
                result.put("durationValid",false);
                result.put("actualDurationSeconds",video.seconds);
                result.put("expectedDurationSeconds",expected);
                result.put("check","NEURO_PAID_KLING_DURATION_MISMATCH");
                return result;
            }
            double ssim=measureSourceCopySsim(source,job.cameraMime,kling,
                    isCharacterWorkflow(job)?job.startSeconds:0);
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("jobId",jobId);
            result.put("paidCalls",0);
            result.put("durationValid",true);
            result.put("actualDurationSeconds",video.seconds);
            result.put("expectedDurationSeconds",expected);
            result.put("copyDetected",ssim >= MAX_ACCEPTED_SOURCE_COPY_SSIM);
            result.put("ssim",Math.round(ssim*10000)/10000.0);
            result.put("check",ssim >= MAX_ACCEPTED_SOURCE_COPY_SSIM
                    ? "NEURO_KLING_SOURCE_COPY_DETECTED"
                    : "NOT_NEAR_EXACT_COPY_MANUAL_ACTION_REVIEW_REQUIRED");
            return result;
        } catch(ResponseStatusException error) {
            throw error;
        } catch(Exception error) {
            LOG.warn("Free source-motion review unavailable job={} reason={}",
                    jobId,error.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "NEURO_ACTING_COMPARISON_UNAVAILABLE");
        }
    }

    /** Compare timeline-aligned frames (not superficial matching background). */
    private double measureSourceCopySsim(byte[] source,String sourceMime,byte[] kling)
            throws Exception {
        return measureSourceCopySsim(source,sourceMime,kling,0);
    }

    private double measureSourceCopySsim(byte[] source,String sourceMime,
                                         byte[] kling,double sourceStartSeconds)
            throws Exception {
        if(!Double.isFinite(sourceStartSeconds)||sourceStartSeconds<0||
                sourceStartSeconds>25)
            throw new IOException("NEURO_MOTION_REFERENCE_OFFSET_INVALID");
        Path original=Files.createTempFile("neuro-motion-before-",
                "video/mp4".equals(sourceMime)?".mp4":".webm");
        Path changed=Files.createTempFile("neuro-motion-after-",".mp4");
        try {
            Files.write(original,source);
            Files.write(changed,kling);
            String filter="[0:v]trim=start="+sourceStartSeconds+
                    ":duration=8.8,setpts=PTS-STARTPTS,"+
                    "fps=2,scale=320:180,format=yuv420p[a];"+
                    "[1:v]trim=duration=8.8,setpts=PTS-STARTPTS,"+
                    "fps=2,scale=320:180,format=yuv420p[b];[a][b]ssim";
            Process ffmpeg=new ProcessBuilder("ffmpeg","-hide_banner","-nostdin",
                    "-nostats","-loglevel","info",
                    "-filter_threads","1","-filter_complex_threads","1",
                    "-threads","1","-i",original.toString(),
                    "-threads","1","-i",changed.toString(),
                    "-filter_complex",filter,"-an","-f","null","-")
                    .redirectErrorStream(true).start();
            if(!ffmpeg.waitFor(50,TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IOException("NEURO_ACTING_SSIM_TIMEOUT");
            }
            String diagnostics=new String(ffmpeg.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            if(ffmpeg.exitValue()!=0)throw new IOException("NEURO_ACTING_SSIM_FAILED");
            java.util.regex.Matcher m=java.util.regex.Pattern.compile(
                    "SSIM Y:[^\\r\\n]*?All:([0-9]+(?:\\.[0-9]+)?)").matcher(diagnostics);
            if(!m.find()) throw new IOException("NEURO_ACTING_SSIM_MISSING");
            double score=Double.parseDouble(m.group(1));
            if(!Double.isFinite(score)||score<0||score>1)throw new IOException("NEURO_ACTING_SSIM_INVALID");
            return score;
        }finally{
            Files.deleteIfExists(original);
            Files.deleteIfExists(changed);
        }
    }

    /**
     * Give the owner the actual previously paid Kling MP4 independently
     * from the final lip-synced output, even after a 422. Only GenAPI GET,
     * never a new billable generation request. Cache the result in S3.
     */
    public byte[] paidKlingPreview(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if (job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        String videoModel=videoModelFor(job);
        String id=job.providerRequests.get(videoModel);
        if(CHARACTER_MODE.equals(job.providerRequests.get("character-mode")) &&
                job.providerRequests.containsKey(ACTING_TASK)) {
            return paidCharacterActing(ownerUid,jobId); // S3 only, no paid GET/POST
        }
        if (id==null || id.isBlank() || objectStore==null || !objectStore.configured()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_PAID_KLING_NOT_AVAILABLE");
        }
        String archiveKey="neuro-replacements/"+ownerUid+"/"+jobId+"-paid-kling.mp4";
        try {
            byte[] video;
            try {
                video=objectStore.get(archiveKey);
            }catch(Exception notYetCached){
                video=null;
            }
            if(video==null || video.length<256) {
                String url=completedPaidResultUrl(videoModel,id); // FREE GET existing ID
                video=download(url,MAX_RESULT_BYTES); // FREE GET existing MP4
                MediaProbe info=probeMp4(video);
                // A video can be a valid paid MP4 while failing the promised
                // duration. Let its owner inspect it; the separate quality
                // endpoint blocks any additional paid Lip Sync in that case.
                if(!info.video || !Double.isFinite(info.seconds) ||
                        info.seconds<0.5 || info.seconds>60) {
                    throw new IOException("NEURO_PAID_KLING_INVALID_MEDIA");
                }
                objectStore.put(archiveKey,video,"video/mp4");
            }
            return video;
        }catch(Exception failure){
            String code=paidKlingFailureCode(failure);
            LOG.warn("Could not read existing Kling MP4 job={} providerId={} code={} type={}",
                    jobId,id,code,failure.getClass().getSimpleName());
            HttpStatus status=code.equals("NEURO_PAID_KLING_PROVIDER_NOT_READY") ||
                    code.equals("NEURO_PAID_KLING_PROVIDER_FAILED")
                    ? HttpStatus.CONFLICT : HttpStatus.BAD_GATEWAY;
            throw new ResponseStatusException(status,code);
        }
    }

    /** Stable, URL/credential-free diagnostics for the owner's free read. */
    private String paidKlingFailureCode(Exception failure) {
        String message=String.valueOf(failure.getMessage());
        if(message.startsWith("NEURO_RECOVERY_ORIGINAL_NOT_READY")) {
            return message.matches("(?s).*(?:error|failed|failure|canceled)\\s*$")
                    ? "NEURO_PAID_KLING_PROVIDER_FAILED"
                    : "NEURO_PAID_KLING_PROVIDER_NOT_READY";
        }
        if(message.contains("UNTRUSTED_GENAPI_RESULT_URL"))
            return "NEURO_PAID_KLING_INVALID_RESULT_URL";
        if(message.contains("GENAPI_RESULT_DOWNLOAD_FAILED"))
            return "NEURO_PAID_KLING_REMOTE_DOWNLOAD_FAILED";
        if(message.contains("NEURO_RESULT_INVALID_MP4") ||
                message.contains("NEURO_PAID_KLING_INVALID_MEDIA") ||
                message.contains("NEURO_RESULT_EMPTY"))
            return "NEURO_PAID_KLING_INVALID_MEDIA";
        if(message.startsWith("GENAPI_HTTP_"))
            return "NEURO_PAID_KLING_PROVIDER_GET_FAILED";
        return "NEURO_PAID_KLING_DOWNLOAD_UNAVAILABLE";
    }

    public String originalMime(String ownerUid,String jobId) {
        Job job=loadJobById(jobId);
        if(job==null || !ownerUid.equals(job.ownerUid)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"NEURO_JOB_NOT_FOUND");
        }
        return "video/mp4".equals(job.cameraMime) ? "video/mp4" : "video/webm";
    }

    /** Image-to-video: the first frame anchors identity and room, not old motions. */
    private Map<String,Object> klingJsonReferenceFields(NeuroScenePlan scene, String stillUrl) {
        if (scene == null || stillUrl == null || !stillUrl.startsWith("https://") ||
                !stillUrl.contains("/input.jpg")) {
            throw new IllegalArgumentException("NEURO_KLING_JPEG_REFERENCE_INVALID");
        }
        return Map.of(
                "model",VIDEO_INPUT_REFERENCE_MODE,
                "prompt",scene.videoPrompt().replace("@Video1","@Image1") +
                        " IMPORTANT: fully animate NEW actions after the first still frame.",
                "duration",String.valueOf(scene.durationSeconds()),
                "pro",true,
                "start_image_url",stillUrl
        );
    }

    private byte[] transcodeMedia(byte[] source, String inputExtension,
                                  String outputExtension, boolean video, double startSeconds) throws Exception {
        Path input = Files.createTempFile("hat-neuro-input-", "." + inputExtension);
        Path output = Files.createTempFile("hat-neuro-output-", "." + outputExtension);
        try {
            Files.write(input, source);
            List<String> command = new ArrayList<>(List.of(
                    "ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-nostdin", "-y", "-ss", String.valueOf(startSeconds), "-i", input.toString(),
                    "-t", video ? "10" : "30"));
            if (video) {
                // Kling video editing requires >=720px on BOTH dimensions,
                // H.264 MP4, and 24-60fps. A fallback LiveKit stream may be
                // only 640x360 / 15fps. Normalize it BEFORE the paid request.
                command.addAll(List.of("-map", "0:v:0", "-an",
                        "-vf", "scale=1280:720:force_original_aspect_ratio=decrease:flags=lanczos,"
                                + "pad=1280:720:(ow-iw)/2:(oh-ih)/2,fps=24,setsar=1",
                        "-c:v", "libx264", "-preset", "veryfast", "-crf", "19",
                        "-pix_fmt", "yuv420p", "-movflags", "+faststart"));
            } else {
                command.addAll(List.of("-vn", "-ac", "1", "-ar", "24000",
                        "-c:a", "pcm_s16le"));
            }
            command.add(output.toString());
            Process tool = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!tool.waitFor(90, TimeUnit.SECONDS)) {
                tool.destroyForcibly();
                throw new IOException("FFMPEG_PREPARATION_TIMEOUT");
            }
            if (tool.exitValue() != 0) {
                String diagnostic = new String(tool.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                        .replaceAll("[^\\p{L}\\p{N} _.,:;!()#-]", " ").trim();
                throw new IOException("FFMPEG_PREPARATION_FAILED " +
                        diagnostic.substring(0, Math.min(140, diagnostic.length())));
            }
            long bytes = Files.size(output);
            int max = video ? MAX_VIDEO_BYTES : MAX_VOICE_BYTES;
            if (bytes == 0 || bytes > max) throw new IOException("PREPARED_MEDIA_SIZE_INVALID");
            // Reject too-short or invalid excerpts locally before a paid API POST.
            Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries",
                    "format=duration", "-of", "default=noprint_wrappers=1:nokey=1",
                    output.toString()).start();
            if (!probe.waitFor(12, TimeUnit.SECONDS) || probe.exitValue() != 0) {
                probe.destroyForcibly();
                throw new IOException("PREPARED_MEDIA_PROBE_FAILED");
            }
            double seconds;
            try {
                seconds = Double.parseDouble(new String(probe.getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8).trim());
            } catch (NumberFormatException exception) {
                throw new IOException("PREPARED_MEDIA_DURATION_UNKNOWN", exception);
            }
            if (!Double.isFinite(seconds) || seconds < 9.2) {
                throw new IOException("PREPARED_MEDIA_TOO_SHORT " + seconds + "s");
            }
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(output);
        }
    }



    /**
     * Recover the ALREADY-PAID Lip Sync output without any new generation.
     * The "cut_off" provider option can shorten a valid 10-second Kling video
     * to the voice duration. Recover the original 10-second timeline by using
     * the paid Kling tail and the paid Chatterbox voice, never new POST requests.
     * Keep strict validation: a malformed/empty video cannot be passed off as
     * a complete replacement.
     */
    /** Voice-only audio mux. Zero Lip Sync requests, unchanged Wan video frames. */
    /** Cut only container overhang; the original Wan sound and image remain in sync. */
    private byte[] capGamePhotoDuration(byte[] source) throws Exception {
        Path input=Files.createTempFile("neuro-game-cap-in-", ".mp4");
        Path output=Files.createTempFile("neuro-game-cap-out-", ".mp4");
        try {
            Files.write(input,source);
            Process proc=new ProcessBuilder("ffmpeg","-hide_banner","-loglevel","error","-nostdin","-y",
                "-filter_threads","1","-threads","1","-i",input.toString(),"-t","9.95","-map","0:v:0","-map","0:a:0",
                "-c:v","libx264","-threads:v","1","-preset","veryfast","-crf","20","-c:a","aac","-movflags","+faststart",output.toString())
                .redirectErrorStream(true).start();
            if(!proc.waitFor(90,TimeUnit.SECONDS)){proc.destroyForcibly();throw new IOException("NEURO_GAME_CAP_TIMEOUT");}
            if(proc.exitValue()!=0)throw new IOException("NEURO_GAME_CAP_FAILED");
            byte[] result=Files.readAllBytes(output);verifyPlayableMp4(result,10);return result;
        }finally{Files.deleteIfExists(input);Files.deleteIfExists(output);}
    }

    private byte[] muxWanAndVoice(byte[] acting,byte[] speech,double seconds) throws Exception {
        Path video=Files.createTempFile("neuro-wan-original-", ".mp4");
        Path audio=Files.createTempFile("neuro-voice-aligned-", ".wav");
        Path output=Files.createTempFile("neuro-wan-with-voice-", ".mp4");
        try {
            Files.write(video,acting);
            Files.write(audio,speech);
            List<String> cmd=List.of("ffmpeg","-hide_banner","-loglevel","error",
                    "-nostdin","-y","-i",video.toString(),"-i",audio.toString(),
                    "-map","0:v:0","-map","1:a:0",
                    "-c:v","copy","-c:a","aac","-b:a","160k","-af","apad",
                    "-t",String.valueOf(seconds),"-movflags","+faststart",output.toString());
            Process ff=new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if(!ff.waitFor(90,TimeUnit.SECONDS)) {
                ff.destroyForcibly();
                throw new IOException("NEURO_WAN_VOICE_MUX_TIMEOUT");
            }
            if(ff.exitValue()!=0)
                throw new IOException("NEURO_WAN_VOICE_MUX_FAILED");
            if(Files.size(output)<1000 || Files.size(output)>MAX_RESULT_BYTES)
                throw new IOException("NEURO_WAN_VOICE_MUX_SIZE_INVALID");
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(video);
            Files.deleteIfExists(audio);
            Files.deleteIfExists(output);
        }
    }

    private byte[] recoverPaidLipSyncVideo(Job job, String lipSyncUrl) throws Exception {
        byte[] result = download(lipSyncUrl, MAX_RESULT_BYTES);
        MediaProbe media = probeMp4(result);
        int sceneSeconds = job.sceneAssignment == null ? 10
                : plannedSceneForJob(job).durationSeconds();
        boolean acceptedLength = job.sceneAssignment == null
                ? media.seconds >= 8.0 && media.seconds <= 15.0
                : media.seconds >= sceneSeconds - 0.7 && media.seconds <= sceneSeconds + 0.7;
        if (media.video && media.audio && acceptedLength) {
            if (job.sceneAssignment == null) verifyPlayableMp4(result);
            else verifyPlayableMp4(result, sceneSeconds);
            return result;
        }
        if (!media.video || media.seconds < 3.0 || media.seconds > 15.0) {
            throw new IOException("NEURO_PAID_LIPSYNC_UNRECOVERABLE video=" + media.video +
                    " audio=" + media.audio + " duration=" + media.seconds);
        }
        String videoModel=videoModelFor(job);
        String klingId = job.providerRequests.get(videoModel);
        String voiceId = job.providerRequests.get("chatterbox-speech");
        if ((klingId == null && !job.providerRequests.containsKey(ACTING_TASK))
                || voiceId == null) {
            throw new IOException("NEURO_PAID_LIPSYNC_RECOVERY_IDS_MISSING");
        }
        // Direct Kling produces a separate owner-locked archived MP4; NEVER
        // try to read an official task ID from the GenAPI GET endpoint.
        byte[] kling = CHARACTER_MODE.equals(job.providerRequests.get("character-mode"))
                ? objectStore.get("neuro-replacements/"+job.ownerUid+"/"+job.id+
                    "-paid-kling.mp4")
                : download(completedPaidResultUrl(videoModel,klingId),MAX_RESULT_BYTES);
        String voiceUrl = completedPaidResultUrl("chatterbox-speech", voiceId);
        // Dynamic scenes MUST mux the same pre-aligned voice that Lip Sync
        // received. The raw 12s Chatterbox audio would be cut at 9s here.
        byte[] voice = job.sceneAssignment == null
                ? download(voiceUrl, MAX_RESULT_BYTES)
                : objectStore.get("neuro-replacements/"+job.ownerUid+"/"+job.id+"-lipsync-voice.wav");
        if (voice == null || voice.length < 256) {
            throw new IOException("NEURO_ALIGNED_VOICE_ARCHIVE_MISSING");
        }
        byte[] repaired = composePaidLipSyncWithOriginalTail(result, kling, voice, media.seconds, sceneSeconds);
        if (job.sceneAssignment == null) verifyPlayableMp4(repaired);
        else verifyPlayableMp4(repaired, sceneSeconds);
        LOG.info("Recovered paid Lip Sync without provider POST: job={} lipSyncSeconds={} audioPresent={}",
                job.id, media.seconds, media.audio);
        return repaired;
    }

    private String completedPaidResultUrl(String model, String id) throws Exception {
        JsonNode data = send(baseRequest(GENAPI.resolve("request/get/" + id)).GET().build());
        String status = data.path("status").asText("");
        if (!"success".equalsIgnoreCase(status) && !"completed".equalsIgnoreCase(status)) {
            throw new IOException("NEURO_RECOVERY_ORIGINAL_NOT_READY " + model + " " + status);
        }
        JsonNode output = data.path("result");
        String url = output.isArray() && !output.isEmpty() ?
                output.get(0).asText("") : output.asText("");
        validatedResultUri(url);
        return url;
    }

    /**
     * Keep the actual lip-synced opening, append the remaining edited Kling
     * gestures when cut_off shortened it, and retain the exact Chatterbox
     * voice provided to Lip Sync. No synthesis or billable remote operation.
     */
    private byte[] composePaidLipSyncWithOriginalTail(byte[] lipSync, byte[] kling,
                                                       byte[] voice, double lipSeconds, int sceneSeconds) throws Exception {
        Path lip = Files.createTempFile("neuro-paid-lipsync-", ".mp4");
        Path klingFile = Files.createTempFile("neuro-paid-kling-", ".mp4");
        Path voiceFile = Files.createTempFile("neuro-paid-voice-", ".audio");
        Path output = Files.createTempFile("neuro-paid-recovered-", ".mp4");
        try {
            Files.write(lip, lipSync);
            Files.write(klingFile, kling);
            Files.write(voiceFile, voice);
            double lead = Math.min(sceneSeconds, lipSeconds);
            String standardize = "fps=24,scale=1280:720:force_original_aspect_ratio=decrease,"
                    + "pad=1280:720:(ow-iw)/2:(oh-ih)/2,setsar=1,format=yuv420p,";
            String filter;
            if (lead < sceneSeconds - 0.2) {
                filter = "[0:v]" + standardize + "trim=duration=" + lead +
                        ",setpts=PTS-STARTPTS[lead];" +
                        "[1:v]" + standardize + "trim=start=" + lead +
                        ":duration=" + (sceneSeconds - lead) + ",setpts=PTS-STARTPTS[tail];" +
                        "[lead][tail]concat=n=2:v=1:a=0," +
                        "tpad=stop_mode=clone:stop_duration=" + sceneSeconds + ",trim=duration=" + sceneSeconds + "[v];" +
                        "[2:a]aresample=48000,apad,atrim=duration=" + sceneSeconds + "[a]";
            } else {
                filter = "[0:v]" + standardize +
                        "tpad=stop_mode=clone:stop_duration=" + sceneSeconds + ",trim=duration=" + sceneSeconds + ",setpts=PTS-STARTPTS[v];" +
                        "[2:a]aresample=48000,apad,atrim=duration=" + sceneSeconds + "[a]";
            }
            List<String> command = new ArrayList<>(List.of(
                    "ffmpeg", "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                    "-i", lip.toString(), "-i", klingFile.toString(), "-i", voiceFile.toString(),
                    "-filter_complex", filter,
                    "-map", "[v]", "-map", "[a]", "-t", String.valueOf(sceneSeconds),
                    "-threads", "1", "-filter_complex_threads", "1",
                    "-c:v", "libx264", "-preset", "ultrafast", "-crf", "20", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", output.toString()));
            Process tool = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!tool.waitFor(120, TimeUnit.SECONDS)) {
                tool.destroyForcibly();
                throw new IOException("NEURO_PAID_LIPSYNC_MUX_TIMEOUT");
            }
            if (tool.exitValue() != 0) {
                String details = new String(tool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                String safe = details.replaceAll("[^A-Za-z0-9 _.,:;!()#-]", " ").trim();
                throw new IOException("NEURO_PAID_LIPSYNC_MUX_FAILED " +
                        safe.substring(0, Math.min(180, safe.length())));
            }
            long bytes = Files.size(output);
            if (bytes <= 256 || bytes > MAX_RESULT_BYTES) {
                throw new IOException("NEURO_PAID_LIPSYNC_MUX_SIZE_INVALID " + bytes);
            }
            return Files.readAllBytes(output);
        } finally {
            Files.deleteIfExists(lip);
            Files.deleteIfExists(klingFile);
            Files.deleteIfExists(voiceFile);
            Files.deleteIfExists(output);
        }
    }

    private record MediaProbe(boolean video, boolean audio, double seconds) {}

    private MediaProbe probeMp4(byte[] data) throws Exception {
        if (data == null || data.length < 256) throw new IOException("NEURO_RESULT_EMPTY");
        Path file = Files.createTempFile("neuro-result-check-", ".mp4");
        try {
            Files.write(file, data);
            Process probe = new ProcessBuilder("ffprobe", "-v", "error",
                    "-show_entries", "stream=codec_type",
                    "-show_entries", "format=duration",
                    "-of", "json", file.toString())
                    .redirectErrorStream(true).start();
            if (!probe.waitFor(15, TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                throw new IOException("NEURO_RESULT_MEDIA_PROBE_TIMEOUT");
            }
            if (probe.exitValue() != 0) throw new IOException("NEURO_RESULT_INVALID_MP4");
            JsonNode info = json.readTree(probe.getInputStream().readAllBytes());
            boolean video = false, audio = false;
            for (JsonNode stream : info.path("streams")) {
                video |= "video".equals(stream.path("codec_type").asText());
                audio |= "audio".equals(stream.path("codec_type").asText());
            }
            double duration = info.path("format").path("duration").asDouble(0);
            // Chrome MediaRecorder WebM files frequently have no container
            // duration although video and Opus audio are complete. Real
            // players can be on weak connections, so these 20-30 second
            // recordings must not be rejected as 0 seconds before any paid
            // GenAPI attempt. Derive duration from the final packet time.
            if(!Double.isFinite(duration)||duration<=0)
                duration=probePacketDuration(file);
            return new MediaProbe(video, audio, duration);
        } finally {
            Files.deleteIfExists(file);
        }
    }


    /**
     * Free duration fallback for valid live WebM without a duration header.
     * Read packet timestamps from local FFprobe; never send video to an AI
     * provider or approximate seconds from frame rate alone.
     */
    private double probePacketDuration(Path file) throws Exception {
        Path packetTimes=Files.createTempFile("neuro-packet-duration-", ".csv");
        try {
            Process probe=new ProcessBuilder("ffprobe","-v","error",
                    "-show_entries","packet=pts_time,duration_time",
                    "-of","csv=p=0",file.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(packetTimes.toFile()).start();
            if(!probe.waitFor(15,TimeUnit.SECONDS)){
                probe.destroyForcibly();
                throw new IOException("NEURO_PACKET_DURATION_TIMEOUT");
            }
            if(probe.exitValue()!=0)
                throw new IOException("NEURO_PACKET_DURATION_INVALID");
            double seconds=0;
            for(String line:Files.readAllLines(packetTimes,StandardCharsets.UTF_8)){
                String[] values=line.split(",",-1);
                if(values.length<1)continue;
                try{
                    double start=Double.parseDouble(values[0].trim());
                    double length=values.length>1 && !"N/A".equals(values[1].trim())
                            ? Double.parseDouble(values[1].trim()) : 0;
                    if(Double.isFinite(start)&&start>=0 && start<3600 &&
                            Double.isFinite(length)&&length>=0&&length<60)
                        seconds=Math.max(seconds,start+length);
                }catch(NumberFormatException ignored){}
            }
            return seconds;
        }finally{
            Files.deleteIfExists(packetTimes);
        }
    }

    /**
     * Time-align the paid, cloned voice to the directed 15-second performance.
     * Do not depend on generated narration to include leading silence:
     * explicitly add 1.5s before the first line and pad the goodbye/exit
     * with silence. Uses private S3 + expiring signed URL for the Lip Sync
     * provider to fetch; no new provider request is made at this step.
     */
    private String alignSpeechToActingTimeline(Job job, String voiceUrl, NeuroScenePlan scene,
                                               double speechTempo) throws Exception {
        return alignVerifiedSpeech(job,download(voiceUrl,MAX_VOICE_BYTES),scene,speechTempo);
    }

    private String alignVerifiedSpeech(Job job,byte[] inputBytes,NeuroScenePlan scene,double speechTempo)throws Exception{
        Path source = Files.createTempFile("neuro-voice-render-", ".audio");
        Path output = Files.createTempFile("neuro-voice-render-", ".wav");
        try {
            Files.write(source,inputBytes);
            Process tool = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-nostdin", "-y", "-i", source.toString(), "-vn",
                    "-af", "atempo="+String.format(java.util.Locale.ROOT,"%.5f",speechTempo)+
                            ",adelay="+(scene == null ? 1500 : (int)Math.round(scene.speechStartSeconds()*1000))+",apad",
                    "-t", String.valueOf(scene == null ? VIDEO_DURATION_SECONDS : scene.durationSeconds()),
                    "-ac", "1", "-ar", "24000", "-c:a", "pcm_s16le",
                    output.toString()).redirectErrorStream(true).start();
            if (!tool.waitFor(40,TimeUnit.SECONDS)) {
                tool.destroyForcibly();
                throw new IOException("NEURO_ALIGNED_VOICE_TIMEOUT");
            }
            if (tool.exitValue() != 0) throw new IOException("NEURO_ALIGNED_VOICE_INVALID");
            long bytes=Files.size(output);
            if (bytes<10000 || bytes>MAX_VOICE_BYTES) {
                throw new IOException("NEURO_ALIGNED_VOICE_SIZE_INVALID");
            }
            String keyPath="neuro-replacements/"+job.ownerUid+"/"+job.id+"-lipsync-voice.wav";
            byte[] aligned=Files.readAllBytes(output);
            if(gamePhotoMode(job)){
                var intervals=new java.util.ArrayList<String>();
                double end=lastAudibleWavSecond(aligned,intervals);
                if(!intervals.isEmpty())job.providerRequests.put("__diag.intervals",String.join(", ",intervals));
                if(end>0)job.providerRequests.put("__diag.gameSpeechEndSeconds",
                        String.format(java.util.Locale.ROOT,"%.1f",end));
            }
            objectStore.put(keyPath,aligned,"audio/wav");
            return cleanGenApiInputUrl(job,keyPath,"wav");
        } finally {
            Files.deleteIfExists(source);
            Files.deleteIfExists(output);
        }
    }

    /** PCM speech energy from the exact aligned WAV passed to Wan.
     * Use an approximate audible endpoint, not the padded file duration. */
    static double lastAudibleWavSecond(byte[] wav)throws Exception{
        return lastAudibleWavSecond(wav,null);
    }
    private static double lastAudibleWavSecond(byte[] wav,List<String> ranges)throws Exception{
        try(var stream=javax.sound.sampled.AudioSystem.getAudioInputStream(new java.io.ByteArrayInputStream(wav))){
            var format=stream.getFormat();
            if(format.getChannels()!=1||format.getSampleSizeInBits()!=16||format.isBigEndian())return 0;
            int samples=Math.max(1,Math.round(format.getSampleRate()/10));
            byte[] frame=new byte[2*samples];
            double last=0,first=-1;int index=0,n;
            while((n=stream.readNBytes(frame,0,frame.length))>1){
                double energy=0;
                for(int i=0;i+1<n;i+=2){
                    short sample=(short)((frame[i]&255)|(frame[i+1]<<8));
                    double value=sample/32768.0;energy+=value*value;
                }
                if(Math.sqrt(energy/(n/2))>.012){
                    double at=index/format.getSampleRate();
                    if(first<0||at-last>=.28){
                        if(first>=0&&ranges!=null)ranges.add(String.format(java.util.Locale.ROOT,"%.1f-%.1f",first,last));
                        first=at;
                    }
                    last=(index+n/2)/format.getSampleRate();
                }
                index+=n/2;
            }
            if(first>=0&&ranges!=null)ranges.add(String.format(java.util.Locale.ROOT,"%.1f-%.1f",first,last));
            return last;
        }
    }

    /**
     * Reject the exact failure seen in the owner's 29-Oct MP4: almost all
     * speech crammed into 2.6 seconds followed by silence. This local
     * speech-energy gate costs zero additional GenAPI requests.
     * It cannot validate pronunciation or acting; that still needs visual
     * and listening review of the actual generated file.
     */
    // Legacy 15-second owner pilot and its quality regression test use the original gate.
    private void verifyExpressiveSpeechDuration(String voiceUrl) throws Exception {
        verifyExpressiveSpeechDuration(voiceUrl, null);
    }

    private double verifyExpressiveSpeechDuration(String voiceUrl, NeuroScenePlan scene) throws Exception {
        return verifyExpressiveSpeechDuration(voiceUrl,scene,MAX_SAFE_SPEECH_TEMPO);
    }
    private double verifyExpressiveSpeechDuration(String voiceUrl, NeuroScenePlan scene,double maxTempo) throws Exception {
        return verifySpeechBytes(download(voiceUrl,MAX_VOICE_BYTES),scene,maxTempo);
    }

    private double verifySpeechBytes(byte[] voiceBytes,NeuroScenePlan scene,double maxTempo)throws Exception{
        Path input = Files.createTempFile("neuro-speech-", ".audio");
        Path decoded = Files.createTempFile("neuro-speech-", ".pcm");
        try {
            Files.write(input, voiceBytes);
            Process ffmpeg = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error",
                    "-nostdin", "-y", "-i", input.toString(), "-vn", "-ar", "8000",
                    "-ac", "1", "-f", "s16le", decoded.toString()).redirectErrorStream(true).start();
            if (!ffmpeg.waitFor(30, TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IOException("NEURO_SPEECH_DECODE_TIMEOUT");
            }
            if (ffmpeg.exitValue() != 0) {
                throw new IOException("NEURO_SPEECH_DECODE_FAILED");
            }
            byte[] pcm = Files.readAllBytes(decoded);
            // 0.1s frames of mono 8kHz signed 16bit PCM.
            int frameSize = 800 * 2;
            int activeFrames = 0;
            double lastActiveSeconds = 0;
            for (int offset=0; offset + frameSize <= pcm.length; offset+=frameSize) {
                double squares = 0;
                for (int j=offset; j < offset+frameSize; j+=2) {
                    int low = pcm[j] & 0xFF;
                    int high = pcm[j+1];
                    short sample = (short)((high << 8) | low);
                    double normalized = sample / 32768.0;
                    squares += normalized * normalized;
                }
                double rms = Math.sqrt(squares / 800.0);
                if (rms > 0.012) {
                    activeFrames++;
                    lastActiveSeconds = (offset + frameSize) / 16000.0;
                }
            }
            int minimumVoicedFrames = scene == null ? 35 : Math.max(10,
                    Math.min(60, scene.spokenText().split("\\s+").length * 3));
            boolean game=scene!=null&&scene.videoPrompt().contains("three photographs");
            if(game)minimumVoicedFrames=Math.max(2,Math.min(24,scene.spokenText().split("\\s+").length+1));
            double minimumLastSpeech = scene == null ? 4.2 : game?.20:.9;
            double maximumVoiceSeconds = scene == null ? 16
                    : scene.durationSeconds() - scene.speechStartSeconds();
            // The provider can return several seconds of trailing SILENCE.
            // The 4-10s scene is later aligned and trimmed by FFmpeg. Reject
            // speech that would actually be CUT OFF, not an MP3/WAV silence tail.
            // The existing 15s legacy pilot retains its original strict gate.
            double fileSeconds = pcm.length / 16000.0;
            boolean tooShortOrSilent = activeFrames < minimumVoicedFrames ||
                    lastActiveSeconds < minimumLastSpeech;
            // Never mistake the padded file's total duration for speech duration.
            // If active words extend beyond a dynamic scene, use restrained,
            // pitch-preserving atempo in the ACTUAL audio sent to Lip Sync.
            // Reserving 0.10s keeps the last consonant clear of the scene cut.
            double speechTempo = scene == null ? 1.0 :
                    Math.max(1.0, (lastActiveSeconds + 0.10) / maximumVoiceSeconds);
            boolean exceedsSceneWindow = scene == null
                    ? fileSeconds > maximumVoiceSeconds + 0.25
                    : speechTempo > maxTempo;
            if(game)LOG.info("NEURO_VOICE_TIMING voicedFrames={} speechEnd={} duration={} tempo={}",activeFrames,lastActiveSeconds,fileSeconds,speechTempo);
            if(game&&(tooShortOrSilent||exceedsSceneWindow)){
                throw new IOException((tooShortOrSilent?"NEURO_SPEECH_SILENT":"NEURO_SPEECH_TOO_LONG")+
                        " voiced="+(activeFrames/10.0)+"s lastSpeech="+lastActiveSeconds+
                        "s fullFile="+fileSeconds+"s; video not ordered");
            }
            if (tooShortOrSilent || exceedsSceneWindow) {
                throw new IOException("NEURO_SPEECH_TOO_FAST_OR_SILENT voiced=" +
                        (activeFrames/10.0) + "s lastSpeech=" + lastActiveSeconds +
                        "s fullFile=" + fileSeconds + "s available=" + maximumVoiceSeconds +
                        "s requiredTempo=" + speechTempo +
                        "; no expensive video ordered");
            }
            return speechTempo;
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(decoded);
        }
    }

    /**
     * Never announce a completed AI replacement for a broken/silent MP4.
     * The synced clip must contain both playable video and an audible track.
     * This check is local and free; it never calls GenAPI.
     */
    private void verifyPlayableMp4(byte[] data) throws Exception {
        MediaProbe info = probeMp4(data);
        if (!info.video || !info.audio || info.seconds < 8.0 || info.seconds > 15.0) {
            throw new IOException("NEURO_RESULT_MISSING_VIDEO_AUDIO_OR_DURATION video=" +
                    info.video + " audio=" + info.audio + " duration=" + info.seconds);
        }
    }

    private void verifyPlayableMp4(byte[] data, int expectedSeconds) throws Exception {
        MediaProbe info = probeMp4(data);
        if (!info.video || !info.audio || info.seconds < expectedSeconds - 0.7
                || info.seconds > expectedSeconds + 0.7) {
            throw new IOException("NEURO_SCENE_RESULT_LENGTH_OR_TRACKS_INVALID video=" +
                    info.video + " audio=" + info.audio + " duration=" + info.seconds +
                    " expected=" + expectedSeconds);
        }
    }

    // An accepted paid task can outlive the response socket. Accept only an ID
    // at a one-use capability URL. The result is always fetched via authenticated GET.
    private final Map<String, java.util.concurrent.CompletableFuture<String>> wanReceipts = new ConcurrentHashMap<>();

    private static String receiptHash(String token) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private boolean hasWanReceiptSlot(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT wan_receipt_hash IS NOT NULL FROM neuro_replacement_job WHERE job_id=?",Boolean.class,id));
    }

    private void resumeWanReceipt(Job job) {
        try {
            long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(receiptMillis(job));
            while(true) {
                String id=jdbc.queryForObject("SELECT wan_receipt_id FROM neuro_replacement_job WHERE job_id=?",String.class,job.id);
                if(id!=null && id.matches("[0-9]{1,25}")){
                    job.providerRequests.put(WAN_VIDEO_MODEL_ID,id);
                    job.submittingModel=null;
                    job.state="processing";
                    job.error=null;
                    persist(job);
                    // The existing-ID branch can only poll and finish this exact clip.
                    processGenApiVisualReference(job,objectStore.get(job.sourceCameraKey),job.cameraMime,
                            null,job.voiceMime);
                    return;
                }
                long left=TimeUnit.NANOSECONDS.toMillis(until-System.nanoTime());
                if(left<=0)break;
                Thread.sleep(Math.min(5000,left));
            }
            throw new IOException("NEURO_GAME_PROVIDER_STATUS_UNCERTAIN");
        } catch(InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch(Exception unavailable) {
            LOG.warn("NEURO_RECOVERY_FAILED order={} stageCode={} cause={}",job.id,gameErrorCode(unavailable),transportKind(unavailable));
            job.state="interrupted";
            job.error="NEURO_GAME_PROVIDER_STATUS_UNCERTAIN";
            checkpoint(job);
        }
    }

    // A late receipt can arrive after the foreground timeout, on another instance
    // or during a deploy. Claim this saved ID once. Never restart the paid pipeline.
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=10000,initialDelay=20000)
    public void resumeLateGameReceipts(){
        if(jdbc==null || objectStore==null || !objectStore.configured())return;
        for(String id:jdbc.queryForList("""
            SELECT job_id FROM neuro_replacement_job
             WHERE state IN ('failed','interrupted') AND submitting_model=?
               AND wan_receipt_id IS NOT NULL AND room_id LIKE ?
               AND updated_at>now()-interval '1 day' LIMIT 16
            """,String.class,WAN_VIDEO_MODEL_ID,GAME_PHOTO_PREFIX+"%")){
            Job job=loadJobById(id);
            if(!gamePhotoMode(job) || !WAN_VIDEO_MODEL_ID.equals(videoModelFor(job)) ||
                    job.providerRequests.containsKey(WAN_VIDEO_MODEL_ID))continue;
            if(jdbc.update("""
                UPDATE neuro_replacement_job SET state='processing',error_message=NULL,updated_at=now()
                 WHERE job_id=? AND state IN ('failed','interrupted') AND submitting_model=?
                   AND wan_receipt_id IS NOT NULL
                """,id,WAN_VIDEO_MODEL_ID)!=1)continue;
            byRoom.put(job.roomId,job);
            executorFor(job).execute(()->resumeWanReceipt(job));
        }
    }

    public boolean receiveWanId(String token, String id) {
        if (token == null || token.length()!=64 || id==null || !id.matches("[0-9]{1,25}")) return false;
        if(!token.matches("[0-9a-f]{64}"))return false;
        var pending=wanReceipts.get(token);
        if(jdbc!=null){
            int changed=jdbc.update("""
                UPDATE neuro_replacement_job SET wan_receipt_id=?
                WHERE wan_receipt_hash=? AND (wan_receipt_id IS NULL OR wan_receipt_id=?)
                  AND updated_at>now()-interval '2 hours'
                """,id,receiptHash(token),id);
            if(changed!=1)return false;
        }
        boolean accepted=pending==null ? jdbc!=null : pending.complete(id)||id.equals(pending.getNow(null));
        // This is only a wake-up. The provider GET remains the authority for status,
        // result URL and errors, even if the notice is repeated or arrives early.
        if(accepted){
            LOG.info("NEURO_WAN_CALLBACK request_id={} liveWaiter={}",id,pending!=null);
            var waiter=wanStatusWaiters.get(id);
            if(waiter!=null)waiter.countDown();
        }
        return accepted;
    }

    static String gameFile(String type,byte[] bytes) throws IOException {
        boolean wav="audio/wav".equals(type);
        if(bytes==null || bytes.length<(wav?10000:2048) || bytes.length>(wav?MAX_VOICE_BYTES:8*1024*1024) ||
                (wav ? !("RIFF".equals(new String(bytes,0,4,StandardCharsets.US_ASCII)) &&
                        "WAVE".equals(new String(bytes,8,4,StandardCharsets.US_ASCII)))
                     : !"image/jpeg".equals(type) || bytes[0]!=(byte)0xff || bytes[1]!=(byte)0xd8 || bytes[2]!=(byte)0xff))
            throw new IOException("NEURO_GAME_MEDIA_INPUT_INVALID");
        return "data:"+type+";base64,"+java.util.Base64.getEncoder().encodeToString(bytes);
    }

    private Map<String,Object> gameWanFiles(Job job,Map<String,Object> fields) throws IOException {
        String prefix="neuro-replacements/"+job.ownerUid+"/"+job.id;
        String sample=preparedSample(job.sourceCameraKey)?job.sourceCameraKey:prefix;
        List<String> images=new ArrayList<>(3);
        for(int i=0;i<3;i++)
            images.add(gameFile("image/jpeg",objectStore.get(sample+"-photo-"+i+"-kling-still.jpg")));
        var body=new LinkedHashMap<>(fields);
        body.put("image_urls",images);
        if(fields.containsKey("audio_urls"))body.put("audio_urls",List.of(gameFile("audio/wav",objectStore.get(prefix+"-lipsync-voice.wav"))));
        return body;
    }

    // The UI estimate includes preparation, but a slow queue or speech service
    // must NEVER cancel the video. The response window starts at the Wan handoff.
    // Preserve the start on recovery. Also accept late IDs through the webhook.
    private long receiptMillis(Job job) {
        if(jdbc==null)return 360000L;
        Long remaining=jdbc.queryForObject("""
            SELECT CAST(EXTRACT(EPOCH FROM (COALESCE(
                (provider_requests->>'__diag.wanHandoff')::timestamptz,now())
                + interval '6 minutes' - now()))*1000 AS bigint)
            FROM neuro_replacement_job WHERE job_id=?
            """,Long.class,job.id);
        return Math.max(1L,Math.min(360000L,remaining==null?1L:remaining));
    }

    private String submitGameWan(Job job, Map<String,?> fields) throws Exception {
        return submitGameWanFiles(job,fields,null);
    }

    private String submitGameWanFiles(Job job, Map<String,?> fields,Map<String,?> urls) throws Exception {
        // One deadline for upload, any verified fallback, and waiting for a missing ID.
        // After an ID is known the paid generation is always allowed to finish.
        String token=(UUID.randomUUID().toString()+UUID.randomUUID()).replace("-","");
        var receipt=new java.util.concurrent.CompletableFuture<String>();
        Map<String,Object> payload=new LinkedHashMap<>(fields);
        payload.put("callback_url",URI.create(referencePublicOrigin.trim()).resolve(
                "/api/v2/public/neuro-references/"+token+"/wan-id").toString());
        if(jdbc!=null && jdbc.update("""
                UPDATE neuro_replacement_job SET wan_receipt_hash=?,
                    provider_requests=jsonb_set(provider_requests,'{__diag.wanHandoff}',to_jsonb(now()),true)
                WHERE job_id=? AND wan_receipt_hash IS NULL AND submitting_model=?
                """,receiptHash(token),job.id,WAN_VIDEO_MODEL_ID)!=1)
            throw new IOException("NEURO_GAME_PROVIDER_STATUS_UNCERTAIN");
        long began=System.nanoTime();
        job.providerRequests.put("__diag.wanHandoff",java.time.Instant.now().toString());
        long until=began+TimeUnit.MILLISECONDS.toNanos(receiptMillis(job));
        wanReceipts.put(token,receipt);
        try {
            try {
                try {
                    return submitJson(WAN_VIDEO_MODEL_ID,payload,until,job);
                } catch(IOException refused) {
                    // Only a definitive validation rejection, never an ambiguous connection loss.
                    String reason=String.valueOf(refused.getMessage());
                    boolean fileRejected=reason.contains("GENAPI_HTTP_413 ") ||
                            (reason.contains("GENAPI_HTTP_422 ") &&
                            (reason.contains("image_urls") || reason.contains("audio_urls")));
                    if(urls==null || !fileRejected || receipt.isDone())throw refused;
                    LOG.warn("WAN file validation rejected job={} checking URL fallback",job.id);
                    try {
                        for(Object img:(List<?>)urls.get("image_urls"))
                            checkGenApiMediaDownload((String)img,"image/jpeg",until);
                        for(Object audio:(List<?>)(urls.containsKey("audio_urls")?urls.get("audio_urls"):List.of()))
                            checkGenApiMediaDownload((String)audio,"audio/wav",until);
                    } catch(InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw stopped;
                    } catch(Exception invalid) {
                        // The file submission was explicitly rejected. No second POST was sent.
                        throw new IOException("NEURO_GAME_LINK_PREFLIGHT_FAILED",invalid);
                    }
                    if(receipt.isDone())return receipt.get();
                    payload.putAll(urls);
                    return submitJson(WAN_VIDEO_MODEL_ID,payload,until,job);
                }
            } catch(IOException lost) {
                if("NEURO_GAME_LINK_PREFLIGHT_FAILED".equals(lost.getMessage()) ||
                        "NEURO_GAME_VIDEO_SUBMISSION_DEADLINE".equals(lost.getMessage()))throw lost;
                if (lost.getMessage()!=null && lost.getMessage().contains("GENAPI_HTTP_4")
                        && !lost.getMessage().contains("GENAPI_HTTP_408")) throw lost;
                job.stage="Wan 3: ждём подтверждение уже отправленного заказа";
                String kind=transportKind(lost);
                long spent=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began);
                job.providerRequests.put("__diag.wanTransport",kind);
                job.providerRequests.put("__diag.wanSendMs",String.valueOf(spent));
                checkpoint(job);
                LOG.warn("WAN receipt pending job={} cause={} elapsedMs={} (no resubmit)",job.id,kind,spent);
                try {
                    while(true){
                        long left=until-System.nanoTime();
                        try{
                            String received=receipt.get(Math.max(1,Math.min(left,TimeUnit.SECONDS.toNanos(4))),TimeUnit.NANOSECONDS);
                            LOG.info("NEURO_WAN_ID order={} source=callback request_id={}",job.id,received);
                            return received;
                        }
                        catch(java.util.concurrent.TimeoutException waiting){
                            // A different replica may have accepted the callback.
                            if(jdbc!=null){
                                try{
                                    String saved=jdbc.queryForObject("SELECT wan_receipt_id FROM neuro_replacement_job WHERE job_id=?",String.class,job.id);
                                    if(saved!=null && saved.matches("[0-9]{1,25}")){
                                        LOG.info("NEURO_WAN_ID order={} source=database request_id={}",job.id,saved);
                                        return saved;
                                    }
                                }catch(org.springframework.dao.DataAccessException temporary){
                                    LOG.warn("WAN receipt read deferred job={}",job.id);
                                }
                            }
                            if(System.nanoTime()>=until)throw waiting;
                        }
                    }
                } catch(java.util.concurrent.TimeoutException timeout) {
                    LOG.warn("NEURO_WAN_NO_ID order={} elapsedMs={} cause={}",job.id,(System.nanoTime()-began)/1000000L,kind);
                    throw new IOException("NEURO_GAME_PROVIDER_STATUS_UNCERTAIN",lost);
                }
            }
        } finally {
            wanReceipts.remove(token,receipt);
        }
    }

    static String gameErrorCode(Throwable failure){
        var m=java.util.regex.Pattern.compile("^(NEURO_[A-Z0-9_]{1,80})(?: |$)").matcher(String.valueOf(failure.getMessage()));
        return m.find()?m.group(1):"-";
    }
    private static void gameStep(Job job,String step){
        if(!gamePhotoMode(job))return;
        job.providerRequests.put("__diag.gameStep",step);
        LOG.info("NEURO_STEP order={} step={}",job.id,step);
    }
    // Only count bytes supplied to Java HTTP, never inspect them. This is
    // deliberately distinct from receiving HTTP headers or an accepted ID.
    static final class UploadProbe implements HttpRequest.BodyPublisher {
        final HttpRequest.BodyPublisher source;
        final java.util.concurrent.atomic.AtomicLong bytes=new java.util.concurrent.atomic.AtomicLong();
        volatile boolean complete;
        UploadProbe(HttpRequest.BodyPublisher source){this.source=source;}
        public long contentLength(){return source.contentLength();}
        public void subscribe(java.util.concurrent.Flow.Subscriber<? super java.nio.ByteBuffer> next){
            source.subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>(){
                public void onSubscribe(java.util.concurrent.Flow.Subscription s){next.onSubscribe(s);}
                public void onNext(java.nio.ByteBuffer b){bytes.addAndGet(b.remaining());next.onNext(b);}
                public void onError(Throwable t){next.onError(t);}
                public void onComplete(){complete=true;next.onComplete();}
            });
        }
    }

    // Log bounded categories only. Raw messages can contain signed URLs and media.
    static String transportKind(Throwable failure) {
        for(Throwable e=failure;e!=null && e.getCause()!=e;e=e.getCause()){
            String msg=String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
            var code=java.util.regex.Pattern.compile("GENAPI_(?:HTTP_[1-5][0-9]{2}|REQUEST_ID_MISSING|AMBIGUOUS_RESPONSE|EMPTY_RESPONSE)\\b").matcher(String.valueOf(e.getMessage()));
            if(code.find())return code.group();
            if(e instanceof java.net.http.HttpConnectTimeoutException)return "CONNECT_TIMEOUT";
            if(e instanceof java.net.http.HttpTimeoutException)return "RESPONSE_TIMEOUT";
            if(e instanceof java.net.UnknownHostException)return "DNS_FAILURE";
            if(e instanceof java.net.ConnectException)return "CONNECT_FAILED";
            if(e instanceof javax.net.ssl.SSLException)return "TLS_FAILURE";
            if(msg.contains("connection reset"))return "CONNECTION_RESET";
            if(msg.contains("goaway"))return "HTTP2_GOAWAY";
            if(msg.contains("stream reset")||msg.contains("rst_stream"))return "HTTP2_RESET";
            if(msg.contains("header parser"))return "INCOMPLETE_HTTP_HEADERS";
            if(msg.contains("broken pipe"))return "BROKEN_PIPE";
            if(e instanceof java.io.EOFException || msg.contains("end of stream"))return "EARLY_EOF";
        }
        return failure.getClass().getSimpleName();
    }

    private String submitJson(String model, Map<String, ?> fields) throws Exception {
        return submitJson(model,fields,null,null);
    }

    private String submitJson(String model, Map<String, ?> fields,Long deadline,Job wan) throws Exception {
        String body = json.writeValueAsString(fields);
        var publisher=HttpRequest.BodyPublishers.ofString(body,StandardCharsets.UTF_8);
        UploadProbe progress=wan==null?null:new UploadProbe(publisher);
        HttpRequest request = baseRequest(GENAPI.resolve("networks/" + model))
                .timeout(remainingTime(deadline,WAN_VIDEO_MODEL_ID.equals(model) ? Duration.ofMinutes(6) : Duration.ofSeconds(100)))
                .header("Content-Type", "application/json")
                .POST(progress==null?publisher:progress).build();
        long started=System.nanoTime();
        if(wan!=null)LOG.info("NEURO_WAN_POST order={} bytes={} mode={}",wan.id,publisher.contentLength(),
            body.contains(";base64,")?"direct":"links");
        try {
            return requestId(send(request,wan));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw stopped;
        } catch (Exception error) {
            throw new IOException("GenAPI " + model + " submission: " + error.getMessage(), error);
        }finally{
            if(wan!=null)LOG.info("NEURO_WAN_TRANSFER order={} suppliedBytes={} expectedBytes={} bodyComplete={} elapsedMs={}",
                wan.id,progress.bytes.get(),progress.contentLength(),progress.complete,(System.nanoTime()-started)/1000000L);
        }
    }

    private String submitMultipart(String model, Map<String, String> fields, String fileField,
                                   String name, String mime, byte[] data) throws Exception {
        String boundary = "hot-hat-" + UUID.randomUUID();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            write(bytes, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() +
                    "\"\r\n\r\n" + field.getValue() + "\r\n");
        }
        write(bytes, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + fileField +
                "\"; filename=\"" + name + "\"\r\nContent-Type: " + mime + "\r\n\r\n");
        bytes.write(data);
        write(bytes, "\r\n--" + boundary + "--\r\n");
        HttpRequest request = baseRequest(GENAPI.resolve("networks/" + model))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray())).build();
        try {
            return requestId(send(request));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw stopped;
        } catch (Exception error) {
            throw new IOException("GenAPI " + model + " submission: " + error.getMessage(), error);
        }
    }

    private void write(ByteArrayOutputStream bytes, String str) throws IOException {
        bytes.write(str.getBytes(StandardCharsets.UTF_8));
    }

    private HttpRequest.Builder baseRequest(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(100))
                .header("Authorization", "Bearer " + key).header("Accept", "application/json");
    }

    private JsonNode send(HttpRequest request) throws Exception {return send(request,null);}
    private JsonNode send(HttpRequest request,Job wan) throws Exception {
        HttpResponse<String> response;
        for(int attempt=0;;attempt++){
            try{
                response=http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if(wan!=null)LOG.info("NEURO_WAN_RESPONSE order={} http={} attempt={}",wan.id,response.statusCode(),attempt+1);
                break;
            }catch(java.net.ConnectException | java.net.UnknownHostException | java.net.http.HttpConnectTimeoutException beforeSend){
                if(attempt>=2 || !"POST".equals(request.method()))throw beforeSend;
                LOG.warn("GenAPI connection not established order={} cause={} retry={}",wan==null?"-":wan.id,transportKind(beforeSend),attempt+1);
                Thread.sleep(350L << attempt);
            }
        }
        JsonNode data;
        try { data=json.readTree(response.body()); }
        catch(com.fasterxml.jackson.core.JsonProcessingException badBody){
            throw new IOException("GENAPI_HTTP_"+response.statusCode()+" INVALID_JSON");
        }
        if (data==null || data.isMissingNode()) throw new IOException("GENAPI_HTTP_"+response.statusCode()+" GENAPI_EMPTY_RESPONSE");
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // GenAPI 422 is a field validation failure: errors_validation
            // wins over generic "error"/"message". The former code checked
            // errorCode first and silently hid the actionable field details.
            String reason=response.statusCode()==422 ? validationDetails(data) : errorCode(data);
            if (reason.isBlank()) reason=errorCode(data);
            if (reason.isBlank()) reason="provider rejected request without validation details";
            if(response.body().contains("base64,")){
                // Preserve the field name, never echo the uploaded media in a diagnostic.
                String fieldNames=data.path("errors_validation").toString();
                reason=fieldNames.contains("image_urls")?"image_urls invalid":
                        fieldNames.contains("audio_urls")?"audio_urls invalid":"file validation failed";
            }
            if(data.hasNonNull("request_id")){
                if(request.method().equals("POST") && request.uri().equals(GENAPI.resolve("networks/"+WAN_VIDEO_MODEL_ID))
                        && data.path("request_id").asText("").matches("[0-9]{1,25}"))
                    return data; // Verify with GET even if the gateway returned a 5xx.
                throw new IOException("GENAPI_AMBIGUOUS_RESPONSE");
            }
            throw new IOException("GENAPI_HTTP_" + response.statusCode() + " " + reason);
        }
        return data;
    }

    /**
     * GenAPI's documented 422 envelope uses "errors_validation" (not the
     * usual FastAPI "detail"). Never persist raw error JSON or rejected
     * parameter VALUES: validation bodies can echo signed S3 URLs, prompts
     * and user data.
     */
    private String validationDetails(JsonNode data) {
        if (data == null || data.isNull()) return "";
        List<String> reasons = new ArrayList<>();
        JsonNode documented = data.path("errors_validation");
        if (!documented.isMissingNode() && !documented.isNull()) {
            collectValidationDetails(documented, reasons, 0, "errors_validation");
            if (reasons.isEmpty()) {
                return "GenAPI errors_validation returned without field descriptions";
            }
        }
        for (String name : new String[]{"detail", "errors", "validation_errors", "issues"}) {
            collectValidationDetails(data.path(name), reasons, 0, "");
        }
        String safe = String.join("; ", reasons);
        return safe.substring(0, Math.min(260, safe.length()));
    }

    private void collectValidationDetails(JsonNode node, List<String> reasons,
                                          int depth, String field) {
        if (node == null || node.isNull() || node.isMissingNode() ||
                depth > 6 || reasons.size() >= 5) return;
        if (node.isArray()) {
            for (JsonNode child : node) collectValidationDetails(child, reasons, depth + 1, field);
            return;
        }
        if (node.isObject()) {
            String location=field;
            JsonNode loc=node.path("loc");
            if (loc.isArray() && !loc.isEmpty()) {
                JsonNode tail=loc.get(loc.size()-1);
                if (tail.isTextual()) location=safeValidationField(tail.asText());
            }
            String message="";
            for(String name:new String[]{"msg","message","type","code","_errors"}) {
                JsonNode candidate=node.path(name);
                if (candidate.isTextual() && !candidate.asText("").isBlank()) {
                    message=candidate.asText("");
                    break;
                }
            }
            if (!message.isBlank()) {
                reasons.add(location+": "+safeValidationMessage(message));
            }
            node.fields().forEachRemaining(entry -> {
                String key=entry.getKey();
                if ("input".equals(key) || "value".equals(key) || "context".equals(key)
                        || "ctx".equals(key) || "url".equals(key)
                        || "prompt".equals(key) && !"errors_validation".equals(field)
                        || "loc".equals(key)) return;
                JsonNode child=entry.getValue();
                // The documented envelope contains one entry per named
                // *field*. Never record untrusted textual request values.
                if ("msg".equals(key) || "message".equals(key) || "type".equals(key)
                        || "code".equals(key) || "_errors".equals(key)
                        || "error".equals(key) || "errors_validation".equals(key)) return;
                String subfield="errors_validation".equals(field) || field.isBlank()
                        ? safeValidationField(key) : field+"."+safeValidationField(key);
                if(child.isTextual()) {
                    if (reasons.size()<5) reasons.add(subfield+": "+
                            safeValidationMessage(child.asText()));
                } else if(child.isArray() || child.isObject()) {
                    collectValidationDetails(child,reasons,depth+1,subfield);
                }
            });
            return;
        }
        if (node.isTextual() && !node.asText("").isBlank()) {
            reasons.add(field+": "+safeValidationMessage(node.asText()));
        }
    }

    private String safeValidationField(String field) {
        String clean=field.replaceAll("[^a-zA-Z0-9_-]","").trim();
        return clean.isBlank() ? "field" : clean.substring(0, Math.min(40,clean.length()));
    }

    /**
     * GenAPI's asynchronous status response has a descriptive error string.
     * The synchronous HTTP 422 validator intentionally limits diagnostics
     * to 110 chars, but using that limit here cut the 31-Oct failed
     * request 57031657 mid-word ("неприем…"), concealing whether the
     * provider referred to input validation or content restrictions.
     *
     * Only return a sanitized TEXT message: never serialize raw provider
     * input, URLs, credentials, reference tokens or personal video data.
     * Does not issue any paid POST or mutate a persisted job.
     */
    private String safeProviderStatusMessage(String message) {
        if(message==null||message.isBlank())return "";
        String safe=message.replaceAll("(?i)https?://\\S+","[redacted-url]")
                .replaceAll("(?i)(bearer|token|secret|key|password|signature|api_key)\\s*[:=]\\s*\\S+",
                        "[redacted-credential]")
                .replaceAll("[^\\p{L}\\p{N} _.,:;!()#=/-]"," ").trim();
        return safe.substring(0,Math.min(safe.length(),480));
    }

    private String safeValidationMessage(String message) {
        // Drop complete URLs, authorization secrets and provider echoed values.
        String safe=message.replaceAll("(?i)https?://\\S+","[redacted-url]")
                .replaceAll("(?i)(bearer|token|secret|key)\\s*[:=]\\s*\\S+","[redacted-credential]")
                .replaceAll("[^\\p{L}\\p{N} _.,:;!()#=/-]"," ").trim();
        return safe.substring(0,Math.min(110,safe.length()));
    }

    private String requestId(JsonNode data) throws IOException {
        String id = data.path("request_id").asText("");
        if (id.isBlank()) id = data.path("id").asText("");
        if (!id.matches("[a-zA-Z0-9_-]{1,100}")) throw new IOException("GENAPI_REQUEST_ID_MISSING");
        return id;
    }

    /**
     * Exactly-once guard for each billable stage: after a deploy use the saved
     * GenAPI request ID and GET its result; never submit a second paid POST.
     * Persist an ambiguous-submission checkpoint BEFORE sending a paid POST.
     */
    private String paidStage(Job job, String model, Callable<String> submit) throws Exception {
        String existing = job.providerRequests.get(model);
        if (existing != null && !existing.isBlank()) return awaitResult(job, model, existing);
        if (job.submittingModel != null) {
            throw new IOException("PAID_SUBMISSION_UNCERTAIN_"+job.submittingModel+
                    " — automatic re-submission forbidden");
        }
        job.submittingModel = model;
        persist(job);
        gameStep(job,"submit_"+model);
        String id = submit.call();
        job.providerRequests.put("__diag.providerSubmittedAt."+model,
                java.time.Instant.now().toString());
        // Store provider ID BEFORE any polling or additional paid operation.
        job.providerRequests.put(model, id);
        job.submittingModel = null;
        persist(job);
        return awaitResult(job, model, id);
    }

    private final Map<String,java.util.concurrent.CountDownLatch> wanStatusWaiters=new ConcurrentHashMap<>();

    static long statusIntervalMs(boolean game,String model,long elapsedSeconds){
        if(!game)return 6500;
        if("tts".equals(model)||"tts-simple".equals(model)||"chatterbox-speech".equals(model))
            return elapsedSeconds<30?2000:6500;
        return 6500;
    }

    private String awaitResult(Job job, String model, String id) throws Exception {
        var signal=gamePhotoMode(job)&&WAN_VIDEO_MODEL_ID.equals(model)?
            new java.util.concurrent.CountDownLatch(1):null;
        if(signal!=null)wanStatusWaiters.put(id,signal);
        try{return pollExisting(job,model,id,signal);}
        finally{if(signal!=null)wanStatusWaiters.remove(id,signal);}
    }

    private String pollExisting(Job job,String model,String id,java.util.concurrent.CountDownLatch signal) throws Exception {
        job.providerRequests.put(model, id);
        // This ID is the durable guard against a duplicate paid submission.
        // A submitted GenAPI task is PROCESSING, not waiting in our queue.
        // Restored paid tasks also keep their original ID and never POST again.
        if("queued".equals(job.state)) {
            job.state="processing";
            job.stage="GenAPI "+model+": уже отправлено, ожидаю результат ID "+id;
            checkpoint(job);
        } else {
            persist(job);
        }
        gameStep(job,"poll_"+model);
        LOG.info("Neuro provider started job={} model={} request_id={}", job.id, model, id);
        long started=System.nanoTime();
        long deadline = started + TimeUnit.MINUTES.toNanos(30);
        boolean accelerated=gamePhotoMode(job);
        while (System.nanoTime() < deadline) {
            JsonNode data;
            try {
                // GET is free/idempotent. Transient network timeouts must
                // NOT mark paid remote requests as failed after only 100 sec.
                data = send(baseRequest(GENAPI.resolve("request/get/" + id))
                        .timeout(Duration.ofSeconds(35)).GET().build());
            } catch(java.net.http.HttpTimeoutException timeout) {
                LOG.warn("Transient GenAPI GET timeout: job={} model={} existingId={}; polling same ID",
                        job.id,model,id);
                Thread.sleep(3500);
                continue;
            } catch(IOException transientFailure) {
                String message=String.valueOf(transientFailure.getMessage());
                if (message.startsWith("GENAPI_HTTP_4") && !message.startsWith("GENAPI_HTTP_429")
                        && !message.startsWith("GENAPI_HTTP_408")) throw transientFailure;
                if(message.startsWith("GENAPI_HTTP_429"))accelerated=false;
                LOG.warn("Transient GenAPI GET issue job={} model={} saved ID; retry GET",job.id,model);
                Thread.sleep(4500);
                continue;
            }
            String status = data.path("status").asText("").toLowerCase();
            if(!status.equals(job.providerRequests.get("__diag.providerState."+model))) {
                if(gamePhotoMode(job))LOG.info("NEURO_STATUS order={} model={} request_id={} status={} elapsedMs={}",
                    job.id,model,id,status.matches("[a-z_]{1,32}")?status:"other",(System.nanoTime()-started)/1000000L);
                job.providerRequests.put("__diag.providerState."+model,status);
                job.providerRequests.put("__diag.providerAt."+model,
                        java.time.Instant.now().toString());
                checkpoint(job);
            }
            if ("success".equals(status) || "completed".equals(status)) {
                JsonNode result = data.path("result");
                String url = result.isArray() && !result.isEmpty() ? result.get(0).asText("") : result.asText("");
                validatedResultUri(url);
                return url;
            }
            if ("error".equals(status) || "failed".equals(status) || "failure".equals(status) || "canceled".equals(status)) {
                if(gamePhotoMode(job) && ("tts".equals(model)||"tts-simple".equals(model)) && rejectedFreeSpeech(data,id))
                    throw new FreeSpeechRejection(id);
                String details = errorCode(data);
                throw new IOException("GenAPI " + model + " status=" + status +
                        ", request_id=" + id + ": " +
                        (details.isBlank() ? "сервис не передал причину ошибки" : details));
            }
            long delay=statusIntervalMs(accelerated,model,TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-started));
            if(signal==null)Thread.sleep(delay);
            else if(signal.await(delay,TimeUnit.MILLISECONDS))signal=null; // one fast GET, never spin
        }
        throw new IOException("GenAPI " + model + " timeout (30 мин.), request_id=" + id);
    }

    private String errorCode(JsonNode body) {
        String message = findProviderError(body, 0);
        String safe = message.replaceAll("[^\\p{L}\\p{N} _.,:;!()#-]", " ").trim();
        return safe.substring(0, Math.min(safe.length(), 180));
    }

    private String findProviderError(JsonNode node, int depth) {
        if (node == null || node.isNull() || depth > 4) return "";
        if (node.isObject()) {
            for (String name : new String[]{"error", "error_message", "message", "detail", "reason", "description"}) {
                JsonNode value = node.path(name);
                if (value.isTextual() && !value.asText("").isBlank()) return value.asText();
                if (value.isContainerNode()) {
                    String nested = findProviderError(value, depth + 1);
                    if (!nested.isBlank()) return nested;
                }
            }
            for (JsonNode value : node) {
                if (value.isContainerNode()) {
                    String nested = findProviderError(value, depth + 1);
                    if (!nested.isBlank()) return nested;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode value : node) {
                String nested = findProviderError(value, depth + 1);
                if (!nested.isBlank()) return nested;
            }
        }
        return "";
    }

    private URI validatedResultUri(String url) throws IOException {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
            boolean trusted = host.endsWith(".gen-api.ru") || host.equals("gen-api.storage.yandexcloud.net");
            if (!"https".equals(uri.getScheme()) || !trusted ||
                    uri.getRawUserInfo() != null || uri.getPort() != -1) throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException exception) {
            throw new IOException("UNTRUSTED_GENAPI_RESULT_URL");
        }
    }

    private byte[] downloadGameResult(Job job,String url,int maxBytes) throws Exception {
        validatedResultUri(url);
        for(int attempt=0;;attempt++){
            try{return download(url,maxBytes);}
            catch(IOException error){
                if(attempt>=3)throw error;
                LOG.warn("NEURO_MEDIA_RETRY order={} step={} cause={} retry={}",job.id,job.providerRequests.get("__diag.gameStep"),transportKind(error),attempt+1);
                Thread.sleep(400L << attempt);
            }
        }
    }

    private byte[] download(String url, int maxBytes) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(validatedResultUri(url))
                .timeout(Duration.ofSeconds(90)).GET().build();
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body()==null || response.body().length==0 || response.body().length > maxBytes) {
            throw new IOException("GENAPI_RESULT_DOWNLOAD_FAILED");
        }
        return response.body();
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
        gameExecutor.shutdownNow();
        recoveryExecutor.shutdownNow();
    }

    private static final class Job {
        final String id;
        final String roomId;
        final String ownerUid;
        volatile String state = "queued";
        volatile String stage = "В очереди";
        volatile String finalVideo;
        volatile String finalVideoKey;
        volatile String error;
        volatile String sourceCameraKey;
        volatile String sourceVoiceKey;
        volatile String cameraMime;
        volatile String voiceMime;
        volatile double startSeconds;
        volatile String submittingModel;
        volatile String sceneAssignment;
        volatile int kling422Retries;
        final Map<String, String> providerRequests = new ConcurrentHashMap<>();

        Job(String id, String roomId, String ownerUid) {
            this.id = id;
            this.roomId = roomId;
            this.ownerUid = ownerUid;
        }
    }
}
