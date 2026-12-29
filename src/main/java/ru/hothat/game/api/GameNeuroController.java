package ru.hothat.game.api;

import lombok.RequiredArgsConstructor;
import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.usecase.GameNeuroService;
import ru.hothat.game.usecase.NeuroTrace;
import java.util.*;
import java.io.IOException;

@RestController
@io.swagger.v3.oas.annotations.security.SecurityRequirement(name = "Bearer")
@RequiredArgsConstructor
@Hidden
@RequestMapping("/api/v2/game")
public class GameNeuroController {
    private final GameNeuroService service;
    @PostMapping("/{roomId}/neuro/trace")
    @PreAuthorize("@gameAuthz.isMemberOrSpectator(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> trace(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
            @RequestBody NeuroTrace.Batch batch){
        NeuroTrace.record(roomId,user.uid(),batch);
        return ResponseEntity.noContent().build();
    }
    public record OrderRequest(String id,String preset,String targetUid,String scenario){}
    @GetMapping("/{roomId}/neuro")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public Map<String,Object> panel(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId){
        return service.panel(user,roomId);
    }
    @PostMapping(value="/{roomId}/neuro/reference",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> enroll(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
        @RequestParam boolean consent,@RequestPart MultipartFile video) throws IOException {
        service.enroll(user,roomId,consent,video); return ResponseEntity.noContent().build();
    }
    public record Preparation(int gameNumber,boolean consent,String claimId,boolean manualStart,boolean release){}
    @PostMapping("/{roomId}/neuro/preparation")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public Map<String,Object> prepare(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
            @RequestBody Preparation request){
        if(request.release()){
            service.releasePreparation(user,roomId,request.gameNumber(),request.claimId());
            return Map.of("released",true);
        }
        return service.prepare(user,roomId,request.gameNumber(),request.consent(),request.claimId(),request.manualStart());
    }
    @PostMapping(value="/{roomId}/neuro/preparation/media",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> saveSample(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
            @RequestParam int gameNumber,@RequestParam String claimId,@RequestPart MultipartFile video,
            @RequestPart(value="voice",required=false) MultipartFile voice)throws IOException{
        service.saveSample(user,roomId,gameNumber,claimId,video,voice);
        return ResponseEntity.noContent().build();
    }
    @PostMapping("/{roomId}/neuro/consent")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> consent(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId){
        service.consent(user,roomId);return ResponseEntity.noContent().build();
    }
    public record CaptureStartRequest(List<String> orderIds, String captureId){}
    @PostMapping("/{roomId}/neuro/orders/{id}/capture-start")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public Map<String,Object> captureStart(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id,
            @RequestBody(required=false) CaptureStartRequest request){
        List<String> accepted=service.captureStartGroup(user,roomId,id,request==null?null:request.orderIds(),
                request==null?null:request.captureId());
        return Map.of("accepted",accepted.contains(id),"acceptedIds",accepted);
    }
    @PostMapping(value="/{roomId}/neuro/orders/{id}/capture",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> captureUpload(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id,
        @RequestParam(required=false) List<String> orderIds,@RequestPart MultipartFile video)throws IOException{
        service.captureUpload(user,roomId,id,orderIds,video);return ResponseEntity.noContent().build();
    }
    public record CaptureAbortRequest(String code){}
    @PostMapping("/{roomId}/neuro/orders/{id}/capture-abort")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> captureAbort(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id,
            @RequestBody(required=false) CaptureAbortRequest req){
        service.captureAbort(user,roomId,id,req==null?null:req.code());return ResponseEntity.noContent().build();
    }
    @PostMapping("/{roomId}/neuro/orders")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public Map<String,Object> order(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@RequestBody OrderRequest req){
        return NeuroTrace.action("order",roomId,user.uid(),req.id(),()->service.order(user,roomId,req.id(),req.preset(),req.targetUid(),req.scenario()));
    }
    @PostMapping("/{roomId}/neuro/orders/{id}/apply")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public Map<String,Object> apply(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id){
        return NeuroTrace.action("apply",roomId,user.uid(),id,()->service.apply(user,roomId,id));
    }
    public record ObservedTiming(Long elapsedMs){}
    @PostMapping("/{roomId}/neuro/orders/{id}/observed")
    @PreAuthorize("hasRole('USER')")
    public ResponseEntity<Void> observed(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
            @PathVariable String id,@RequestBody ObservedTiming req){
        service.generationObserved(user,roomId,id,req.elapsedMs());
        return ResponseEntity.noContent().build();
    }
    @GetMapping("/{roomId}/neuro/test-report")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public List<Map<String,Object>> testReport(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@RequestParam int gameNumber){
        return service.testReport(user,roomId,gameNumber);
    }
    @GetMapping("/neuro/arsenal")
    @PreAuthorize("hasRole('USER')")
    public Map<String,Object> arsenal(@AuthenticationPrincipal HotHatUser user,
            @RequestParam(defaultValue="false") boolean all,@RequestParam(defaultValue="0") int offset){
        return service.arsenal(user,all,offset);
    }
    @GetMapping("/neuro/history")
    @PreAuthorize("hasRole('USER')")
    public List<Map<String,Object>> history(@AuthenticationPrincipal HotHatUser user){return service.history(user);}
    @GetMapping("/neuro/history/{id}/preview")
    @PreAuthorize("hasRole('USER')")
    public ResponseEntity<byte[]> preview(@AuthenticationPrincipal HotHatUser user,@PathVariable String id){return video(service.preview(user,id));}
    @GetMapping("/{roomId}/neuro/orders/{id}/playback")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<byte[]> playback(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id){
        return video(service.playback(user,roomId,id));
    }
    @GetMapping("/{roomId}/neuro/orders/{id}/scene")
    @PreAuthorize("@gameAuthz.isMemberOrSpectator(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<byte[]> scene(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id,@RequestParam String eventId){
        return NeuroTrace.action("scene",roomId,user.uid(),id,()->video(service.scene(roomId,id,eventId,user.uid())));
    }
    @PostMapping("/{roomId}/neuro/orders/{id}/scene-result")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> sceneResult(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,
            @PathVariable String id,@RequestBody PlaybackResult req){
        NeuroTrace.action("ack",roomId,user.uid(),id,()->{
            service.sceneResult(user,roomId,id,req.eventId(),req.played(),req.errorCode());
            return true;
        });
        return ResponseEntity.noContent().build();
    }
    public record PlaybackResult(String eventId,boolean played,String errorCode){}
    @PostMapping("/{roomId}/neuro/orders/{id}/playback-result")
    @PreAuthorize("@gameAuthz.isPlayer(#roomId) and @gameAuthz.outsidePractice(#roomId)")
    public ResponseEntity<Void> playbackResult(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable String id,@RequestBody PlaybackResult req){
        service.playbackResult(user,roomId,id,req.eventId(),req.played(),req.errorCode());return ResponseEntity.noContent().build();
    }
    private ResponseEntity<byte[]> video(byte[] data){return ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(MediaType.valueOf("video/mp4")).body(data);}
}



