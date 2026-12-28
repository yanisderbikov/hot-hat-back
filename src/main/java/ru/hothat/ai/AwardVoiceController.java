package ru.hothat.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.common.validation.RoomId;
import ru.hothat.config.HotHatUser;
import java.util.Map;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/v2/room/{roomId}/ai-players/awards/{game}")
@PreAuthorize("isAuthenticated()")
public class AwardVoiceController {
    private final AwardVoices service;
    @PostMapping
    public Map<String,Object> start(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game){
        return service.controls(user,roomId,game,true,null);
    }
    @GetMapping
    public Map<String,Object> status(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game){
        return service.controls(user,roomId,game,false,null);
    }
    @DeleteMapping("/{bot}")
    public Map<String,Object> stop(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game,@PathVariable String bot){
        return service.controls(user,roomId,game,false,bot);
    }
}
