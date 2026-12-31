package ru.hothat.testbot.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import ru.hothat.config.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;

@Component
public class VoiceModelGateway {
    public static final Set<String> PROFILES=Set.of("potsyk","shirik","vini","vitya","toretto","dasha","ghost");
    public static final Map<String,Long> SIZES=Map.of("potsyk",52285122L,"shirik",290309643L,"vini",60038011L,"vitya",65837263L,"toretto",144121776L,"dasha",74749888L,"ghost",142645703L);
    static final long CATALOG_RETRY_MS=25000;
    static final long CATALOG_CACHE_MS=10000;
    private static final String INTERNAL="http://hot-hat-voices-rvc.railway.internal:8080";
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(12)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore admission=new Semaphore(12);
    private final ObjectMapper json;
    private BogdanVoiceController bogdan;
    @org.springframework.beans.factory.annotation.Autowired
    void registerBogdan(BogdanVoiceController provider){bogdan=provider;}
    @Value("${HOT_HAT_VOICES_ENABLED:false}") private boolean enabled;
    @Value("${HOT_HAT_VOICES_TOKEN:}") private String token;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(VoiceModelGateway.class);
    private final java.util.concurrent.atomic.AtomicBoolean preparingConference=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile long conferencePreparedUntil;
    private volatile long residentCheckedAt;
    private volatile Set<String> residentProfiles=Set.of();
    private volatile Map<String,Integer> milestones=Map.of();
    int progress(String profile){
        return System.currentTimeMillis()-residentCheckedAt<30000?milestones.getOrDefault(profile,0):0;
    }
    public Set<String> residentProfiles(){
        return System.currentTimeMillis()-residentCheckedAt<30000?residentProfiles:Set.of();
    }
    // One globally coalesced wake-up; never hold up a joining player's video.
    void prepareConferenceInBackground(){
        if(!enabled||token==null||token.isBlank()||conferencePreparedUntil>System.currentTimeMillis()||
            !preparingConference.compareAndSet(false,true))return;
        Thread task=new Thread(()->{
            try{
                long deadline=System.nanoTime()+Duration.ofSeconds(210).toNanos();
                while(System.nanoTime()<deadline){
                    try{
                        var result=json.readTree(exchange("/prepare-conference","POST",new byte[0],2048,10,null,0,0).getBody());
                        Set<String> ready=new HashSet<>();
                        for(var item:result.path("ready"))if(PROFILES.contains(item.asText()))ready.add(item.asText());
                        var currently=new HashMap<String,Integer>();
                        for(String p:PROFILES){
                            int value=result.path("progress").path(p).asInt(0);
                            if(value==25 || value==50 || value==75)currently.put(p,value);
                        }
                        milestones=Map.copyOf(currently);
                        residentProfiles=Set.copyOf(ready);
                        residentCheckedAt=System.currentTimeMillis();
                        if(ready.containsAll(PROFILES)){
                            conferencePreparedUntil=residentCheckedAt+15000;
                            return;
                        }
                        // A 200 here only means the background job was accepted.
                        // Follow the actual worker until its engines are resident.
                        Thread.sleep(1100);
                    }catch(Exception e){
                        // A single lost poll must not blank the menu. Both
                        // snapshots already expire after 30 s without success.
                        if(Thread.currentThread().isInterrupted())return;
                        try{Thread.sleep(2000);}catch(InterruptedException stop){Thread.currentThread().interrupt();return;}
                    }
                }
            }finally{preparingConference.set(false);}
        },"conference-rvc-prewarm");
        task.setDaemon(true);task.start();
    }

    private volatile Set<String> cached=Set.of();
    private volatile long checkedAt=0;
    public VoiceModelGateway(ObjectMapper json){this.json=json;}
    public static String profileForWeapon(String type){
        if(type==null||!type.startsWith("voice_"))return null;
        String p=type.substring(6);return "bogdan".equals(p)||PROFILES.contains(p)?p:null;
    }
    public static void requireProfile(String p){if(!PROFILES.contains(p))throw ApiException.of("WEAPON_INVALID",400);}
    public Set<String> available(){
        if(!enabled)return Set.of();
        if(System.currentTimeMillis()-checkedAt<CATALOG_CACHE_MS)return cached;
        synchronized(this){
            if(System.currentTimeMillis()-checkedAt<CATALOG_CACHE_MS)return cached;
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(CATALOG_RETRY_MS);
            do {
                try {
                    Set<String> profiles=fetchCatalog();
                    if(profiles.containsAll(PROFILES)){
                        cached=Set.copyOf(profiles);
                        checkedAt=System.currentTimeMillis();
                        LOG.info("VOICE_CATALOG_READY {}",new TreeSet<>(cached));
                        return cached;
                    }
                    // A waking worker may respond with a partial catalog before scanning storage.
                    // Never cache that transient result as ready for starting a match.
                    LOG.debug("VOICE_CATALOG_WARMING {}",profiles);
                } catch(Exception e){
                    if(Thread.currentThread().isInterrupted())break;
                    LOG.debug("VOICE_CATALOG_RETRY {}",e.getClass().getSimpleName());
                }
                if(System.nanoTime()>=deadline)break;
                try{Thread.sleep(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();break;}
            } while(System.nanoTime()<deadline);
            LOG.warn("VOICE_CATALOG_UNAVAILABLE after bounded warmup");
            throw ApiException.of("RVC_UNAVAILABLE",503);
        }
    }
    Set<String> fetchCatalog() throws Exception {
        var data=exchange("/available","GET",new byte[0],8192,5,null,0,0).getBody();
        Set<String> profiles=new HashSet<>();
        var list=json.readTree(data).path("profiles");
        if(!list.isArray())throw new IllegalStateException("Invalid voice catalog");
        for(var item:list)if(PROFILES.contains(item.asText()))profiles.add(item.asText());
        return profiles;
    }
    // The game needs the list of installed engines, not a blocking storage
    // survey. Only residentProfiles can enable a shot (also checked below).
    Set<String> configuredProfiles(){
        return enabled && token!=null && !token.isBlank() ? PROFILES : Set.of();
    }

    // After successful admission only. The two independent workers coalesce
    // concurrent requests, including reconnects and later starts/rematches.
    public void warmForGame(boolean usesVoices){
        if(!usesVoices)return;
        try{prepareConferenceInBackground();}
        catch(RuntimeException unavailable){LOG.debug("Voice pool wake deferred",unavailable);}
        if(bogdan!=null){
            try{bogdan.prepareInBackground();}
            catch(RuntimeException unavailable){LOG.debug("Bogdan wake deferred",unavailable);}
        }
    }
    public void requireAvailable(String p){
        if("bogdan".equals(p)){
            if(bogdan!=null&&bogdan.isPrepared())return;
            if(bogdan!=null)bogdan.prepareInBackground();
            throw ApiException.of("RVC_MODEL_NOT_READY",409);
        }
        if(residentProfiles().contains(p))return;
        prepareConferenceInBackground();
        throw ApiException.of("RVC_MODEL_NOT_READY",409);
    }
    // Only the trusted live agent can reach this bridge. The session determines
    // the profile and owns its isolated stream. No participant audio is stored.
    public ResponseEntity<byte[]> botVoice(String session,String event,String profile,String stream,
            int rate,int seq,byte[] body,String op){
        if(!stream.matches("[a-f0-9]{32}"))throw ApiException.of("RVC_INVALID_BLOCK",400);
        boolean audio=op.equals("convert"),close=op.equals("close");
        if(!audio&&!close&&!op.equals("warmup"))throw ApiException.of("RVC_INVALID_BLOCK",400);
        if(audio&&(seq<0||seq>=VoicePcmFormat.maxAdaptiveGameSequence(rate,body.length)))
            throw ApiException.of("RVC_INVALID_BLOCK",400);
        if(!audio&&body.length!=0)throw ApiException.of("RVC_INVALID_BLOCK",400);
        String sid=BogdanVoiceController.boundStream(session,event,stream);
        if(seq==0&&audio)LOG.info("GAME_BOT_VOICE_OUTPUT event={} profile={} rate={}",event,profile,rate);
        if("bogdan".equals(profile))
            return bogdan.proxy(close?"/stream/close":"/"+op,body,audio?body.length:2048,audio,sid,seq,rate);
        return post(profile,"/"+op,body,audio?body.length:2048,9,sid,seq,rate);
    }
    public void invalidate(){checkedAt=0;}
    public ResponseEntity<byte[]> post(String profile,String path,byte[] body,int limit,int timeout,String stream,int sequence,int rate){
        requireProfile(profile);return exchange("/"+profile+path,"POST",body,limit,timeout,stream,sequence,rate);
    }
    private ResponseEntity<byte[]> exchange(String path,String method,byte[] body,int limit,int timeout,String stream,int seq,int rate){
        if(!enabled||token==null||token.isBlank())throw ApiException.of("RVC_UNAVAILABLE",503);
        if(!admission.tryAcquire())throw ApiException.of("RVC_BUSY",503);
        try{
            var req=HttpRequest.newBuilder(URI.create(INTERNAL+path)).timeout(Duration.ofSeconds(timeout))
                .header("Authorization","Bearer "+token).header("Content-Type","application/octet-stream");
            if(path.endsWith("/warmup"))req.header("X-RVC-Short-Blocks","3");
            if(stream!=null)req.header("X-Stream-Id",stream);
            if(rate>0)req.header("X-Sequence",Integer.toString(seq)).header("X-Sample-Rate",Integer.toString(rate));
            if("GET".equals(method))req.GET();else req.POST(HttpRequest.BodyPublishers.ofByteArray(body));
            var r=client.send(req.build(),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=r.body()){
                if(r.statusCode()!=200)throw ApiException.of("RVC_UNAVAILABLE",r.statusCode()==400||r.statusCode()==409?r.statusCode():503);
                byte[] data=in.readNBytes(limit+1);
                if(data.length>limit||(rate>0&&data.length!=limit))throw ApiException.of("RVC_INVALID_RESPONSE",503);
                var response=ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store");
                r.headers().firstValue("X-RVC-Compute-Ms").ifPresent(v->response.header("X-RVC-Compute-Ms",v));
                return response.contentType(rate>0?MediaType.APPLICATION_OCTET_STREAM:MediaType.APPLICATION_JSON).body(data);
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw ApiException.of("RVC_UNAVAILABLE",503);}
        catch(java.io.IOException e){throw ApiException.of("RVC_UNAVAILABLE",503);}
        finally{admission.release();}
    }
}
