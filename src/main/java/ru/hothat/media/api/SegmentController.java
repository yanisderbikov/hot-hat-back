package ru.hothat.media.api;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import ru.hothat.config.HotHatUser;
import ru.hothat.media.usecase.SegmentLibrary;
import ru.hothat.media.usecase.PrepareYoutubeMemeClipUseCase;
import ru.hothat.media.usecase.RecentSegmentSearches;
import ru.hothat.media.usecase.RecentSegmentSearches.RecentMemeVideo;
import io.swagger.v3.oas.annotations.media.Schema;
import ru.hothat.media.usecase.SegmentShotHistory;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@Validated
@SecurityRequirement(name="Bearer")
@RequestMapping("/api/v2/media/segments")
public class SegmentController {
    private final SegmentLibrary library;
    private final SegmentShotHistory history;
    private final RecentSegmentSearches searches;

    @Schema(description="Личная история поиска интернет-мемов")
    public record SegmentSearchList(
            @Schema(description="До двенадцати запросов, начиная с последнего") List<String> terms,
            @Schema(description="Недавние видео с последней выбранной позицией") List<RecentMemeVideo> videos) {}

    @Schema(description="Запись или очистка истории поиска интернет-мемов")
    public record SegmentSearchTerm(
            @Schema(description="Поисковый запрос. Пустая строка очищает историю.")
            @NotNull @Size(max=100) String term,
            @Schema(description="Видео из выдачи или выбранный фрагмент")
            @Size(max=3) List<@NotNull @Valid RecentMemeVideo> videos) {}

    @Operation(operationId="recentSegmentSearches", summary="Мои последние запросы интернет-мемов")
    @GetMapping("/recent-searches")
    public SegmentSearchList recent(@AuthenticationPrincipal HotHatUser user) {
        // Opening Internet can precede a direct pasted link or a recent thumbnail.
        PrepareYoutubeMemeClipUseCase.warmSourceForSearch();
        return new SegmentSearchList(searches.list(user.uid()),searches.videos(user.uid()));
    }

    @Operation(operationId="rememberSegmentSearch", summary="Запомнить запрос или очистить мою историю")
    @PostMapping("/recent-searches")
    public SegmentSearchList remember(@AuthenticationPrincipal HotHatUser user, @Valid @RequestBody SegmentSearchTerm query) {
        return new SegmentSearchList(searches.remember(user.uid(),query.term(),query.videos()),
                searches.videos(user.uid()));
    }

    @Operation(operationId="segmentShotHistory",summary="История отправленных интернет-мемов")
    @GetMapping("/history")
    public SegmentShotHistory.Page history(@AuthenticationPrincipal HotHatUser user,
            @Parameter(description="Показать только других игроков, доступно владельцу сайта")
            @RequestParam(defaultValue="false") boolean others,
            @Parameter(description="Поиск по нику, заголовку или идентификатору видео")
            @RequestParam(defaultValue="") @Size(max=100) String q,
            @Parameter(description="Показать выстрелы до этого идентификатора, 0 для первой страницы")
            @RequestParam(defaultValue="0") @Min(0) long before) {
        return history.list(user,others,q,before);
    }
    public record Save(@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{11}") String videoId,
                       @Min(0) @Max(7200000) int startMs, @Min(400) @Max(10000) int durationMs,
                       @NotBlank @Size(max=72) String title) {}
    public record Pick(@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{1,180}") String id,
                       @NotNull @Size(max=120) String title, @NotNull Boolean enabled) {}

    @io.swagger.v3.oas.annotations.Hidden
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('USER')")
    @DeleteMapping("/{id}")
    public Map<String,Boolean> withdraw(@AuthenticationPrincipal HotHatUser user,
            @PathVariable @Pattern(regexp="[A-Za-z0-9_-]{1,180}") String id) {
        library.withdraw(user,id);
        return Map.of("removed",true);
    }

    @io.swagger.v3.oas.annotations.Hidden
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('USER')")
    @GetMapping("/play/{id}")
    public Map<String,Object> play(@AuthenticationPrincipal HotHatUser user,
            @PathVariable @Pattern(regexp="[A-Za-z0-9_-]{1,180}") String id) {
        var item=library.playable(id).orElseThrow(()->ru.hothat.config.ApiException.of("MEME_NOT_FOUND",404));
        return Map.of("id",id,"url",item.videoUrl(),"durationMs",item.durationMs());
    }

    @GetMapping
    public List<SegmentLibrary.Card> list(@AuthenticationPrincipal HotHatUser user,
            @RequestParam(defaultValue="false") boolean mine, @RequestParam(defaultValue="") @Size(max=100) String q,
            @RequestParam(defaultValue="all") @Size(max=16) String division,
            @RequestParam(defaultValue="0") @Min(0) int offset) {
        // The game requests favourites when loading sabotage mode. Wake the
        // private player now, outside the first hover. Throttled, no user data.
        if (mine && offset == 0 && q.isBlank()) PrepareYoutubeMemeClipUseCase.warmSourceForSearch();
        return library.list(user.uid(),mine,q,offset,division);
    }

    @PostMapping
    public Map<String,String> save(@AuthenticationPrincipal HotHatUser user, @Valid @RequestBody Save request) {
        return Map.of("id",library.save(user.uid(),request.videoId(),request.startMs(),request.durationMs(),request.title()));
    }

    @PostMapping("/pick")
    public Map<String,Boolean> pick(@AuthenticationPrincipal HotHatUser user,@Valid @RequestBody Pick request) {
        if (request.id().startsWith("meme-cut-") && request.title().length()>72)
            throw ru.hothat.config.ApiException.of("INVALID_SEGMENT",400);
        library.pick(user.uid(),request.id(),request.title(),request.enabled());
        return Map.of("picked",request.enabled());
    }
}
