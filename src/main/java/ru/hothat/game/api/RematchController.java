package ru.hothat.game.api;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.usecase.RematchReadiness;
import ru.hothat.common.validation.RoomId;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/room/{roomId}/rematch/{game}")
@PreAuthorize("hasRole('USER')")
public class RematchController {
    private final RematchReadiness readiness;
    @GetMapping
    public RematchReadiness.Status status(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game){
        return readiness.change(user,roomId,game,null);
    }
    @PutMapping
    public RematchReadiness.Status ready(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game){
        return readiness.change(user,roomId,game,true);
    }
    @DeleteMapping
    public RematchReadiness.Status cancel(@AuthenticationPrincipal HotHatUser user,@PathVariable @RoomId String roomId,@PathVariable int game){
        return readiness.change(user,roomId,game,false);
    }
}
