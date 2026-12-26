package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;
import ru.hothat.testbot.api.NeuroPublicReferenceController;

import java.net.http.*;
import java.util.Map;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WanReceiptTest {
    @Test void restoredClipMustMatchReceiptAndScene() throws Exception {
        var data=new ObjectMapper().createObjectNode();
        data.put("id",61291454);
        var parameters=data.putObject("parameters");
        parameters.put("duration",10).put("resolution","720p").put("prompt","а вы все еще кипятите? тогда мы идем к вам!");
        String file="/media/sample_6b2fbf8471094.mp4";
        assertTrue(NeuroReplacementPilotService.verifiedLegacyReceipt(data,file));
        assertFalse(NeuroReplacementPilotService.verifiedLegacyReceipt(data,"/unrelated.mp4"));
        data.put("id",1);
        assertFalse(NeuroReplacementPilotService.verifiedLegacyReceipt(data,file));
        data.put("id",61291454);
        parameters.put("prompt","another scene");
        assertFalse(NeuroReplacementPilotService.verifiedLegacyReceipt(data,file));
    }

    @Test @Timeout(30)
    @SuppressWarnings({"unchecked","rawtypes"})
    void threeWavesOfEightOutOfOrderReceiptsNeverMixOrResubmit() throws Exception {
        var http=mock(HttpClient.class);
        var json=new ObjectMapper();
        var pilot=new NeuroReplacementPilotService(json,http);
        var tokens=new ConcurrentHashMap<Integer,String>();
        var posts=new AtomicInteger();
        var gets=new AtomicInteger();
        var group=new CyclicBarrier(8);
        try {
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(call->{
                HttpRequest req=call.getArgument(0);
                if("POST".equals(req.method())){
                    posts.incrementAndGet();
                    var subscriber=HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
                    req.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<java.nio.ByteBuffer>() {
                        public void onSubscribe(Flow.Subscription s){subscriber.onSubscribe(s);}
                        public void onNext(java.nio.ByteBuffer data){subscriber.onNext(java.util.List.of(data));}
                        public void onComplete(){subscriber.onComplete();}
                        public void onError(Throwable t){subscriber.onError(t);}
                    });
                    var body=json.readTree(subscriber.getBody().toCompletableFuture().get());
                    int number=body.get("prompt").asInt();
                    String[] parts=body.get("callback_url").asText().split("/");
                    assertNull(tokens.putIfAbsent(number,parts[parts.length-2]));
                    if(group.await(6,TimeUnit.SECONDS)==0){
                        int base=number-number%8;
                        for(int i=base+7;i>=base;i--){
                            String token=tokens.get(i);
                            assertTrue(pilot.receiveWanId(token,String.valueOf(100+i)));
                            assertFalse(pilot.receiveWanId(token,"999"));
                        }
                    }
                    throw new HttpTimeoutException("lost response");
                }
                gets.incrementAndGet();
                assertEquals("GET",req.method());
                String id=req.uri().getPath().replaceFirst("^.*/","");
                HttpResponse<String> result=mock(HttpResponse.class);
                when(result.statusCode()).thenReturn(200);
                when(result.body()).thenReturn(json.writeValueAsString(Map.of("status","success",
                        "result",java.util.List.of("https://cdn.gen-api.ru/"+id+".mp4"))));
                return result;
            });
            var executor=(ExecutorService) ReflectionTestUtils.getField(pilot,"gameExecutor");
            for(int wave=0;wave<3;wave++){
                var jobs=new ArrayList<Future<String>>();
                for(int i=0;i<8;i++){
                    int n=wave*8+i;
                    Object job=ctor.newInstance("order-"+n,"hat-0123456789abcdef","owner-"+i);
                    jobs.add(executor.submit(()->{
                        Callable<String> submit=()->ReflectionTestUtils.invokeMethod(pilot,"submitGameWan",job,Map.of("prompt",n));
                        String url=ReflectionTestUtils.invokeMethod(pilot,"paidStage",job,"wan-3",submit);
                        assertEquals(url,(String)ReflectionTestUtils.invokeMethod(pilot,"paidStage",job,"wan-3",submit));
                        return url;
                    }));
                }
                for(int i=0;i<8;i++)assertEquals("https://cdn.gen-api.ru/"+(100+wave*8+i)+".mp4",jobs.get(i).get(10,TimeUnit.SECONDS));
                assertTrue(((Map<?,?>)ReflectionTestUtils.getField(pilot,"wanReceipts")).isEmpty());
            }
            assertEquals(24,posts.get());
            assertEquals(24,new java.util.HashSet<>(tokens.values()).size());
            assertEquals(48,gets.get());
        } finally {pilot.close();}
    }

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
