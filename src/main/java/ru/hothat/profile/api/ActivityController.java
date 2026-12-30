package ru.hothat.profile.api;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import ru.hothat.config.ApiException;
import ru.hothat.profile.store.ActivityStore;

import java.util.List;

@Hidden
@RestController
@RequestMapping("/api/v2/profile/me/activity")
@SecurityRequirement(name="Bearer")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class ActivityController {
    private final ActivityStore store;
    private final ru.hothat.auth.spi.AccountPort accounts;

    public record Viewed(@NotBlank @Size(max=12) String kind,
                         @NotBlank @Size(max=256) String key,
                         @NotBlank @Size(max=256) String revision) {}

    public record ViewedBatch(@NotNull @Size(min=1,max=64) List<@NotNull @Valid Viewed> items) {}

    private boolean preview(HotHatUser user) {
        return user.owner() && accounts.ownerUid().filter(user.uid()::equals).isPresent();
    }

    @GetMapping
    public List<ActivityStore.Update> list(@AuthenticationPrincipal HotHatUser user) {
        if(user.guest()) throw ApiException.of("AUTH_REQUIRED",403);
        return store.read(user.uid(),preview(user));
    }

    @GetMapping("/partners")
    public java.util.Map<String,Object> partners(@AuthenticationPrincipal HotHatUser user){
        if(user.guest())throw ApiException.of("AUTH_REQUIRED",403);
        return store.partners(user.uid());
    }

    @PutMapping
    public void viewed(@AuthenticationPrincipal HotHatUser user,@Valid @RequestBody Viewed item) {
        if(user.guest()) throw ApiException.of("AUTH_REQUIRED",403);
        store.seenBatch(user.uid(),List.of(update(item)),preview(user));
    }

    @PutMapping("/viewed")
    public void viewedBatch(@AuthenticationPrincipal HotHatUser user,@Valid @RequestBody ViewedBatch batch) {
        if(user.guest()) throw ApiException.of("AUTH_REQUIRED",403);
        store.seenBatch(user.uid(),batch.items().stream().map(ActivityController::update).toList(),preview(user));
    }

    private static ActivityStore.Update update(Viewed item) {
        return new ActivityStore.Update(item.kind(),item.key(),item.revision(),null);
    }
}
