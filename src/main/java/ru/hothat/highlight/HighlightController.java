package ru.hothat.highlight;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import ru.hothat.config.HotHatUser;
import ru.hothat.config.ApiException;
import java.util.*;

@RestController
@RequestMapping("/api/v2/highlights")
@RequiredArgsConstructor
@Tag(name="Клипы игр", description="Автоматические клипы, отметки моментов и личная библиотека")
@SecurityRequirement(name="Bearer")
public class HighlightController {
    private final GameHighlights highlights;

    @Schema(description="Число просмотров клипа")
    public record ClipViewCount(@Schema(description="Просмотры") long views) {}

    @Operation(summary="Засчитать просмотр клипа")
    @PostMapping("/{id}/view")
    public ClipViewCount recordClipView(@AuthenticationPrincipal HotHatUser user,
            @Parameter(description="Идентификатор клипа") @PathVariable String id) {
        return new ClipViewCount(highlights.recordView(user,id));
    }

    @io.swagger.v3.oas.annotations.Hidden
    @SecurityRequirements
    @PostMapping("/share/{token}/view")
    public ResponseEntity<Void> sharedView(@PathVariable String token,@RequestParam UUID visitor) {
        highlights.sharedView(token,visitor);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary="Аватар администратора игры")
    @ApiResponse(responseCode="200",description="Изображение профиля",
            content=@Content(mediaType="application/octet-stream",schema=@Schema(type="string",format="binary")))
    @GetMapping("/host-avatar/{key}")
    public ResponseEntity<byte[]> hostAvatar(@Parameter(description="Ключ аватара") @PathVariable String key) {
        var avatar=highlights.hostAvatar(key);
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(java.time.Duration.ofDays(1)).cachePrivate())
                .contentType(MediaType.parseMediaType(avatar.type())).body(avatar.data());
    }

    @Schema(description="Итог одного участника завершённой игры")
    public record MatchSeatView(
        @Schema(description="Комната") String room_id,
        @Schema(description="Номер партии") int game_number,
        @Schema(description="Игрок") String uid,
        @Schema(description="Момент сохранения результата") java.time.Instant finished_at,
        @Schema(description="Название комнаты") String room_name,
        @Schema(description="Команда в партии") String team_id,
        @Schema(description="Название пары") String team_name,
        @Schema(description="Постоянный состав") String fixed_team,
        @Schema(description="Имя в игре") String nickname,
        @Schema(description="Участник — бот") boolean bot,
        @Schema(description="Командные очки") int score,
        @Schema(description="Место") int place,
        @Schema(description="Угадано игроком") int guessed,
        @Schema(description="Угадано по его подсказкам") int explained,
        @Schema(description="Ходы") int turns,
        @Schema(description="Отклонено по апелляциям") int rejected,
        @Schema(description="Режим игры") String mode,
        @Schema(description="Рейтинговая игра") boolean ranked,
        @Schema(description="Собственный результат") boolean me,
        @Schema(description="Показанные сценарии") String scenes,
        @Schema(description="Доступные участнику ролики") String my_scenes){}
    @Operation(summary="Завершённые партии игрока и результаты пар")
    @ApiResponse(responseCode="200",description="Партии и результаты участников",
      content=@Content(mediaType="application/json",array=@io.swagger.v3.oas.annotations.media.ArraySchema(schema=@Schema(implementation=MatchSeatView.class))))
    @GetMapping("/games")
    public List<Map<String,Object>> games(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Число уже выведенных партий") @RequestParam(defaultValue="0") int offset){
        return highlights.games(user,offset);
    }
    @io.swagger.v3.oas.annotations.Hidden
    @GetMapping("/partner-games")
    public List<Map<String,Object>> partnerGames(@AuthenticationPrincipal HotHatUser user,
            @RequestParam String partner,@RequestParam(defaultValue="0") int offset){
        return highlights.games(user,offset,partner);
    }
    @Schema(description="Участие в автоматической записи клипа")
    public record Session(@Schema(description="Согласие на включение камеры и микрофона") Boolean consent,@Schema(description="Клиент может записывать фрагменты") boolean capture,
                          @Schema(description="Только доступ к общему клипу") boolean viewerOnly){}
    private static boolean mobile(HttpServletRequest request) {
        return HighlightDevice.mobile(request.getHeader("User-Agent"), request.getHeader("Sec-CH-UA-Mobile"));
    }
    @Schema(description="Завершение участия в записи")
    public record Finish(@Schema(description="Игрок покидает комнату") boolean leaving,
                         @Schema(description="Финальный кадр награждения, JPEG 1920×1080 в Base64") String awards,
                         @Schema(description="Участники, чьи камеры вошли в кадр") List<String> awardUids) {
        public Finish(boolean leaving){this(leaving,null,null);}
    }
    @Operation(summary="Создать или обновить участие в клипе")
    @PostMapping("/room/{roomId}/{game}/session")
    public Map<String,Object> session(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор игровой комнаты") @PathVariable String roomId,@Parameter(description="Номер игры в комнате") @PathVariable int game,@RequestBody Session body, HttpServletRequest request){
        return highlights.session(user,roomId,game,body.consent(),body.capture(),body.viewerOnly() || (mobile(request) && !Boolean.TRUE.equals(body.consent())));
    }
    @Operation(summary="Отметить интересный момент")
    @PostMapping("/{id}/mark")
    public ResponseEntity<Void> mark(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){highlights.mark(user,id);return ResponseEntity.noContent().build();}
    @Operation(summary="Завершить участие в клипе")
    @PostMapping("/{id}/finish")
    public ResponseEntity<Void> finish(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id,@RequestBody Finish body, HttpServletRequest request){
        // An older installed app may still send finish on page exit.
        if(!mobile(request) || !body.leaving()){
            if(body.awards()==null || body.leaving())highlights.finish(user,id,body.leaving());
            else highlights.finish(user,id,false,body.awards(),body.awardUids());
        }
        return ResponseEntity.noContent().build();
    }
    @Operation(summary="Принять короткий фрагмент")
    @PostMapping(value="/{id}/segments",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> segment(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id,@Parameter(description="UUID фрагмента") @RequestParam String sid,@Parameter(description="Начало фрагмента, Unix timestamp мс") @RequestParam long start,@Parameter(description="Длительность фрагмента, мс") @RequestParam int duration,@Parameter(description="Оценка событий и реакции") @RequestParam double score,@Parameter(description="Самостоятельно воспроизводимый WebM или MP4") @RequestParam MultipartFile file,@RequestParam(defaultValue="false") boolean branded,@RequestParam(defaultValue="0") double hookScore,@RequestParam(defaultValue="") String focusTrack,@RequestParam(defaultValue="0") int peakMs,@RequestParam(defaultValue="") String story, HttpServletRequest request) throws Exception {
        if(file.getSize()>8_000_000)throw ApiException.of("HIGHLIGHT_INVALID_SEGMENT",400);
        highlights.segment(user,id,sid,start,duration,score,file.getBytes(),branded,hookScore,focusTrack,peakMs,story);return ResponseEntity.noContent().build();
    }
    @Operation(summary="Получить клип и статус")
    @GetMapping("/{id}") public Map<String,Object> info(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){return highlights.info(user,id);}
    @Operation(summary="Временный предпросмотр клипа на награждении")
    @GetMapping("/{id}/screening")
    public ResponseEntity<byte[]> preview(
            @AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("video/mp4")).body(highlights.preview(user,id));
    }
    @Operation(summary="Моя библиотека клипов")
    @GetMapping("/mine") public List<Map<String,Object>> mine(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Смещение страницы в архиве") @RequestParam(defaultValue="0") int offset){return highlights.library(user,false,offset);}
    @Operation(summary="Архив владельца")
    @GetMapping("/archive") public List<Map<String,Object>> archive(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Смещение страницы в архиве") @RequestParam(defaultValue="0") int offset){return highlights.library(user,true,offset);}
    @Operation(summary="Сохранить клип в профиль")
    @PutMapping("/{id}/save") public Map<String,Object> save(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){return highlights.save(user,id);}
    @Operation(summary="Создать публичную ссылку")
    @PostMapping("/{id}/share") public Map<String,Object> share(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){return highlights.share(user,id);}
    @Operation(summary="Посмотреть клип по публичной ссылке")
    @SecurityRequirements
    @GetMapping("/share/{token}") public ResponseEntity<Map<String,Object>> shared(@Parameter(description="Непредсказуемый токен публичной ссылки") @PathVariable String token){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(highlights.publicClip(token));}
    @io.swagger.v3.oas.annotations.Hidden
    @GetMapping(value="/share/{token}/card",produces="text/html;charset=UTF-8")
    public ResponseEntity<String> card(@PathVariable String token) {
        var data=highlights.publicClip(token);
        String title="Шляпа · Игра №"+data.get("game_number")+" — лучшие моменты";
        String dest="/highlight-view.html?token="+token;
        String image=String.valueOf(data.get("cover"));
        if(image.isBlank())image="https://hot-hat.up.railway.app/assets/camp-bg.jpg";
        String html="""
            <!doctype html><html lang="ru"><head><meta charset="UTF-8">
            <title>%1$s</title><meta name="viewport" content="width=device-width, initial-scale=1">
            <meta property="og:title" content="%1$s"><meta property="og:site_name" content="HOT-HAT">
            <meta property="og:type" content="video.other"><meta name="twitter:card" content="summary_large_image">
            <meta property="og:description" content="Смотрите, как мы играли в Шляпу! Весь азарт партии за %2$s секунд.">
            <meta property="og:image" content="%3$s"><meta property="og:image:alt" content="Обложка клипа HOT-HAT">
            <meta name="robots" content="noindex,nofollow"><meta name="referrer" content="no-referrer">
            <style>body{background:#15182b;color:white;text-align:center;padding:9vh;font:700 18px system-ui}a{color:#ffcd37}</style>
            </head><body><h1>%1$s</h1><a href="%4$s">Смотреть клип</a>
            <script>location.replace('%4$s')</script></body></html>
            """.formatted(title,data.get("duration"),org.springframework.web.util.HtmlUtils.htmlEscape(image),dest);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(html);
    }

    @io.swagger.v3.oas.annotations.Hidden
    @GetMapping(value="/share/{token}/file",produces="video/mp4")
    public void publicFile(@PathVariable String token,jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        var stream=highlights.sharedMovie(token);
        response.setContentType("video/mp4");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=HOT-HAT.mp4");
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
        stream.writeTo(response.getOutputStream());
    }

    @Operation(summary="Скачать готовый клип без перехода со страницы церемонии")
    @GetMapping(value="/{id}/download",produces="video/mp4")
    @ApiResponse(responseCode="200",description="Оригинал клипа в формате MP4",
            content=@Content(mediaType="video/mp4",schema=@Schema(type="string",format="binary")))
    public void downloadGameHighlight(
            @AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        var stream=highlights.original(user,id);
        response.setContentType("video/mp4");
        response.setHeader(HttpHeaders.CACHE_CONTROL,"private, no-store");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"HOT-HAT.mp4\"");
        // Stay inside the authenticated dispatch until the last byte.
        stream.writeTo(response.getOutputStream());
        response.flushBuffer();
    }
    @Operation(summary="Скачать вертикальный MP4")
    @GetMapping("/{id}/portrait") public ResponseEntity<byte[]> portrait(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id)throws Exception{
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("video/mp4")).header(HttpHeaders.CONTENT_DISPOSITION,highlights.portraitTitle(user,id)).body(highlights.portrait(user,id));
    }
}
