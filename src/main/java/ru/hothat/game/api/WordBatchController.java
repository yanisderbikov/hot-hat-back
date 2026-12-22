package ru.hothat.game.api;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import ru.hothat.common.validation.RoomId;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.api.dto.WordBatchRequestDTO;
import ru.hothat.game.usecase.ResolveWordBatchUseCase;

@Validated @RestController @RequiredArgsConstructor
@RequestMapping("/api/v2/game/{roomId}/turn/words")
public class WordBatchController {
    private final ResolveWordBatchUseCase batch;
    @PreAuthorize("isAuthenticated()")
    @PostMapping("/batch")
    public ResolveWordBatchUseCase.Result resolve(@AuthenticationPrincipal HotHatUser user,
         @PathVariable @RoomId String roomId,@Valid @RequestBody WordBatchRequestDTO request){
        return batch.run(user,roomId,request);
    }
}
