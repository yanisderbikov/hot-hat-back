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
    @Test void separatesHttpErrorsConnectionLossAndMediaValidation() {
        assertEquals("CONNECTION_RESET",NeuroReplacementPilotService.transportKind(new java.io.IOException("outer",
            new java.net.SocketException("Connection reset"))));
        assertEquals("GENAPI_HTTP_502",NeuroReplacementPilotService.transportKind(new java.io.IOException("GenAPI wan-3 submission: GENAPI_HTTP_502 INVALID_JSON")));
        assertEquals("RESPONSE_TIMEOUT",NeuroReplacementPilotService.transportKind(new HttpTimeoutException("no response")));
        assertEquals("NEURO_GAME_RESULT_OVER_TEN_SECONDS",NeuroReplacementPilotService.gameErrorCode(
            new java.io.IOException("NEURO_GAME_RESULT_OVER_TEN_SECONDS 12")));
        assertEquals("-",NeuroReplacementPilotService.gameErrorCode(new java.io.IOException("https://private.invalid/NEURO_INTERNAL")));
    }
    @Test void probeForwardsExactBytesAndDistinguishesUnsentBodyFromMissingReply() throws Exception{
        var original="hello ПРИВЕТ".getBytes(StandardCharsets.UTF_8);
        var probe=new NeuroReplacementPilotService.UploadProbe(HttpRequest.BodyPublishers.ofByteArray(original));
        assertFalse(probe.complete);
        assertEquals(0,probe.bytes.get());
        var sink=new java.io.ByteArrayOutputStream();
        probe.subscribe(new Flow.Subscriber<java.nio.ByteBuffer>(){
            public void onSubscribe(Flow.Subscription s){s.request(Long.MAX_VALUE);}
            public void onNext(java.nio.ByteBuffer b){byte[] part=new byte[b.remaining()];b.get(part);sink.writeBytes(part);}
            public void onComplete(){}
            public void onError(Throwable t){fail(t);}
        });
        assertTrue(probe.complete);
        assertEquals(probe.contentLength(),probe.bytes.get());
        assertArrayEquals(original,sink.toByteArray());
    }

    @Test void directPayloadKeepsEveryByteAndRejectsWrongFileKinds() throws Exception {
        byte[] wav=wavBytes();
        byte[] jpg=photoBytes(1);
        assertThrows(java.io.IOException.class,()->NeuroReplacementPilotService.gameFile("image/jpeg",java.util.Arrays.copyOf(jpg,200)));
        assertThrows(java.io.IOException.class,()->NeuroReplacementPilotService.gameFile("audio/wav",java.util.Arrays.copyOf(wav,9000)));
        for(String type:java.util.List.of("audio/wav","image/jpeg")){
            byte[] source=type.equals("audio/wav")?wav:jpg;
            String uri=NeuroReplacementPilotService.gameFile(type,source);
            assertTrue(uri.startsWith("data:"+type+";base64,"));
            assertArrayEquals(source,java.util.Base64.getDecoder().decode(uri.split(",")[1]));
        }
        assertThrows(java.io.IOException.class,()->NeuroReplacementPilotService.gameFile("image/jpeg",wav));
        assertThrows(java.io.IOException.class,()->NeuroReplacementPilotService.gameFile("audio/wav",jpg));
    }

    private static byte[] wavBytes(){
        return java.util.Arrays.copyOf("RIFF1234WAVEabcdefgh".getBytes(StandardCharsets.US_ASCII),12000);
    }
    private static byte[] photoBytes(int n){
        return java.util.Arrays.copyOf(new byte[]{(byte)255,(byte)216,(byte)255,(byte)n},3072);
    }

    @Test @Timeout(15)
    @SuppressWarnings({"unchecked","rawtypes"})
    void lostResponseWithoutCallbackUsesOriginalDeadlineAndOnlyTheSelectedPlayersFiles() throws Exception {
        var http=mock(HttpClient.class);
        var json=new ObjectMapper();
        var pilot=new NeuroReplacementPilotService(json,http);
        try{
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
            pilot.setJdbcTemplate(db);
            var store=mock(ru.hothat.common.storage.ObjectStore.class);
            pilot.setObjectStore(store);
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            Object job=ctor.newInstance("job-test","hat-fac7edgamephoto-x","owner-1");
            String target="neuro-replacements/game-samples/selected-person.mp4";
            ReflectionTestUtils.setField(job,"sourceCameraKey",target);
            var expected=new ArrayList<String>();
            for(int i=0;i<3;i++){
                when(store.get(target+"-photo-"+i+"-kling-still.jpg")).thenReturn(photoBytes(i));
                expected.add(NeuroReplacementPilotService.gameFile("image/jpeg",photoBytes(i)));
            }
            when(store.get("neuro-replacements/owner-1/job-test-lipsync-voice.wav")).thenReturn(wavBytes());
            Map<String,Object> urls=Map.of("resolution","720p","image_urls",java.util.List.of("url"),
                    "audio_urls",java.util.List.of("wav"));
            Map<String,Object> direct=ReflectionTestUtils.invokeMethod(pilot,"gameWanFiles",job,urls);
            verifyNoMoreInteractions(http);
            when(db.queryForObject(contains("EXTRACT"),eq(Long.class),eq("job-test"))).thenReturn(900L);
            when(db.update(contains("SET wan_receipt_hash"),anyString(),eq("job-test"),eq("wan-3"))).thenReturn(1);
            var posts=new AtomicInteger();
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(call->{
                HttpRequest req=call.getArgument(0);
                assertEquals("POST",req.method());
                assertEquals(1,posts.incrementAndGet());
                assertTrue(req.timeout().orElseThrow().toMillis()<=900);
                var subscriber=HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
                req.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<java.nio.ByteBuffer>() {
                    public void onSubscribe(Flow.Subscription s){subscriber.onSubscribe(s);}
                    public void onNext(java.nio.ByteBuffer data){subscriber.onNext(java.util.List.of(data));}
                    public void onComplete(){subscriber.onComplete();}
                    public void onError(Throwable t){subscriber.onError(t);}
                });
                var body=json.readTree(subscriber.getBody().toCompletableFuture().get());
                assertEquals(json.readTree(json.writeValueAsString(expected)),body.get("image_urls"));
                assertEquals(NeuroReplacementPilotService.gameFile("audio/wav",wavBytes()),body.get("audio_urls").get(0).asText());
                assertEquals("720p",body.get("resolution").asText());
                throw new HttpTimeoutException("no response");
            });
            var submit=pilot.getClass().getDeclaredMethod("submitGameWanFiles",job.getClass(),Map.class,Map.class);
            submit.setAccessible(true);
            var failure=assertThrows(java.lang.reflect.InvocationTargetException.class,()->submit.invoke(pilot,job,direct,urls));
            assertEquals("NEURO_GAME_PROVIDER_STATUS_UNCERTAIN",failure.getCause().getMessage());
            assertEquals(1,posts.get());
            verify(db,times(1)).queryForObject(contains("EXTRACT"),eq(Long.class),eq("job-test"));
            assertTrue(((Map<?,?>)ReflectionTestUtils.getField(pilot,"wanReceipts")).isEmpty());
        }finally{pilot.close();}
    }

    @Test @Timeout(12)
    @SuppressWarnings({"unchecked","rawtypes"})
    void gatewayErrorWithReceiptUsesThatIdEvenWhenMediaWasEchoed() throws Exception {
        var http=mock(HttpClient.class);
        var pilot=new NeuroReplacementPilotService(new ObjectMapper(),http);
        try{
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            var job=ctor.newInstance("job-test","hat-fac7edgamephoto-x","owner-1");
            HttpResponse<String> response=mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(502);
            when(response.body()).thenReturn("{\"request_id\":953,\"message\":\"data:image/jpeg;base64,not-logged\"}");
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenReturn(response);
            String id=ReflectionTestUtils.invokeMethod(pilot,"submitGameWanFiles",job,Map.of("prompt","test"),Map.of());
            assertEquals("953",id);
            verify(http,times(1)).send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class));
        }finally{pilot.close();}
    }

    @Test @Timeout(12)
    @SuppressWarnings({"unchecked","rawtypes"})
    void onlyExplicitFileValidationFailureEnablesCheckedUrlFallback() throws Exception{
        var http=mock(HttpClient.class);
        var pilot=new NeuroReplacementPilotService(new ObjectMapper(),http);
        try{
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            var job=ctor.newInstance("job-test","hat-fac7edgamephoto-x","owner-1");
            String prefix="https://test.invalid/api/v2/public/neuro-references/";
            var images=java.util.List.of(prefix+"a".repeat(64)+"/input.jpg",prefix+"b".repeat(64)+"/input.jpg",
                    prefix+"c".repeat(64)+"/input.jpg");
            var urls=Map.of("image_urls",images,"audio_urls",java.util.List.of(prefix+"d".repeat(64)+"/input.wav"));
            var posts=new AtomicInteger();
            var checks=new java.util.HashSet<String>();
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(call->{
                HttpRequest req=call.getArgument(0);
                HttpResponse response=mock(HttpResponse.class);
                if("POST".equals(req.method())){
                    boolean first=posts.incrementAndGet()==1;
                    assertEquals(first?0:8,checks.size());
                    when(response.statusCode()).thenReturn(first?422:200);
                    when(response.body()).thenReturn(first?
                        "{\"errors_validation\":{\"image_urls\":[\"data:image/jpeg;base64,redacted\"]}}":"{\"request_id\":845}");
                }else{
                    assertTrue(checks.add(req.method()+req.uri()));
                    assertEquals("test.invalid",req.uri().getHost());
                    boolean wav=req.uri().getPath().endsWith("wav");
                    when(response.statusCode()).thenReturn(200);
                    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type",
                            java.util.List.of(wav?"audio/wav":"image/jpeg")),(name,value)->true));
                    when(response.body()).thenReturn(new java.io.ByteArrayInputStream(wav?wavBytes():photoBytes(1)));
                }
                return response;
            });
            String id=ReflectionTestUtils.invokeMethod(pilot,"submitGameWanFiles",job,Map.of("prompt","test"),urls);
            assertEquals("845",id);
            assertEquals(2,posts.get());
        }finally{pilot.close();}
    }

    @Test void onlyFinalZeroCostAndNonModeratedRejectionCanRetry()throws Exception{
        var data=new ObjectMapper().createObjectNode().put("status","error").put("id",61365242)
            .put("cost",0).put("is_moderation_error",false);
        data.putArray("result").add("Параметры сформированы некорректно. Подробности");
        String id="61365242";
        assertTrue(NeuroReplacementPilotService.rejectedFreeSpeech(data,id));
        assertFalse(NeuroReplacementPilotService.rejectedFreeSpeech(data,"other"));
        assertFalse(NeuroReplacementPilotService.rejectedFreeSpeech(data.deepCopy().put("cost",0.01),id));
        assertFalse(NeuroReplacementPilotService.rejectedFreeSpeech(data.deepCopy().put("is_moderation_error",true),id));
        assertFalse(NeuroReplacementPilotService.rejectedFreeSpeech(data.deepCopy().put("status","processing"),id));
        data.remove("cost");
        assertFalse(NeuroReplacementPilotService.rejectedFreeSpeech(data,id));
    }

    @Test void onlyShortGameSpeechStagesPollFaster(){
        for(String model:new String[]{"tts","chatterbox-speech"}){
            assertEquals(2000,NeuroReplacementPilotService.statusIntervalMs(true,model,0));
            assertEquals(6500,NeuroReplacementPilotService.statusIntervalMs(true,model,30));
            assertEquals(6500,NeuroReplacementPilotService.statusIntervalMs(false,model,0));
        }
        assertEquals(6500,NeuroReplacementPilotService.statusIntervalMs(true,"wan-3",0));
    }

    @Test @Timeout(12)
    @SuppressWarnings({"unchecked","rawtypes"})
    void wanCompletionWakesOnlyTheMatchingGetAndStillVerifiesTheResult() throws Exception{
        var http=mock(HttpClient.class);
        var pilot=new NeuroReplacementPilotService(new ObjectMapper(),http);
        var firstGet=new CountDownLatch(1);
        var gets=new AtomicInteger();
        var pending=(Map<String,CompletableFuture<String>>)ReflectionTestUtils.getField(pilot,"wanReceipts");
        String token="f".repeat(64);
        pending.put(token,new CompletableFuture<>());
        try{
            ReflectionTestUtils.setField(pilot,"key","unit");
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            Object job=ctor.newInstance("job-a","hat-fac7edgamephoto-a","owner");
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(c->{
                HttpRequest req=c.getArgument(0);
                assertEquals("GET",req.method());
                assertTrue(req.uri().getPath().endsWith("/request/get/812"));
                HttpResponse<String> response=mock(HttpResponse.class);
                when(response.statusCode()).thenReturn(200);
                boolean first=gets.incrementAndGet()==1;
                when(response.body()).thenReturn(first?"{\"status\":\"processing\"}":
                    "{\"status\":\"success\",\"result\":[\"https://cdn.gen-api.ru/verified.mp4\"]}");
                firstGet.countDown();
                return response;
            });
            var executor=(ExecutorService)ReflectionTestUtils.getField(pilot,"gameExecutor");
            Future<String> result=executor.submit(()->ReflectionTestUtils.invokeMethod(pilot,"awaitResult",job,"wan-3","812"));
            assertTrue(firstGet.await(3,TimeUnit.SECONDS));
            assertFalse(pilot.receiveWanId("0".repeat(64),"812"));
            assertTrue(pilot.receiveWanId(token,"812"));
            assertEquals("https://cdn.gen-api.ru/verified.mp4",result.get(3,TimeUnit.SECONDS));
            assertEquals(2,gets.get());
            assertTrue(((Map<?,?>)ReflectionTestUtils.getField(pilot,"wanStatusWaiters")).isEmpty());
        }finally{pilot.close();}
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
    private static byte[] fixture(String ext,String... args)throws Exception{
        var file=java.nio.file.Files.createTempFile("hh-wan-scene-",ext);
        try{
            var cmd=new ArrayList<>(java.util.List.of("ffmpeg","-hide_banner","-loglevel","error","-nostdin","-y"));
            cmd.addAll(java.util.List.of(args));
            cmd.add(file.toString());
            var proc=new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if(!proc.waitFor(30,TimeUnit.SECONDS)){proc.destroyForcibly();fail("fixture timeout");}
            assertEquals(0,proc.exitValue(),new String(proc.getInputStream().readAllBytes()));
            return java.nio.file.Files.readAllBytes(file);
        }finally{java.nio.file.Files.deleteIfExists(file);}
    }

    @Test @Timeout(100)
    void gameSyrupReachesPlayableArchiveAfterLostPostAndInterruptedDownload() throws Exception {
        exerciseGameSpeech(false);
    }
    @Test @Timeout(100)
    void freeParameterRejectionStillReachesPlayableArchive() throws Exception {
        exerciseGameSpeech(true);
    }
    @SuppressWarnings({"unchecked","rawtypes"})
    private void exerciseGameSpeech(boolean rejectFreeTts) throws Exception {
        var http=mock(HttpClient.class);
        var pilot=new NeuroReplacementPilotService(new ObjectMapper(),http);
        try{
            ReflectionTestUtils.setField(pilot,"key","unit");
            ReflectionTestUtils.setField(pilot,"referencePublicOrigin","https://test.invalid");
            var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
            pilot.setJdbcTemplate(db);
            var store=mock(ru.hothat.common.storage.ObjectStore.class);
            pilot.setObjectStore(store);
            when(store.configured()).thenReturn(true);
            String id="order-syrup",target="neuro-replacements/game-samples/target.webm";
            var ctor=Class.forName(NeuroReplacementPilotService.class.getName()+"$Job")
                    .getDeclaredConstructor(String.class,String.class,String.class);
            ctor.setAccessible(true);
            Object job=ctor.newInstance(id,"hat-fac7edgamephoto-01","owner");
            ReflectionTestUtils.setField(job,"sceneAssignment","syrup");
            ReflectionTestUtils.setField(job,"sourceCameraKey",target);
            ReflectionTestUtils.setField(job,"sourceVoiceKey",target+"-voice.wav");
            var ids=(Map<String,String>)ReflectionTestUtils.getField(job,"providerRequests");
            ids.put("__diag.videoModel","wan-3");
            ids.put("character-mode","genapi-upload-video-10");
            var files=new ConcurrentHashMap<String,byte[]>();
            byte[] voice=fixture(".wav","-f","lavfi","-i","sine=frequency=220:sample_rate=24000","-t","6.6","-ac","1","-c:a","pcm_s16le");
            byte[] camera=fixture(".webm","-f","lavfi","-i","testsrc2=size=320x180:rate=12","-t","10","-an","-c:v","libvpx","-deadline","realtime","-b:v","180k");
            byte[] video=fixture(".mp4","-f","lavfi","-i","color=c=red:size=320x180:rate=24","-t","10","-an","-c:v","libx264","-preset","ultrafast","-pix_fmt","yuv420p");
            byte[] photo=fixture(".jpg","-f","lavfi","-i","testsrc=size=320x180:rate=1","-frames:v","1","-threads","1");
            for(int i=0;i<3;i++)files.put(target+"-photo-"+i+"-kling-still.jpg",photo);
            when(store.get(anyString())).thenAnswer(c->files.get(c.getArgument(0,String.class)));
            doAnswer(c->{files.put(c.getArgument(0,String.class),c.getArgument(1,byte[].class));return null;})
                .when(store).put(anyString(),any(byte[].class),anyString());
            when(db.update(contains("SET wan_receipt_hash"),anyString(),eq(id),eq("wan-3"))).thenReturn(1);
            when(db.update(contains("SET wan_receipt_id"),eq("303"),anyString(),eq("303"))).thenReturn(1);
            when(db.queryForObject(contains("EXTRACT"),eq(Long.class),eq(id))).thenReturn(5000L);
            var paid=new ArrayList<String>();
            var videoGets=new AtomicInteger();
            var voiceGets=new AtomicInteger();
            var connects=new AtomicInteger();
            when(http.send(any(HttpRequest.class),any(HttpResponse.BodyHandler.class))).thenAnswer(c->{
                HttpRequest req=c.getArgument(0);
                String path=req.uri().getPath();
                HttpResponse res=mock(HttpResponse.class);
                when(res.statusCode()).thenReturn(200);
                if(req.method().equals("POST")){
                    String model=path.substring(path.lastIndexOf('/')+1);
                    if(model.equals("gemini-tts") && connects.incrementAndGet()==1)
                        throw new java.net.ConnectException("refused before upload");
                    paid.add(model);
                    if(rejectFreeTts && model.equals("gemini-tts") && paid.size()==1){
                        when(res.body()).thenReturn("{\"request_id\":100}");
                        return res;
                    }
                    if(model.equals("wan-3")){
                        var slots=(Map<?,?>)ReflectionTestUtils.getField(pilot,"wanReceipts");
                        assertTrue(pilot.receiveWanId((String)slots.keySet().iterator().next(),"303"));
                        throw new java.io.IOException("connection reset");
                    }
                    when(res.body()).thenReturn(model.equals("gemini-tts")?"{\"request_id\":101}":"{\"request_id\":202}");
                }else if(path.contains("/request/get/")){
                    var media=path.substring(path.lastIndexOf('/')+1);
                    if(media.equals("100")){
                        when(res.body()).thenReturn("""
                            {"id":100,"status":"error","cost":0,"is_moderation_error":false,
                             "result":["Параметры сформированы некорректно. Проверьте ввод."]}
                            """);
                        return res;
                    }
                    when(res.body()).thenReturn("{\"status\":\"success\",\"result\":[\"https://cdn.gen-api.ru/"+media+"\"]}");
                }else if(path.equals("/303")){
                    if(videoGets.incrementAndGet()==1)throw new java.io.EOFException();
                    when(res.body()).thenReturn(video);
                }else{
                    assertTrue(path.equals("/101")||path.equals("/202"),path);
                    voiceGets.incrementAndGet();
                    when(res.body()).thenReturn(voice);
                }
                return res;
            });
            ReflectionTestUtils.invokeMethod(pilot,"processGenApiVisualReference",job,camera,"video/webm",voice,"audio/wav");
            assertEquals("ready",ReflectionTestUtils.getField(job,"state"),String.valueOf(ReflectionTestUtils.getField(job,"error")));
            if(rejectFreeTts){
                assertEquals(java.util.List.of("gemini-tts","gemini-tts","chatterbox-speech","wan-3"),paid);
                assertEquals("100",ids.get("tts"));
                assertEquals("101",ids.get("tts-simple"));
            }else assertEquals(java.util.List.of("gemini-tts","chatterbox-speech","wan-3"),paid);
            assertEquals("303",ids.get("wan-3"));
            assertEquals("CONNECTION_RESET",ids.get("__diag.wanTransport"));
            assertEquals(2,videoGets.get());
            assertEquals(2,voiceGets.get());
            byte[] result=files.get("neuro-replacements/owner/"+id+".mp4");
            assertNotNull(result);
            // Source Wan video is 10s. The fixture has 6.6s of speech, a 350ms
            // lead and a 320ms reaction. Assert both tracks and a bounded tail.
            ReflectionTestUtils.invokeMethod(pilot,"verifyPlayableMp4",result,7);
            var probe=ReflectionTestUtils.invokeMethod(pilot,"probeMp4",result);
            double actual=(Double)ReflectionTestUtils.getField(probe,"seconds");
            assertTrue(actual>=7.0&&actual<7.65,"lost speech or excessive tail: "+actual);
        }finally{pilot.close();}
    }
}
