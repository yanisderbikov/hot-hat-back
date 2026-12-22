package ru.hothat.highlight;

import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import ru.hothat.config.HotHatUser;
import ru.hothat.config.ApiException;
import java.util.*;

@RestController
@RequestMapping("/api/v2/highlights")
@RequiredArgsConstructor
public class HighlightController {
    private final GameHighlights highlights;
    public record Session(Boolean consent,boolean capture){}
    public record Finish(boolean leaving){}
    @PostMapping("/room/{roomId}/{game}/session")
    public Map<String,Object> session(@AuthenticationPrincipal HotHatUser user,@PathVariable String roomId,@PathVariable int game,@RequestBody Session body){return highlights.session(user,roomId,game,body.consent(),body.capture());}
    @PostMapping("/{id}/mark")
    public ResponseEntity<Void> mark(@AuthenticationPrincipal HotHatUser user,@PathVariable String id){highlights.mark(user,id);return ResponseEntity.noContent().build();}
    @PostMapping("/{id}/finish")
    public ResponseEntity<Void> finish(@AuthenticationPrincipal HotHatUser user,@PathVariable String id,@RequestBody Finish body){highlights.finish(user,id,body.leaving());return ResponseEntity.noContent().build();}
    @PostMapping(value="/{id}/segments",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> segment(@AuthenticationPrincipal HotHatUser user,@PathVariable String id,@RequestParam String sid,@RequestParam long start,@RequestParam int duration,@RequestParam double score,@RequestParam MultipartFile file) throws Exception {
        if(file.getSize()>1_500_000)throw ApiException.of("HIGHLIGHT_INVALID_SEGMENT",400);
        highlights.segment(user,id,sid,start,duration,score,file.getBytes());return ResponseEntity.noContent().build();
    }
    @GetMapping("/{id}") public Map<String,Object> info(@AuthenticationPrincipal HotHatUser user,@PathVariable String id){return highlights.info(user,id);}
    @GetMapping("/mine") public List<Map<String,Object>> mine(@AuthenticationPrincipal HotHatUser user,@RequestParam(defaultValue="0") int offset){return highlights.library(user,false,offset);}
    @GetMapping("/archive") public List<Map<String,Object>> archive(@AuthenticationPrincipal HotHatUser user,@RequestParam(defaultValue="0") int offset){return highlights.library(user,true,offset);}
    @PutMapping("/{id}/save") public Map<String,Object> save(@AuthenticationPrincipal HotHatUser user,@PathVariable String id){return highlights.save(user,id);}
    @PostMapping("/{id}/share") public Map<String,Object> share(@AuthenticationPrincipal HotHatUser user,@PathVariable String id){return highlights.share(user,id);}
    @GetMapping("/share/{token}") public ResponseEntity<Map<String,Object>> shared(@PathVariable String token){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(highlights.publicClip(token));}
    @GetMapping("/{id}/portrait") public ResponseEntity<byte[]> portrait(@AuthenticationPrincipal HotHatUser user,@PathVariable String id)throws Exception{
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("video/mp4")).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=HOT-HAT-vertical.mp4").body(highlights.portrait(user,id));
    }
}
