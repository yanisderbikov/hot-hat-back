package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import ru.hothat.testbot.api.NeuroPublicReferenceController;

import java.net.http.*;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WanReceiptTest {
    @Test @Timeout(15)
    @SuppressWarnings({"unchecked","rawtypes"})
    void lostPaidResponseCanBeRecoveredWithoutAnotherSubmission() throws Exception {
        var http = mock(HttpClient.class);
        var json = new ObjectMapper();
        var pilot = new NeuroReplacementPilotService(json,http);
        try {
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var ctor = Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            Object job = ctor.newInstance("job-test","hat-0123456789abcdef","owner-1");
            var posts = new AtomicInteger();
            var gets = new AtomicInteger();
            String video = "https://cdn.gen-api.ru/output.mp4";
            HttpResponse<String> result = mock(HttpResponse.class);
            when(result.statusCode()).thenReturn(200);
            when(result.body()).thenReturn(json.writeValueAsString(Map.of("status","success","result",java.util.List.of(video))));
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
                HttpRequest req = call.getArgument(0);
                if ("POST".equals(req.method())) {
                    assertEquals(1,posts.incrementAndGet());
                    assertTrue(req.timeout().orElseThrow().toSeconds()>100);
                    Map<String,?> pending = (Map<String,?>) ReflectionTestUtils.getField(pilot,"wanReceipts");
                    String token = pending.keySet().iterator().next();
                    assertFalse(pilot.receiveWanId("a".repeat(64),"123"));
                    assertFalse(pilot.receiveWanId(token,"https://test.invalid"));
                    var notice = json.readValue("{\"request_id\":123,\"status\":\"success\"}",
                            NeuroPublicReferenceController.WanNotice.class);
                    var controller = new NeuroPublicReferenceController(pilot);
                    assertTrue(controller.wanId(token,notice).getBody().accepted());
                    assertTrue(pilot.receiveWanId(token,"123"));
                    assertFalse(pilot.receiveWanId(token,"456"));
                    throw new HttpTimeoutException("response socket closed");
                }
                assertEquals("GET",req.method());
                assertTrue(req.uri().getPath().endsWith("/request/get/123"));
                gets.incrementAndGet();
                return result;
            });
            Callable<String> submit = () -> ReflectionTestUtils.invokeMethod(pilot,"submitGameWan",job,Map.of("prompt","test"));
            for(int attempt=0;attempt<2;attempt++){
                String url = ReflectionTestUtils.invokeMethod(pilot,"paidStage",job,"wan-3",submit);
                assertEquals(video,url);
            }
            assertEquals(1,posts.get());
            assertEquals(2,gets.get());
            assertTrue(((Map<?,?>) ReflectionTestUtils.getField(pilot,"wanReceipts")).isEmpty());
        } finally {
            pilot.close();
        }
    }
}
