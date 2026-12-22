package ru.hothat.highlight;

import lombok.RequiredArgsConstructor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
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
    @Schema(description="Участие в автоматической записи клипа")
    public record Session(@Schema(description="Согласие на включение камеры и микрофона") Boolean consent,@Schema(description="Клиент может записывать фрагменты") boolean capture){}
    @Schema(description="Завершение участия в записи")
    public record Finish(@Schema(description="Игрок покидает комнату") boolean leaving){}
    @Operation(summary="Создать или обновить участие в клипе")
    @PostMapping("/room/{roomId}/{game}/session")
    public Map<String,Object> session(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор игровой комнаты") @PathVariable String roomId,@Parameter(description="Номер игры в комнате") @PathVariable int game,@RequestBody Session body){return highlights.session(user,roomId,game,body.consent(),body.capture());}
    @Operation(summary="Отметить интересный момент")
    @PostMapping("/{id}/mark")
    public ResponseEntity<Void> mark(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){highlights.mark(user,id);return ResponseEntity.noContent().build();}
    @Operation(summary="Завершить участие в клипе")
    @PostMapping("/{id}/finish")
    public ResponseEntity<Void> finish(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id,@RequestBody Finish body){highlights.finish(user,id,body.leaving());return ResponseEntity.noContent().build();}
    @Operation(summary="Принять короткий фрагмент")
    @PostMapping(value="/{id}/segments",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> segment(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id,@Parameter(description="UUID фрагмента") @RequestParam String sid,@Parameter(description="Начало фрагмента, Unix timestamp мс") @RequestParam long start,@Parameter(description="Длительность фрагмента, мс") @RequestParam int duration,@Parameter(description="Оценка событий и реакции") @RequestParam double score,@Parameter(description="Самостоятельно воспроизводимый WebM или MP4") @RequestParam MultipartFile file,@RequestParam(defaultValue="false") boolean branded,@RequestParam(defaultValue="0") double hookScore,@RequestParam(defaultValue="") String focusTrack,@RequestParam(defaultValue="0") int peakMs,@RequestParam(defaultValue="") String story) throws Exception {
        if(file.getSize()>4_000_000)throw ApiException.of("HIGHLIGHT_INVALID_SEGMENT",400);
        highlights.segment(user,id,sid,start,duration,score,file.getBytes(),branded,hookScore,focusTrack,peakMs,story);return ResponseEntity.noContent().build();
    }
    @Operation(summary="Получить клип и статус")
    @GetMapping("/{id}") public Map<String,Object> info(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){return highlights.info(user,id);}
    @Operation(summary="Временный предпросмотр клипа на награждении")
    @GetMapping("/{id}/screening")
    public java.util.concurrent.CompletableFuture<ResponseEntity<byte[]>> preview(
            @AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id){
        return highlights.preview(user,id).thenApply(bytes->ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("video/mp4")).body(bytes));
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
    @Operation(summary="Скачать вертикальный MP4")
    @GetMapping("/{id}/portrait") public ResponseEntity<byte[]> portrait(@AuthenticationPrincipal HotHatUser user,@Parameter(description="Идентификатор клипа") @PathVariable String id)throws Exception{
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType("video/mp4")).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=HOT-HAT-vertical.mp4").body(highlights.portrait(user,id));
    }
}
