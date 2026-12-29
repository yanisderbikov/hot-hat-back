package ru.hothat.game.usecase;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.store.MatchRoomRepo;
import ru.hothat.game.store.RoomWordDraws;
import ru.hothat.model.room.Room;

import java.util.List;

@Service
@RequiredArgsConstructor
public class GenerateWordsUseCase {
    private final MatchRoomRepo rooms;
    private final RoomWordDraws draws;

    @Schema(description = "Подбор новых бумажек до начала игры")
    public record DrawRequest(
            @Schema(description = "Свои сохранённые слова и текущий черновик, суммарно до ста строк")
            @NotNull @Size(max = 100) List<@NotNull @Size(max = 80) String> current,
            @Schema(description = "Последние варианты с этого устройства, до трёхсот строк")
            @Size(max = 300) List<@NotNull @Size(max = 80) String> recent) {}

    @Schema(description = "Новые варианты для редактора игрока")
    public record Suggestions(
            @Schema(description = "До десяти бумажек по одному, два или три слова")
            List<String> words) {}

    @PreAuthorize("@gameAuthz.isMember(#roomId)")
    @Transactional
    public Suggestions run(HotHatUser user, String roomId, DrawRequest request) {
        // Одна и та же блокировка для выдачи, сдачи слов и старта на любом экземпляре сервиса.
        Room room = rooms.lock(roomId).orElseThrow(() -> ApiException.of("ROOM_NOT_FOUND", 404));
        if (!"setup".equals(room.getPhase()) || Boolean.TRUE.equals(room.getRanked())) {
            throw ApiException.of("WORDS_LOCKED", 409);
        }
        return new Suggestions(draws.suggest(room, user.uid(), request.current(), request.recent()));
    }
}
