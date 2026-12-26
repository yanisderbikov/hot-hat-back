package ru.hothat.testbot.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.hothat.common.storage.ObjectStore;
import java.util.*;
import java.nio.*;
import java.io.*;
import javax.sound.sampled.AudioSystem;
import ru.hothat.testbot.usecase.GameVoiceBand;

/** Temporary read-only incident probe. No uploaded media, URLs, storage keys,
 * usernames, transcripts or participant identifiers are returned to clients or logs. */
@Component @RequiredArgsConstructor @Slf4j
class MatchMediaVerification {
    private final JdbcTemplate db;
    private final ObjectStore storage;
    private final VoiceModelGateway pool;
    @org.springframework.beans.factory.annotation.Value("${HOT_HAT_BOGDAN_TOKEN:}") private String bogdanToken;
    @org.springframework.beans.factory.annotation.Value("${HOT_HAT_BOGDAN_ENABLED:false}") private boolean bogdanEnabled;
    private org.springframework.http.ResponseEntity<byte[]> singlePost(String path,byte[] data,String sid)throws Exception{
        if(!bogdanEnabled||bogdanToken==null||bogdanToken.isBlank())throw new IOException();
        var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://hot-hat-bogdan-rvc.railway.internal:8080"+path))
            .timeout(java.time.Duration.ofSeconds(55)).header("Authorization","Bearer "+bogdanToken)
            .header("X-Stream-Id",sid).header("X-RVC-Short-Blocks","3").header("X-Sample-Rate","24000")
            .header("X-Sequence","0").header("Content-Type","application/octet-stream")
            .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(data)).build();
        var r=java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build()
            .send(req,java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        if(r.statusCode()!=200)throw new IOException();
        return org.springframework.http.ResponseEntity.ok(r.body());
    }
    private final ObjectMapper json;
    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        java.util.concurrent.CompletableFuture.runAsync(()->{
            if(java.time.Instant.now().isAfter(java.time.Instant.parse("2026-12-26T22:00:00Z")))return;
            try{ checkOrder(); }catch(Exception e){log.warn("GAME_MEDIA_CHECK mapping={}",e.getClass().getSimpleName());}
            try{
                if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT FROM room WHERE phase='active')",Boolean.class))){
                    log.info("GAME_MEDIA_CHECK skip busy"); return;
                }
                var profiles=new ArrayList<>(VoiceModelGateway.PROFILES);
                profiles.add("bogdan");
                for(int retry=0;retry<5&&!profiles.isEmpty();retry++){
                    for(var profile:List.copyOf(profiles)){
                        if(Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT FROM room WHERE phase='active')",Boolean.class)))return;
                        if(runModel(profile))profiles.remove(profile);
                    }
                    if(!profiles.isEmpty())Thread.sleep(12500);
                }
            }catch(Exception e){log.warn("GAME_MEDIA_CHECK test={}",e.getClass().getSimpleName());}
        });
    }
    private void checkOrder() throws Exception {
        var r=db.queryForMap("""
           SELECT j.source_voice_key AS wav, j.final_video_key AS video, o.reference_key=j.source_camera_key AS cam,
             j.source_voice_key=o.reference_key||'-voice.wav' AS linked,
             o.reference_key=t.object_key AS target, o.reference_key=a.object_key AS requester,
             a.object_key AS other, o.target_uid<>o.requester_uid AS distinct_players,
             (SELECT p.consent FROM hh_highlight_game g JOIN hh_highlight_player p ON p.game_id=g.id
              WHERE g.room_id=o.room_id AND g.game_number=o.game_number AND p.uid=o.target_uid LIMIT 1) AS consent
           FROM neuro_game_order o JOIN neuro_replacement_job j ON j.job_id=o.id
            LEFT JOIN neuro_game_reference t ON t.room_id=o.room_id AND t.game_number=o.game_number AND t.player_uid=o.target_uid
            LEFT JOIN neuro_game_reference a ON a.room_id=o.room_id AND a.game_number=o.game_number AND a.player_uid=o.requester_uid
           WHERE o.id=? AND o.test_order
           ""","e1796e29-a096-4604-a353-992c89f9cb64");
        log.info("GAME_MEDIA_CHECK target={} requester={} linked={} camera={} distinct={} consent={}",
           r.get("target"),r.get("requester"),r.get("linked"),r.get("cam"),r.get("distinct_players"),r.get("consent"));
        if(!Boolean.TRUE.equals(r.get("linked")))return;
        var input=storage.get((String)r.get("wav"));
        log.info("GAME_MEDIA_CHECK input={}",pitch(input));
        if(r.get("other")!=null){
            var other=storage.get(r.get("other")+"-voice.wav");
            log.info("GAME_MEDIA_CHECK coincidentAudio={} inputLevels={} otherLevels={}",overlap(input,other),levels(input),levels(other));
            log.info("GAME_MEDIA_CHECK other={} sameBytes={}",pitch(other),Arrays.equals(input,other));
        }
        String video=(String)r.get("video");
        if(video==null||!video.endsWith(".mp4"))return;
        log.info("GAME_MEDIA_CHECK speech={}",pitch(storage.get(video.substring(0,video.length()-4)+"-lipsync-voice.wav")));
        var file=java.nio.file.Files.createTempFile("audio-check-",".mp4");
        try{
            java.nio.file.Files.write(file,storage.get(video));
            var ff=new ProcessBuilder("ffmpeg","-nostdin","-loglevel","error","-i",file.toString(),"-vn","-ac","1","-ar","24000","-t","10","-f","wav","pipe:1").redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try{var raw=ff.getInputStream().readNBytes(600000);log.info("GAME_MEDIA_CHECK output={}",pitch(raw));}finally{ff.destroyForcibly();}
        }finally{java.nio.file.Files.deleteIfExists(file);}
    }
    private double[] series(byte[] wav)throws Exception{
        try(var stream=AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))){
            var b=ByteBuffer.wrap(stream.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            double[] result=new double[b.remaining()/4];
            for(int i=0;i<result.length;i++)result[i]=(b.get()+b.get()+b.get()+b.get())*.25;
            return result;
        }
    }
    private String levels(byte[] wav)throws Exception{
        double[] data=series(wav);
        var a=new ArrayList<Integer>();var b=new ArrayList<Integer>();
        for(int i=0;i+3000<=data.length;i+=3000){
            var pitches=GameVoiceBand.values(wav,i*4,3000*4);
            double power=0;for(int j=i;j<i+3000;j++)power+=data[j]*data[j];
            if(pitches.size()>=3)(pitches.get(pitches.size()/2)<155?a:b).add((int)Math.sqrt(power/3000));
        }
        return "lo="+a+" hi="+b;
    }
    private int overlap(byte[] wav,byte[] other)throws Exception{
        var a=series(wav);var b=series(other);int count=0;
        // Count short, strongly correlated blocks even if VAD removed different gaps.
        for(int start=0;start+600<=a.length;start+=600){
            double aa=0;for(int i=0;i<600;i++)aa+=a[start+i]*a[start+i];
            if(aa<600*220*220)continue;
            for(int s=0;s+600<=b.length;s+=3){
                double ab=0,bb=0;for(int i=0;i<600;i+=5){double x=b[s+i];ab+=a[start+i]*x;bb+=x*x;}
                if(bb>0&&5*ab*ab>aa*bb*.56){count++;break;}
            }
        }return count;
    }
    private String pitch(byte[] wav)throws Exception{
        var values=ru.hothat.testbot.usecase.GameVoiceBand.values(wav);int n=values.size();
        return n<3?"unknown":List.of(n,values.get(n/4),values.get(n/2),values.get(3*n/4)).toString();
    }
    private boolean runModel(String profile){
        boolean single=profile.equals("bogdan");
        String sid=UUID.randomUUID().toString().replace("-","");
        try {
            var warm=json.readTree((single?singlePost("/warmup",new byte[0],sid):pool.post(profile,"/warmup",new byte[0],2048,55,null,0,0)).getBody());
            int ms=warm.path("block_ms").asInt();
            if(!warm.path("ready").asBoolean()||!profile.equals(warm.path("profile").asText())||ms<80||ms>800)throw new IOException();
            var pcm=ByteBuffer.allocate(48*ms).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<24*ms;i++){double t=i/24000.0; pcm.putShort((short)(5200*Math.sin(6.283*(173+90*t)*t)*(1-.3*Math.cos(32*t))));}
            long start=System.nanoTime();byte[] data=pcm.array();
            var out=(single?singlePost("/convert",data,sid):pool.post(profile,"/convert",data,data.length,9,sid,0,24000)).getBody();
            long elapsed=(System.nanoTime()-start)/1000000;
            int peak=0;
            var view=ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            while(view.hasRemaining())peak=Math.max(peak,Math.abs((int)view.get()));
            log.info("GAME_MEDIA_CHECK model={} hash={} block={} elapsed={} changed={} peak={}",profile,warm.path("sha256").asText(),ms,elapsed,!Arrays.equals(data,out),peak);return true;
        }catch(Exception e){log.warn("GAME_MEDIA_CHECK model={} error={}",profile,e.getClass().getSimpleName());return false;}
        finally{try{if(single)singlePost("/stream/close",new byte[0],sid);else pool.post(profile,"/close",new byte[0],2048,9,sid,0,0);}catch(Exception ignored){}}
    }
}
