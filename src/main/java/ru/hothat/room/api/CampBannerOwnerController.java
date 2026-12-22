package ru.hothat.room.api;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import ru.hothat.auth.spi.AccountPort;
import ru.hothat.common.validation.RoomId;
import ru.hothat.config.HotHatUser;
import ru.hothat.room.usecase.RoomAccessGuard;

import java.util.Map;

/** SCRUM-77. Trusted owner identity for the existing LiveKit coordinator.
 * Only room members may look it up. A room host or ordinary admin is not the owner.
 * No per-frame calls or database writes.
 */
@Validated
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/room/{roomId}/camp-banner-owner")
@PreAuthorize("hasRole('USER')")
@SecurityRequirement(name = "Bearer")
public class CampBannerOwnerController {
    private final AccountPort accounts;
    private final RoomAccessGuard access;

    @GetMapping
    public Map<String, String> owner(@AuthenticationPrincipal HotHatUser user,
                                     @PathVariable @RoomId String roomId) {
        access.requireRoom(roomId);
        access.requireSeat(user, roomId);
        return Map.of("uid", accounts.ownerUid().orElse(""));
    }
}
