package ru.hothat.testbot.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.store.MatchStore;
import ru.hothat.game.port.RoomLifecyclePort;
import java.io.IOException;
import java.util.*;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/v2")
@PreAuthorize("isAuthenticated()")
public class VoiceModelsController {
    private static final int CHUNK=512*1024;
    private static final Set<Integer> RATES=Set.of(16000,24000,32000,40000,48000);
    private final VoiceModelGateway gateway;
    private final MatchStore matches;
    private final RoomLifecyclePort rooms;
    public VoiceModelsController(VoiceModelGateway gateway,MatchStore matches,RoomLifecyclePort rooms){
        this.gateway=gateway;this.matches=matches;this.rooms=rooms;
    }
    @GetMapping("/voices/available")
    public Map<String,Object> available(@AuthenticationPrincipal HotHatUser user){
        gateway.prepareConferenceInBackground();
        return Map.of("profiles",gateway.configuredProfiles().stream().sorted().toList(),
            "residentProfiles",gateway.residentProfiles().stream().sorted().toList());
    }
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/voices/{profile}/archive/status")
    public ResponseEntity<byte[]> status(@PathVariable String profile){return gateway.post(profile,"/archive/status",new byte[0],2048,45,null,0,0);}
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping(value="/admin/voices/{profile}/archive/chunk",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> chunk(@PathVariable String profile,@RequestParam long offset,HttpServletRequest request)throws IOException{
        VoiceModelGateway.requireProfile(profile);long total=VoiceModelGateway.SIZES.get(profile);
        if(offset<0||offset>=total||offset%CHUNK!=0)throw ApiException.of("RVC_INVALID_ARCHIVE",400);
        return gateway.post(profile,"/archive/chunk?offset="+offset,read(request,(int)Math.min(CHUNK,total-offset)),2048,60,null,0,0);
    }
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/voices/{profile}/archive/finish")
    public ResponseEntity<byte[]> finish(@PathVariable String profile){return gateway.post(profile,"/archive/finish",new byte[0],2048,240,null,0,0);}
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/voices/{profile}/warmup")
    public ResponseEntity<byte[]> warmup(@PathVariable String profile){
        var r=gateway.post(profile,"/warmup",new byte[0],2048,180,null,0,0);gateway.invalidate();return r;
    }
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping(value="/admin/voices/{profile}/convert",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> convert(@AuthenticationPrincipal HotHatUser user,@PathVariable String profile,@RequestParam String streamId,@RequestParam int sampleRate,@RequestParam int sequence,HttpServletRequest request)throws IOException{
        return convertBlock(profile,ownerStream(user,profile,streamId),sampleRate,sequence,request);
    }
    @PreAuthorize("hasRole('OWNER')")
    @PostMapping("/admin/voices/{profile}/close")
    public ResponseEntity<byte[]> close(@AuthenticationPrincipal HotHatUser user,@PathVariable String profile,@RequestParam String streamId){
        return gateway.post(profile,"/close",new byte[0],2048,15,ownerStream(user,profile,streamId),0,0);
    }
    private String ownerStream(HotHatUser user,String profile,String sid){
        if(user==null||!user.owner()||!sid.matches("[0-9a-f]{32}"))throw ApiException.of("OWNER_ONLY",403);
        VoiceModelGateway.requireProfile(profile);return BogdanVoiceController.boundStream(user.uid(),profile,sid);
    }
    private String gameStream(HotHatUser user,String profile,String roomId,String eventId,boolean active){
        VoiceModelGateway.requireProfile(profile);
        if(user==null||!roomId.matches("hat-[a-f0-9]{16}")||!eventId.matches("(?:sab_|test-sab-)[a-f0-9]{8,40}"))throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        if(active){
            if(!rooms.isMember(roomId,user.uid()))throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
            var m=matches.read(roomId);long now=System.currentTimeMillis();
            if(m.getPhase()!=MatchPhase.ACTIVE||m.isPaused()||!user.uid().equals(m.getExplainerUid())||!m.isPlayer(user.uid())||m.getLocks().voiceUntil()<=now||
                Stream.concat(Stream.ofNullable(m.getLastEvent()),m.getRecentEvents().stream()).noneMatch(e->e!=null&&eventId.equals(e.id())&&("voice_"+profile).equals(e.type())&&user.uid().equals(e.targetUid())&&e.gameNumber()==m.getGameNumber()&&e.createdAtMs()<=now&&now-e.createdAtMs()<Math.min(30000,e.durationMs())&&(m.getTurnStartedAtMs()==null||e.createdAtMs()>=m.getTurnStartedAtMs())))
                throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        }
        return BogdanVoiceController.boundStream(user.uid(),roomId,profile+":"+eventId);
    }
    @PostMapping("/game/voices/{profile}/{roomId}/{eventId}/warmup")
    public ResponseEntity<byte[]> gameWarmup(@AuthenticationPrincipal HotHatUser user,@PathVariable String profile,@PathVariable String roomId,@PathVariable String eventId){
        gameStream(user,profile,roomId,eventId,true);gateway.requireAvailable(profile);
        return VoicePcmFormat.gameWarmup(gateway.post(profile,"/warmup",new byte[0],2048,55,null,0,0));
    }
    @PostMapping(value="/game/voices/{profile}/{roomId}/{eventId}/convert",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> gameConvert(@AuthenticationPrincipal HotHatUser user,@PathVariable String profile,@PathVariable String roomId,@PathVariable String eventId,@RequestParam int sampleRate,@RequestParam int sequence,HttpServletRequest request)throws IOException{
        sequence=VoicePcmFormat.sequence(sequence,request.getHeader("X-HH-Sequence"));
        if(sequence>=VoicePcmFormat.maxAdaptiveGameSequence(sampleRate,request.getContentLengthLong()))throw ApiException.of("RVC_INVALID_BLOCK",400);
        String bound=gameStream(user,profile,roomId,eventId,true);
        return convertBlock(profile,BogdanVoiceController.microphoneStream(bound,request.getParameter("streamId")),sampleRate,sequence,request);
    }
    @PostMapping("/game/voices/{profile}/{roomId}/{eventId}/close")
    public ResponseEntity<byte[]> gameClose(@AuthenticationPrincipal HotHatUser user,@PathVariable String profile,@PathVariable String roomId,@PathVariable String eventId,HttpServletRequest request){
        String bound=gameStream(user,profile,roomId,eventId,false);
        return gateway.post(profile,"/close",new byte[0],2048,15,BogdanVoiceController.microphoneStream(bound,request.getParameter("streamId")),0,0);
    }
    private ResponseEntity<byte[]> convertBlock(String profile,String sid,int rate,int seq,HttpServletRequest request)throws IOException{
        if(!RATES.contains(rate)||seq<0||seq>=1000000)throw ApiException.of("RVC_INVALID_BLOCK",400);
        int size=VoicePcmFormat.bytes(rate,request.getContentLengthLong());return gateway.post(profile,"/convert",read(request,size),size,9,sid,seq,rate);
    }
    private static byte[] read(HttpServletRequest request,int size)throws IOException{
        if(request.getContentLengthLong()!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        byte[] bytes=request.getInputStream().readNBytes(size+1);
        if(bytes.length!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        return bytes;
    }
}

