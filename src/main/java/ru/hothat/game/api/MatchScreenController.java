package ru.hothat.game.api;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import ru.hothat.common.validation.RoomId;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;

import java.time.Clock;

@SecurityRequirement(name="Bearer")
@RestController
@Validated
@RequiredArgsConstructor
@RequestMapping("/api/v2/game/{roomId}/screen")
@PreAuthorize("@gameAuthz.isMemberOrSpectator(#roomId)")
public class MatchScreenController {
    private final MatchStore matches;
    private final Clock clock;
    @Schema(name="MatchScreenStatus",description="Состояние загрузки игрового экрана у участников текущей партии")
    public record Status(
        @Schema(description="Номер партии в комнате") int gameNumber,
        @Schema(description="Число игроков без подтверждения показа экрана") int pending,
        @Schema(description="Общий момент начала в миллисекундах Unix, до готовности всех равен нулю") long epochMs,
        @Schema(description="Время сервера в миллисекундах Unix") long serverNowMs) {}

    @PostMapping("/{game}")
    @Transactional
    public Status present(@AuthenticationPrincipal HotHatUser user,
                          @Parameter(description="Идентификатор комнаты") @PathVariable @RoomId String roomId,
                          @Parameter(description="Номер партии") @PathVariable int game,
                          @Parameter(description="При первом показе 0, при возврате время начала текущей паузы")
                          @RequestParam(required=false) Long resume) {
        MatchSession session = matches.open(roomId);
        MatchState s = session.state();
        if (game != s.getGameNumber()) throw ApiException.of("GAME_CHANGED", 409);
        if (s.confirmScreen(user.uid(), clock.millis(), resume)) session.commit();
        return status(s);
    }

    @GetMapping("/{game}")
    @Transactional(readOnly = true)
    public Status read(@Parameter(description="Идентификатор комнаты") @PathVariable @RoomId String roomId,
                          @Parameter(description="Номер партии") @PathVariable int game) {
        MatchState s = matches.read(roomId);
        if (game != s.getGameNumber()) throw ApiException.of("GAME_CHANGED", 409);
        return status(s);
    }

    private Status status(MatchState s) {
        return new Status(s.getGameNumber(), s.getPendingScreens() == null ? 0 : s.getPendingScreens().size(),
                s.getSceneEpochMs(), clock.millis());
    }
}
