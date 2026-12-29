package ru.hothat.profile.api;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import ru.hothat.profile.store.GuideStore;

import java.util.List;

@Hidden
@RestController
@RequestMapping("/api/v2/profile/me/guide")
@SecurityRequirement(name="Bearer")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class GuideController {
    private final GuideStore store;
    public record Progress(@NotBlank @Pattern(regexp="[a-z][a-z0-9-]{0,47}") String section,boolean enabled) {}
    public record History(List<String> sections) {}

    @GetMapping
    public History read(@AuthenticationPrincipal HotHatUser user) {
        return new History(store.sections(user.uid()));
    }
    @PutMapping
    public History record(@AuthenticationPrincipal HotHatUser user,@Valid @RequestBody Progress request) {
        store.record(user.uid(),request.section(),request.enabled());
        return read(user);
    }
}
