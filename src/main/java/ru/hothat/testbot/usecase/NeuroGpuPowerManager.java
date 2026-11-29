package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SCRUM-65: turns the rented Immers RTX 4090 on only while it has work.
 *
 * <p>Unshelve when a server-matte job exists (or the owner asked to wake the
 * GPU before paying); Shelve after {@code NEURO_GPU_IDLE_SHELVE_MINUTES}
 * without demand. Without the four {@code OS_*} variables the controller does
 * nothing at all and the VM stays under manual control.
 */
@Service
public class NeuroGpuPowerManager {
    private static final Logger log=LoggerFactory.getLogger(NeuroGpuPowerManager.class);
    private static final String ROW="hot-hat-gpu-01";
    /** Nova needs time to act; do not repeat a request it is still executing. */
    static final Duration ACTION_COOLDOWN=Duration.ofSeconds(120);
    private static final int WAKE_WINDOW_MINUTES=25;
    /** A shelved VM cannot wake itself, so it is re-read only this often when idle. */
    private static final int SHELVED_RECHECK_SECONDS=600;

    enum Action { NONE, UNSHELVE, START, SHELVE }

    record ServerState(String status,String taskState) {}

    interface Compute {
        ServerState state() throws IOException;
        void unshelve() throws IOException;
        void shelve() throws IOException;
        void start() throws IOException;
    }

    @Value("${OS_AUTH_URL:}")
    private String authUrl;
    @Value("${OS_USER_ID:}")
    private String userId;
    @Value("${OS_PROJECT_ID:}")
    private String projectId;
    @Value("${OS_PASSWORD:}")
    private String password;
    @Value("${NEURO_GPU_SERVER_NAME:hot-hat-gpu-01}")
    private String serverName;
    @Value("${NEURO_GPU_SERVER_ID:}")
    private String serverId;
    @Value("${NEURO_GPU_COMPUTE_URL:}")
    private String computeUrl;
    @Value("${NEURO_GPU_POWER_ENABLED:true}")
    private boolean enabled;
    @Value("${NEURO_GPU_IDLE_SHELVE_MINUTES:60}")
    private int idleMinutes;
    /** Emergency switch for interactive SSH maintenance; worker may be needed without a queued job. */
    @Value("${NEURO_GPU_MAINTENANCE:false}")
    private boolean maintenance;
    /** Explicit owner-approved, one-shot wake of the previously paid Wan job. */
    @Value("${NEURO_GPU_AUTO_RETRY_JOB_ID:}")
    private String rescueJobId;

    private final ObjectMapper json;
    private JdbcTemplate jdbc;
    private Compute compute;

    @Autowired
    public NeuroGpuPowerManager(ObjectMapper json) { this.json=json; }

    @Autowired(required=false)
    public void setJdbcTemplate(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    boolean managed() {
        return enabled && !maintenance && jdbc!=null && !blank(authUrl) && !blank(userId) &&
                !blank(projectId) && !blank(password);
    }

    /** One-hour idle timeout, configurable up to 60 minutes. */
    int idleLimitMinutes() { return Math.max(5,Math.min(60,idleMinutes)); }

    /**
     * Pure decision, no I/O. {@code idle} is the time since the last demand,
     * {@code sinceAction} the time since the previous Unshelve/Shelve request.
     */
    static Action decide(ServerState server,boolean demand,Duration idle,
            Duration sinceAction,Duration idleLimit) {
        if(server==null || !blank(server.taskState()))return Action.NONE;
        if(sinceAction!=null && sinceAction.compareTo(ACTION_COOLDOWN)<0)return Action.NONE;
        String status=server.status()==null?"":server.status().toUpperCase(Locale.ROOT);
        if(demand) {
            if(status.equals("SHELVED") || status.equals("SHELVED_OFFLOADED"))
                return Action.UNSHELVE;
            if(status.equals("SHUTOFF"))return Action.START;
            return Action.NONE;
        }
        // A stopped VM is still billed by Immers, so it is archived as well.
        boolean running=status.equals("ACTIVE") || status.equals("SHUTOFF");
        if(running && idle!=null && idle.compareTo(idleLimit)>=0)return Action.SHELVE;
        return Action.NONE;
    }

    @Scheduled(fixedDelay=30000,initialDelay=45000)
    public void tick() {
        if(!managed())return;
        try {
            // The first run starts the idle timer now, so a fresh deploy never
            // archives a machine somebody has just switched on.
            jdbc.update("INSERT INTO neuro_gpu_power (name) VALUES (?) ON CONFLICT (name) DO NOTHING",ROW);
            requestOneTimePaidJobRescueWake();
            // A queued request is not activity every 30s. Only an actual owner
            // wake, worker heartbeat or finished job may reset last_demand_at.
            boolean demand=demand();
            Map<String,Object> row=jdbc.queryForMap("""
                    SELECT last_status,
                           EXTRACT(EPOCH FROM now()-last_demand_at) AS idle,
                           EXTRACT(EPOCH FROM now()-last_action_at) AS since_action,
                           EXTRACT(EPOCH FROM now()-checked_at) AS since_check
                      FROM neuro_gpu_power WHERE name=?
                    """,ROW);
            Double sinceCheck=seconds(row.get("since_check"));
            if(!demand && shelved((String)row.get("last_status")) &&
                    sinceCheck!=null && sinceCheck<SHELVED_RECHECK_SECONDS)
                return;
            ServerState server=compute().state();
            Double sinceAction=seconds(row.get("since_action"));
            Action action=decide(server,demand,
                    Duration.ofSeconds(seconds(row.get("idle")).longValue()),
                    sinceAction==null?null:Duration.ofSeconds(sinceAction.longValue()),
                    Duration.ofMinutes(idleLimitMinutes()));
            jdbc.update("""
                    UPDATE neuro_gpu_power
                       SET last_status=?,checked_at=now(),last_error=NULL
                     WHERE name=?
                    """,displayStatus(server),ROW);
            if(action!=Action.NONE && claim(action)) {
                // Claim and outbound Nova POST are separate operations. A user
                // may press "Finish on RTX 4090" after the initial idle check
                // but before the Shelve HTTP request. Re-read the authoritative
                // row and job queue immediately before sending that request.
                if(action==Action.SHELVE && !shelveStillSafe()) {
                    jdbc.update("""
                        UPDATE neuro_gpu_power
                           SET last_status=?,last_action=NULL,last_action_at=NULL
                         WHERE name=? AND last_action='SHELVE'
                           AND last_status='SHELVING'
                        """,cut(server.status(),40),ROW);
                    log.info("GPU power controller: SHELVE cancelled before OpenStack request; new GPU demand");
                    return;
                }
                perform(action);
            }
        }catch(Exception failed) {
            String reason=cut(String.valueOf(failed.getMessage()),300);
            log.warn("GPU power controller: {}",reason);
            try {
                jdbc.update("UPDATE neuro_gpu_power SET last_error=?,checked_at=now() WHERE name=?",
                        reason,ROW);
            }catch(Exception ignored) {
                // The original failure is already logged.
            }
        }
    }

    /**
     * SCRUM-69: owner has already paid for this exact Wan video. Automatically
     * request GPU power ONCE for the old failed matte, without creating another
     * chargeable provider call. The CTE is atomic across replicas and also
     * stores a permanent marker on the job, so redeploys cannot retrigger it.
     * The 25-minute wake lease covers the measured ~11-minute Unshelve.
     */
    private void requestOneTimePaidJobRescueWake() {
        if(rescueJobId==null || !rescueJobId.matches(
                "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))return;
        int touched=jdbc.update("""
                WITH eligible AS (
                    UPDATE neuro_replacement_job
                       SET provider_requests=jsonb_set(
                           provider_requests,
                           '{__diag.rescueWakeRequested}','true'::jsonb,true),
                           updated_at=now()
                     WHERE job_id=?
                       AND room_id LIKE 'hat-fac7edkeyboardgpu%'
                       AND state='failed' AND final_video_key IS NOT NULL
                       AND provider_requests->>'__diag.serverMatte'='failed'
                       AND NOT jsonb_exists(provider_requests,'__diag.rescueWakeRequested')
                    RETURNING job_id
                )
                INSERT INTO neuro_gpu_power(name,wake_requested_at,last_demand_at)
                SELECT ?,now(),now() FROM eligible
                ON CONFLICT(name) DO UPDATE
                    SET wake_requested_at=now(),last_demand_at=now()
                """,rescueJobId,ROW);
        if(touched>0)log.info(
                "GPU power controller: one-time rescue WAKE requested for paid matte job {}",rescueJobId);
    }

    /**
     * Atomic across replicas: one request per cooldown, and a Shelve only if
     * nobody asked for the GPU between the decision and this statement.
     */
    private boolean claim(Action action) {
        String sql="""
                UPDATE neuro_gpu_power
                   SET last_action=?,last_action_at=now(),last_status=?
                 WHERE name=?
                   AND (last_action_at IS NULL
                        OR last_action_at<now()-make_interval(secs => ?))
                """;
        // A transitional label, so the next tick re-reads the real state from Nova
        // instead of trusting the status seen before this request.
        String pending=action==Action.SHELVE?"SHELVING":"UNSHELVING";
        if(action!=Action.SHELVE)
            return jdbc.update(sql,action.name(),pending,ROW,
                    (double)ACTION_COOLDOWN.toSeconds())==1;
        return jdbc.update(sql+"""
                   AND last_demand_at<=now()-make_interval(mins => ?)
                   AND (wake_requested_at IS NULL
                        OR wake_requested_at<now()-make_interval(mins => ?))
                   AND NOT EXISTS (
                       SELECT 1 FROM neuro_replacement_job
                        WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                          AND state='processing'
                          AND COALESCE(provider_requests->>'__diag.serverMatte','')<>'ready'
                          AND GREATEST(created_at,updated_at)>now()-interval '1 hour')
                """,action.name(),pending,ROW,(double)ACTION_COOLDOWN.toSeconds(),
                idleLimitMinutes(),WAKE_WINDOW_MINUTES)==1;
    }

    /**
     * Last-moment veto for an in-flight owner click. The earlier atomic
     * Shelve claim is not enough when a requestWake() races the Nova POST.
     * This protects both already-paid resume and newly enqueued GPU jobs.
     */
    private boolean shelveStillSafe() {
        Boolean okay=jdbc.queryForObject("""
            SELECT EXISTS(
                SELECT 1 FROM neuro_gpu_power
                 WHERE name=?
                   AND last_action='SHELVE' AND last_status='SHELVING'
                   AND last_demand_at<=now()-make_interval(mins => ?)
                   AND (wake_requested_at IS NULL OR
                        wake_requested_at<now()-make_interval(mins => ?))
                   AND NOT EXISTS(
                       SELECT 1 FROM neuro_replacement_job
                        WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                          AND state='processing'
                          AND COALESCE(provider_requests->>'__diag.serverMatte','')<>'ready'
                          AND GREATEST(created_at,updated_at)>now()-interval '1 hour'))
            """,Boolean.class,ROW,idleLimitMinutes(),WAKE_WINDOW_MINUTES);
        return Boolean.TRUE.equals(okay);
    }

    private void perform(Action action) throws IOException {
        switch(action) {
            case UNSHELVE -> compute().unshelve();
            case START -> compute().start();
            case SHELVE -> compute().shelve();
            default -> { return; }
        }
        log.info("GPU power controller: {} requested for {}",action,serverName);
    }

    /**
     * The GPU is needed while a fresh one-click job has not received its
     * matte, including the minutes Wan is still generating. Jobs older than
     * three hours no longer hold the machine on: a job that can never finish
     * must not keep a rented 4090 running. It stays queued and is processed
     * the next time the GPU is woken.
     */
    // Manual-only resumes can veto Shelve through claim()/shelveStillSafe(),
    // but must never initiate Unshelve/Start through the automatic demand path.
    private boolean demand() {
        Boolean needed=jdbc.queryForObject("""
                SELECT EXISTS(
                         SELECT 1 FROM neuro_replacement_job
                          WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                            AND state='processing'
                            AND COALESCE(provider_requests->>'__diag.serverMatte','')<>'ready'
                            AND COALESCE(provider_requests->>'__diag.manualGpuOnly','false')<>'true'
                            AND GREATEST(created_at,updated_at)>now()-interval '1 hour')
                    OR EXISTS(
                         SELECT 1 FROM neuro_gpu_power
                          WHERE name=?
                            AND wake_requested_at>now()-make_interval(mins => ?))
                """,Boolean.class,ROW,WAKE_WINDOW_MINUTES);
        return Boolean.TRUE.equals(needed);
    }

    /**
     * SCRUM-69: start a fresh FULL 60-minute idle period after the last completed
     * (or failed) matte. Never force immediate Shelve. A queued or actively
     * processing job prevents premature archive while final alpha is uploaded.
     */
    public void matteFinished() {
        if(!managed())return;
        try {
            jdbc.update("""
                UPDATE neuro_gpu_power
                   SET last_demand_at=now(),
                       wake_requested_at=NULL
                 WHERE name=?
                   AND NOT EXISTS (
                       SELECT 1 FROM neuro_replacement_job
                        WHERE room_id LIKE 'hat-fac7edkeyboardgpu%'
                          AND state='processing'
                          AND COALESCE(provider_requests->>'__diag.serverMatte','')<>'ready'
                          AND GREATEST(created_at,updated_at)>now()-interval '1 hour')
                """,ROW);
        }catch(Exception failure) {
            // An archive-control issue must not invalidate the already stored
            // video or make the worker retry a successfully paid job.
            log.warn("GPU power post-matte archive scheduling: {}",
                    cut(String.valueOf(failure.getMessage()),180));
        }
    }

    /** Authenticated worker is actively processing frames; restart its idle clock. */
    public void touchActivity() {
        if(!managed())return;
        jdbc.update("UPDATE neuro_gpu_power SET last_demand_at=now() WHERE name=?",ROW);
    }

    /**
     * Opening an already-paid FAILED job's recovery panel is real owner
     * activity only if the VM was already ACTIVE. Never Unshelve on a
     * passive page view. This protects the hour-long idle window while the
     * owner reviews the paid MP4 and decides whether to press resume.
     */
    public Map<String,Object> keepRunningIfActive() {
        if(managed())jdbc.update("""
            UPDATE neuro_gpu_power SET last_demand_at=now()
             WHERE name=? AND UPPER(last_status)='ACTIVE'
               AND (last_action IS NULL OR last_action<>'SHELVE'
                    OR last_action_at<now()-interval '2 minutes')
            """,ROW);
        return snapshot();
    }

    /** Owner opened the paid one-click panel: bring the GPU up before any charge. */
    public Map<String,Object> requestWake() {
        if(managed()) {
            jdbc.update("""
                    INSERT INTO neuro_gpu_power (name,wake_requested_at,last_demand_at)
                    VALUES (?,now(),now())
                    ON CONFLICT (name) DO UPDATE
                        SET wake_requested_at=now(),last_demand_at=now()
                    """,ROW);
        }
        return snapshot();
    }

    /** Read-only view for the owner UI; contains no credentials. */
    public Map<String,Object> snapshot() {
        Map<String,Object> view=new LinkedHashMap<>();
        view.put("managed",managed());
        if(!managed())return view;
        view.put("idleShelveMinutes",idleLimitMinutes());
        try {
            List<Map<String,Object>> rows=jdbc.queryForList("""
                    SELECT last_status,last_action,last_error,
                           wake_requested_at>now()-make_interval(mins => ?) AS wake_pending
                      FROM neuro_gpu_power WHERE name=?
                    """,WAKE_WINDOW_MINUTES,ROW);
            if(!rows.isEmpty()) {
                Map<String,Object> row=rows.get(0);
                String status=(String)row.get("last_status");
                view.put("status",status==null?"UNKNOWN":status);
                view.put("lastAction",row.get("last_action"));
                view.put("waking",Boolean.TRUE.equals(row.get("wake_pending")) &&
                        !"ACTIVE".equalsIgnoreCase(status));
                view.put("error",row.get("last_error")!=null);
            }
        }catch(Exception unavailable) {
            view.put("status","UNKNOWN");
        }
        return view;
    }

    private synchronized Compute compute() {
        if(compute==null)
            compute=new OpenStackGpuCompute(HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build(),json,authUrl,userId,projectId,password,
                    serverName,serverId,computeUrl);
        return compute;
    }

    /**
     * Nova may keep status=ACTIVE while task_state=shelving. Showing just ACTIVE
     * made the owner think clicking "Finish on RTX 4090" caused a new Shelve
     * even though the request had been accepted earlier. Surface the transition
     * in the owner status without changing the Nova decision state machine.
     */
    static String displayStatus(ServerState server) {
        if(server==null)return "UNKNOWN";
        String task=server.taskState()==null?"":server.taskState()
                .toLowerCase(Locale.ROOT);
        if(task.contains("unshelv") || task.contains("spawning"))
            return "UNSHELVING";
        if(task.contains("shelv"))return "SHELVING";
        return cut(server.status(),40);
    }

    private static boolean shelved(String status) {
        return status!=null && status.toUpperCase(Locale.ROOT).startsWith("SHELVED");
    }

    private static Double seconds(Object value) {
        return value instanceof Number number?number.doubleValue():null;
    }

    private static String cut(String value,int max) {
        if(value==null)return null;
        return value.length()>max?value.substring(0,max):value;
    }

    private static boolean blank(String value) { return value==null || value.isBlank(); }
}
