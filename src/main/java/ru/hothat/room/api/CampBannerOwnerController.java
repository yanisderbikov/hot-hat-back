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

import ru.hothat.model.room.RoomPlayer;
import ru.hothat.repository.GetterRoom;

import java.util.List;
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
    private final GetterRoom rooms;

    @GetMapping
    public Map<String, Object> owner(@AuthenticationPrincipal HotHatUser user,
                                     @PathVariable @RoomId String roomId) {
        access.requireRoom(roomId);
        access.requireSeat(user, roomId);
        // Keep uid for existing clients. Never publish delegated identities outside their room.
        List<String> seated = rooms.getPlayers(roomId).stream().map(RoomPlayer::getUid).toList();
        List<String> owners = accounts.accounts(seated).values().stream()
                .filter(account -> !account.guest() && account.owner())
                .map(AccountPort.Account::uid).toList();
        return Map.of("uid", accounts.ownerUid().orElse(""), "uids", owners);
    }
}
