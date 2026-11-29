package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.hothat.testbot.usecase.NeuroGpuPowerManager.Action;
import ru.hothat.testbot.usecase.NeuroGpuPowerManager.ServerState;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/** SCRUM-65: Unshelve/Shelve rules and the OpenStack calls, with no real cloud and no charge. */
class NeuroGpuPowerManagerTest {
    private static final Duration LIMIT=Duration.ofMinutes(12);
    private static final Duration LONG_AGO=Duration.ofHours(1);
    private static final String SERVER_ID="11111111-2222-3333-4444-555555555555";
    private static final String PASSWORD="test-only-password";

    private final ObjectMapper json=new ObjectMapper();
    private HttpServer cloud;
    private final List<String> calls=new ArrayList<>();
    private final List<String> bodies=new ArrayList<>();
    private final AtomicInteger logins=new AtomicInteger();
    private volatile String serversJson;
    private volatile String status="SHELVED_OFFLOADED";
    private volatile boolean rejectFirstToken;

    @BeforeEach
    void startCloud() throws IOException {
        serversJson="{\"servers\":[{\"id\":\""+SERVER_ID+"\",\"name\":\"hot-hat-gpu-01\"}]}";
        cloud=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        cloud.createContext("/",this::handle);
        cloud.start();
    }

    @AfterEach
    void stopCloud() { cloud.stop(0); }

    private String base() { return "http://127.0.0.1:"+cloud.getAddress().getPort(); }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        String path=exchange.getRequestURI().getRawPath();
        String body=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
        calls.add(exchange.getRequestMethod()+" "+path);
        bodies.add(body);
        if(path.equals("/v3/auth/tokens")) {
            int number=logins.incrementAndGet();
            exchange.getResponseHeaders().add("X-Subject-Token","token-"+number);
            reply(exchange,201,"{\"token\":{\"expires_at\":\"2099-01-01T00:00:00.000000Z\","+
                    "\"catalog\":[{\"type\":\"image\",\"endpoints\":[]},{\"type\":\"compute\","+
                    "\"endpoints\":[{\"interface\":\"internal\",\"url\":\"http://10.0.0.1/v2.1\"},"+
                    "{\"interface\":\"public\",\"url\":\""+base()+"/v2.1\"}]}]}}");
            return;
        }
        String token=exchange.getRequestHeaders().getFirst("X-Auth-Token");
        if(rejectFirstToken && "token-1".equals(token)) { reply(exchange,401,"{}"); return; }
        if(token==null || !token.startsWith("token-")) { reply(exchange,401,"{}"); return; }
        if(path.equals("/v2.1/servers")) { reply(exchange,200,serversJson); return; }
        if(path.equals("/v2.1/servers/"+SERVER_ID)) {
            reply(exchange,200,"{\"server\":{\"status\":\""+status+
                    "\",\"OS-EXT-STS:task_state\":null}}");
            return;
        }
        if(path.equals("/v2.1/servers/"+SERVER_ID+"/action")) {
            if(body.contains("shelve") && status.startsWith("SHELVED") && !body.contains("unshelve")) {
                reply(exchange,409,"{\"conflictingRequest\":{\"message\":\"Cannot shelve\"}}");
                return;
            }
            reply(exchange,202,"");
            return;
        }
        reply(exchange,404,"{}");
    }

    private static void reply(HttpExchange exchange,int code,String body) throws IOException {
        byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code,bytes.length==0?-1:bytes.length);
        if(bytes.length>0)exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private OpenStackGpuCompute compute() {
        return new OpenStackGpuCompute(HttpClient.newHttpClient(),json,base()+"/v3/",
                "user-id","project-id",PASSWORD,"hot-hat-gpu-01","","");
    }

    @Test
    void jobWakesArchivedGpuAndIdleGpuIsArchivedOnlyAfterTheLimit() {
        assertEquals(Action.UNSHELVE,NeuroGpuPowerManager.decide(
                new ServerState("SHELVED_OFFLOADED",""),true,Duration.ZERO,LONG_AGO,LIMIT));
        assertEquals(Action.UNSHELVE,NeuroGpuPowerManager.decide(
                new ServerState("SHELVED",""),true,Duration.ZERO,null,LIMIT));
        assertEquals(Action.START,NeuroGpuPowerManager.decide(
                new ServerState("SHUTOFF",""),true,Duration.ZERO,LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),true,Duration.ZERO,LONG_AGO,LIMIT));

        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofMinutes(11),LONG_AGO,LIMIT));
        assertEquals(Action.SHELVE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofMinutes(12),LONG_AGO,LIMIT));
        assertEquals(Action.SHELVE,NeuroGpuPowerManager.decide(
                new ServerState("SHUTOFF",""),false,Duration.ofMinutes(30),LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("SHELVED_OFFLOADED",""),false,Duration.ofHours(5),LONG_AGO,LIMIT));
    }

    @Test
    void neverInterruptsATransitionRepeatsARecentRequestOrTouchesAnUnknownState() {
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("SHELVED_OFFLOADED","spawning"),true,Duration.ZERO,LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE","shelving"),false,Duration.ofHours(1),LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("SHELVED_OFFLOADED",""),true,Duration.ZERO,
                Duration.ofSeconds(119),LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofHours(1),
                Duration.ofSeconds(30),LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ERROR",""),true,Duration.ZERO,LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ERROR",""),false,Duration.ofHours(1),LONG_AGO,LIMIT));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                null,true,Duration.ZERO,LONG_AGO,LIMIT));
    }

    @Test
    void withoutOpenStackCredentialsTheControllerIsOffAndWakeIsHarmless() {
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        assertFalse(manager.managed());
        manager.tick();
        assertEquals(false,manager.requestWake().get("managed"));
    }

    @Test
    void successfulMatteRequestsFastArchiveOnlyIfNoOtherGpuJobIsPending() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        ReflectionTestUtils.setField(manager,"authUrl","https://api.immers.cloud:5000/v3");
        ReflectionTestUtils.setField(manager,"userId","test-user");
        ReflectionTestUtils.setField(manager,"projectId","test-project");
        ReflectionTestUtils.setField(manager,"password","test-password");
        ReflectionTestUtils.setField(manager,"enabled",true);
        ReflectionTestUtils.setField(manager,"idleMinutes",12);
        assertTrue(manager.managed());
        manager.matteFinished();
        verify(db).update(argThat((String sql)->sql.contains("AND NOT EXISTS") &&
                sql.contains("state='processing'") &&
                sql.contains("wake_requested_at=NULL") &&
                sql.contains("last_demand_at=now()")),
                eq("hot-hat-gpu-01"));
        // Emergency maintenance mode must prevent both automatic power actions
        // and post-matte early shutdown while a developer is connected via SSH.
        clearInvocations(db);
        ReflectionTestUtils.setField(manager,"maintenance",true);
        assertFalse(manager.managed());
        manager.matteFinished();
        verifyNoInteractions(db);
    }

    @Test
    void oneTimeFailedPaidJobWakeUsesAtomicDbMarkerAndTwentyFiveMinuteLease() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        String paidJob="d02ea4f7-4c18-4efd-88b6-dd58c086f4cf";
        ReflectionTestUtils.setField(manager,"rescueJobId",paidJob);
        when(db.update(anyString(),eq(paidJob),eq("hot-hat-gpu-01"))).thenReturn(1);
        ReflectionTestUtils.invokeMethod(manager,"requestOneTimePaidJobRescueWake");
        verify(db).update(argThat((String sql)->
                    sql.contains("WITH eligible AS")
                    && sql.contains("state='failed'")
                    && sql.contains("final_video_key IS NOT NULL")
                    && sql.contains("jsonb_exists(provider_requests,'__diag.rescueWakeRequested')")
                    && sql.contains("INSERT INTO neuro_gpu_power")
                    && sql.contains("wake_requested_at=now()")),
                eq(paidJob),eq("hot-hat-gpu-01"));
        assertEquals(25, ReflectionTestUtils.getField(
                NeuroGpuPowerManager.class,"WAKE_WINDOW_MINUTES"));
        clearInvocations(db);
        ReflectionTestUtils.setField(manager,"rescueJobId","");
        ReflectionTestUtils.invokeMethod(manager,"requestOneTimePaidJobRescueWake");
        verifyNoInteractions(db);
    }

    @Test
    void fullHourIdleWindowNeverShelvesAtTwelveMinutesAndResumedJobsCountAsActivity() {
        Duration hour=Duration.ofMinutes(60);
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofMinutes(12),LONG_AGO,hour));
        assertEquals(Action.NONE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofMinutes(59),LONG_AGO,hour));
        assertEquals(Action.SHELVE,NeuroGpuPowerManager.decide(
                new ServerState("ACTIVE",""),false,Duration.ofMinutes(60),LONG_AGO,hour));
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        ReflectionTestUtils.setField(manager,"authUrl","https://example.invalid/v3");
        ReflectionTestUtils.setField(manager,"userId","test-user");
        ReflectionTestUtils.setField(manager,"projectId","test-project");
        ReflectionTestUtils.setField(manager,"password","test-password");
        ReflectionTestUtils.setField(manager,"enabled",true);
        ReflectionTestUtils.setField(manager,"idleMinutes",60);
        assertEquals(60,manager.idleLimitMinutes());
        manager.requestWake();
        verify(db).update(argThat((String sql)->
            sql.contains("wake_requested_at,last_demand_at")
            && sql.contains("last_demand_at=now()")),eq("hot-hat-gpu-01"));
    }

    @Test
    void manualOnlyMatteCannotWakeGpuButStillVetoesIdleShelve() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        ReflectionTestUtils.setField(manager,"idleMinutes",60);
        ReflectionTestUtils.invokeMethod(manager,"demand");
        verify(db).queryForObject(argThat((String sql)->
                    sql.contains("__diag.manualGpuOnly") &&
                    sql.contains("<>'true'")),
                eq(Boolean.class),eq("hot-hat-gpu-01"),eq(25));
        ReflectionTestUtils.invokeMethod(manager,"shelveStillSafe");
        verify(db).queryForObject(argThat((String sql)->
                    sql.contains("state='processing'") &&
                    sql.contains("last_action='SHELVE'") &&
                    !sql.contains("__diag.manualGpuOnly")),
                eq(Boolean.class),eq("hot-hat-gpu-01"),eq(60),eq(25));
    }

    @Test
    void pendingOwnerWakeCancelsClaimedShelveBeforeNovaPost() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        ReflectionTestUtils.setField(manager,"idleMinutes",60);
        when(db.queryForObject(
                argThat((String sql)->sql.contains("last_action='SHELVE'")
                    &&sql.contains("last_status='SHELVING'")
                    &&sql.contains("NOT EXISTS")),
                eq(Boolean.class),eq("hot-hat-gpu-01"),eq(60),eq(25)))
                .thenReturn(false);
        Boolean safe=ReflectionTestUtils.invokeMethod(manager,"shelveStillSafe");
        assertFalse(Boolean.TRUE.equals(safe),
                "A new paid-job wake must veto an older Shelve claim");
    }

    @Test
    void reviewingFailedPaidMatteResetsIdleOnlyForAlreadyActiveVm() {
        JdbcTemplate db=mock(JdbcTemplate.class);
        NeuroGpuPowerManager manager=new NeuroGpuPowerManager(json);
        manager.setJdbcTemplate(db);
        ReflectionTestUtils.setField(manager,"authUrl","https://example.invalid/v3");
        ReflectionTestUtils.setField(manager,"userId","user");
        ReflectionTestUtils.setField(manager,"projectId","project");
        ReflectionTestUtils.setField(manager,"password","test-secret");
        ReflectionTestUtils.setField(manager,"enabled",true);
        manager.keepRunningIfActive();
        verify(db).update(argThat((String sql)->
                    sql.contains("UPPER(last_status)='ACTIVE'")
                    &&sql.contains("last_demand_at=now()")
                    &&!sql.contains("wake_requested_at=now()")),
                eq("hot-hat-gpu-01"));
    }

    @Test
    void openStackReportsSHELVETransitionEvenWhileNovaStatusIsStillActive() {
        assertEquals("SHELVING",NeuroGpuPowerManager.displayStatus(
                new ServerState("ACTIVE","shelving_offloading")));
        assertEquals("SHELVING",NeuroGpuPowerManager.displayStatus(
                new ServerState("ACTIVE","shelving")));
        assertEquals("UNSHELVING",NeuroGpuPowerManager.displayStatus(
                new ServerState("SHELVED_OFFLOADED","unshelving")));
        assertEquals("ACTIVE",NeuroGpuPowerManager.displayStatus(
                new ServerState("ACTIVE","")));
    }

    @Test
    void logsInByUserAndProjectIdThenReadsStateAndUnshelvesTheNamedServer() throws Exception {
        OpenStackGpuCompute compute=compute();
        ServerState state=compute.state();
        assertEquals("SHELVED_OFFLOADED",state.status());
        assertEquals("",state.taskState());
        compute.unshelve();

        assertEquals(List.of("POST /v3/auth/tokens","GET /v2.1/servers",
                "GET /v2.1/servers/"+SERVER_ID,
                "POST /v2.1/servers/"+SERVER_ID+"/action"),calls);
        JsonNode login=json.readTree(bodies.get(0)).path("auth");
        assertEquals("user-id",login.at("/identity/password/user/id").asText());
        assertEquals(PASSWORD,login.at("/identity/password/user/password").asText());
        assertEquals("project-id",login.at("/scope/project/id").asText());
        assertEquals("{\"unshelve\":null}",bodies.get(3));
        assertEquals(1,logins.get(),"The token is reused, not requested per call");
    }

    @Test
    void shelveAndStartSendTheExactNovaActions() throws Exception {
        status="ACTIVE";
        OpenStackGpuCompute compute=compute();
        compute.shelve();
        compute.start();
        assertEquals("{\"shelve\":null}",bodies.get(2));
        assertEquals("{\"os-start\":null}",bodies.get(3));
    }

    @Test
    void revokedTokenIsRenewedOnceInsteadOfFailingTheJob() throws Exception {
        rejectFirstToken=true;
        assertEquals("SHELVED_OFFLOADED",compute().state().status());
        assertEquals(2,logins.get());
    }

    @Test
    void refusesToActWhenTheServerNameIsMissingOrAmbiguous() {
        serversJson="{\"servers\":[]}";
        IOException none=assertThrows(IOException.class,()->compute().shelve());
        assertTrue(none.getMessage().contains("found 0"));
        serversJson="{\"servers\":[{\"id\":\""+SERVER_ID+"\",\"name\":\"hot-hat-gpu-01\"},"+
                "{\"id\":\"99999999-2222-3333-4444-555555555555\",\"name\":\"hot-hat-gpu-01\"}]}";
        IOException two=assertThrows(IOException.class,()->compute().shelve());
        assertTrue(two.getMessage().contains("found 2"));
        assertTrue(calls.stream().noneMatch(call->call.endsWith("/action")));
    }

    @Test
    void novaRefusalIsReportedWithoutLeakingThePasswordOrToken() {
        IOException refused=assertThrows(IOException.class,()->compute().shelve());
        assertTrue(refused.getMessage().contains("HTTP 409"));
        assertFalse(refused.getMessage().contains(PASSWORD));
        assertFalse(refused.getMessage().contains("token-"));
    }

    @Test
    void credentialsAreNeverSentOverPlainHttpToARemoteHost() {
        assertThrows(IllegalArgumentException.class,()->
                OpenStackGpuCompute.secureBase("http://api.immers.cloud:5000/v3","OS_AUTH_URL"));
        assertThrows(IllegalArgumentException.class,()->
                OpenStackGpuCompute.secureBase("","OS_AUTH_URL"));
        assertEquals("https://api.immers.cloud:5000/v3",
                OpenStackGpuCompute.secureBase("https://api.immers.cloud:5000/v3/","OS_AUTH_URL"));
    }
}
