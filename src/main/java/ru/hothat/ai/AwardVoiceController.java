package ru.hothat.ai;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.common.validation.RoomId;
import ru.hothat.config.HotHatUser;
import java.util.List;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/v2/room/{roomId}/ai-players/awards/{game}")
@SecurityRequirement(name="Bearer")
@PreAuthorize("isAuthenticated()")
public class AwardVoiceController {
    private final AwardVoices service;
    @Schema(description="Голосовой участник церемонии")
    public record AwardBot(
        @Schema(description="Идентификатор бота в комнате") String uid,
        @Schema(description="Игровое имя бота") String name,
        @Schema(description="Можно отключить голос этого бота до конца церемонии") boolean canStop){}
    @Schema(description="Голоса в конце партии и общий срок отключения")
    public record AwardStatus(
        @Schema(description="Ожидается освобождение голосов последнего хода") boolean pending,
        @Schema(description="Срок отключения в миллисекундах Unix или ноль") long until,
        @Schema(description="Боты, участвующие в разговоре") List<AwardBot> bots){}
    @PostMapping
    @Operation(summary="Подключить ботов на церемонии один раз за партию")
    public AwardStatus startAwardVoices(@AuthenticationPrincipal HotHatUser user,
            @Parameter(description="Игровая комната") @PathVariable @RoomId String roomId,
            @Parameter(description="Номер завершённой партии") @PathVariable int game){
        return service.controls(user,roomId,game,true,null);
    }
    @GetMapping
    @Operation(summary="Узнать, кто из ботов ещё на связи")
    public AwardStatus currentAwardVoices(@AuthenticationPrincipal HotHatUser user,
            @Parameter(description="Игровая комната") @PathVariable @RoomId String roomId,
            @Parameter(description="Номер завершённой партии") @PathVariable int game){
        return service.controls(user,roomId,game,false,null);
    }
    @DeleteMapping("/{bot}")
    @Operation(summary="Отключить бота до конца церемонии")
    public AwardStatus stopAwardVoice(@AuthenticationPrincipal HotHatUser user,
            @Parameter(description="Игровая комната") @PathVariable @RoomId String roomId,
            @Parameter(description="Номер завершённой партии") @PathVariable int game,
            @Parameter(description="Идентификатор бота в комнате") @PathVariable String bot){
        return service.controls(user,roomId,game,false,bot);
    }
}
