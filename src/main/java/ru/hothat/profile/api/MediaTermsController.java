package ru.hothat.profile.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.hothat.profile.spi.MediaPermissions;

import java.util.List;

@SecurityRequirements
@RestController
@Tag(name = "Profile · согласия")
public class MediaTermsController {
    @Schema(description = "Условия записи и игровых подмен")
    public record MediaTermsResponseDTO(
            @Schema(description = "Редакция условий") String version,
            @Schema(description = "Пункты для подтверждения") List<String> terms) {}

    @Operation(summary = "Условия использования камеры и голоса при регистрации и входе")
    @SecurityRequirements
    @PreAuthorize("permitAll()")
    @GetMapping("/api/v2/app/features/media/terms")
    public MediaTermsResponseDTO mediaTerms() {
        return new MediaTermsResponseDTO(MediaPermissions.VERSION, MediaPermissions.TERMS);
    }
}
