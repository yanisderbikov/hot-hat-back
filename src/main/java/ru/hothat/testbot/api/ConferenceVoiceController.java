package ru.hothat.testbot.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.conference.usecase.ConferenceAccess;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import java.io.IOException;
import java.util.Set;

/** Opt-in call effects, restricted to role-approved profiles and
 * authenticated members of an open conference. No admin or archive access. */
@RestController
@RequestMapping("/api/v2/conference/{conferenceId}/voices/{profile}")
@PreAuthorize("hasRole('USER')")
public class ConferenceVoiceController {
    static final Set<String> PROFILES = Set.of("bogdan","vini","toretto","dasha","ghost");
    static final Set<String> OWNER_EXTRAS = Set.of("potsyk","shirik","vitya");
    static Set<String> allowedProfiles(HotHatUser user){
        if(user==null||!user.owner())return PROFILES;
        var all=new java.util.HashSet<>(PROFILES);all.addAll(OWNER_EXTRAS);return Set.copyOf(all);
    }
    private static final Set<Integer> RATES = Set.of(16000,24000,32000,40000,48000);
    private final ConferenceAccess access;
    private final BogdanVoiceController bogdan;
    private final VoiceModelGateway gateway;

    public ConferenceVoiceController(ConferenceAccess access,BogdanVoiceController bogdan,VoiceModelGateway gateway){
        this.access=access;this.bogdan=bogdan;this.gateway=gateway;
    }

    public static void requireProfile(HotHatUser user,String profile){
        if(!allowedProfiles(user).contains(profile))throw ApiException.of("RVC_INVALID_PROFILE",400);
    }

    private void requireMember(HotHatUser user,String conferenceId,String profile){
        requireProfile(user,profile);
        if(user==null||user.guest())throw ApiException.of("CONFERENCE_INVITE_REQUIRED",403);
        access.requireParticipant(conferenceId,user.uid());
    }

    private static String boundStream(HotHatUser user,String conferenceId,String profile,String streamId){
        requireProfile(user,profile);
        if(user==null||user.guest()||conferenceId==null||!conferenceId.matches("vc-[a-f0-9]{16}")||
            streamId==null||!streamId.matches("[0-9a-f]{32}"))throw ApiException.of("RVC_INVALID_BLOCK",400);
        return BogdanVoiceController.boundStream(user.uid(),conferenceId,profile+":"+streamId);
    }

    // No microphone access or PCM transfer here. Start both private workers
    // in parallel with LiveKit; every client shares bounded background jobs.
    @PostMapping("/prepare")
    public ResponseEntity<java.util.Map<String,Object>> prepare(@AuthenticationPrincipal HotHatUser user,@PathVariable String conferenceId,@PathVariable String profile){
        requireMember(user,conferenceId,profile);
        if(!profile.equals("bogdan"))throw ApiException.of("RVC_INVALID_PROFILE",400);
        try{bogdan.prepareInBackground();}catch(ApiException ignored){/* independently optional */}
        gateway.prepareConferenceInBackground();
        var ready=new java.util.TreeSet<>(gateway.residentProfiles());
        var allowed=allowedProfiles(user);
        ready.retainAll(allowed);
        if(bogdan.isPrepared())ready.add("bogdan");
        var progress=new java.util.TreeMap<String,Integer>();
        for(String p:allowed)progress.put(p,ready.contains(p)?100:
                "bogdan".equals(p)?bogdan.progress():gateway.progress(p));
        return ResponseEntity.accepted().body(java.util.Map.of("ready",ready,"profiles",new java.util.TreeSet<>(allowed),"progress",progress));
    }

    @PostMapping("/warmup")
    public ResponseEntity<byte[]> warmup(@AuthenticationPrincipal HotHatUser user,@PathVariable String conferenceId,@PathVariable String profile){
        requireMember(user,conferenceId,profile);
        return profile.equals("bogdan")
            ? bogdan.proxy("/warmup",new byte[0],2048,false,null,0,0)
            : gateway.post(profile,"/warmup",new byte[0],2048,180,null,0,0);
    }

    @PostMapping(value="/convert",consumes=MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> convert(@AuthenticationPrincipal HotHatUser user,@PathVariable String conferenceId,
            @PathVariable String profile,@RequestParam String streamId,@RequestParam int sampleRate,
            @RequestParam int sequence,HttpServletRequest request)throws IOException{
        requireMember(user,conferenceId,profile);
        String stream=boundStream(user,conferenceId,profile,streamId);
        if(!RATES.contains(sampleRate)||sequence<0||sequence>=1000000)
            throw ApiException.of("RVC_INVALID_BLOCK",400);
        int size=VoicePcmFormat.bytes(sampleRate,request.getContentLengthLong());
        if(request.getContentLengthLong()!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        byte[] pcm=request.getInputStream().readNBytes(size+1);
        if(pcm.length!=size)throw ApiException.of("RVC_INVALID_BLOCK",400);
        return profile.equals("bogdan")
            ? bogdan.proxy("/convert",pcm,size,true,stream,sequence,sampleRate)
            : gateway.post(profile,"/convert",pcm,size,9,stream,sequence,sampleRate);
    }

    @PostMapping("/close")
    public ResponseEntity<byte[]> close(@AuthenticationPrincipal HotHatUser user,@PathVariable String conferenceId,
            @PathVariable String profile,@RequestParam String streamId){
        // A dismissed participant can still release only their own derived
        // stream after losing membership. They cannot warm up or convert.
        String stream=boundStream(user,conferenceId,profile,streamId);
        return profile.equals("bogdan")
            ? bogdan.proxy("/stream/close",new byte[0],2048,false,stream,0,0)
            : gateway.post(profile,"/close",new byte[0],2048,15,stream,0,0);
    }
}
