package ru.hothat.profile.spi;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** A change to any displayed term automatically requires fresh acceptance. */
public interface MediaPermissions {
    List<String> TERMS = List.of(
        "Клипы. В обычных играх автоматически записываем видео и звук для клипа. В тестах с ботами запись может включить владелец сервиса. Клип сохраняется в профилях участников, его можно скачать, показать в эфире и поделиться ссылкой.",
        "Нейроподмены. В комнате с диверсиями и в игре собираем до 12 секунд видео и 12 секунд речи с включённых камеры и микрофона. Для генерации передаём сервису три кадра и образец голоса.",
        "По сценарию другого игрока создаётся ролик с моим лицом и голосом. Он может временно заменить мою вебку для всех участников и попасть в клип. Ролик сохраняется у меня, у заказчика и у владельца сервиса.",
        "Если владелец включает полную запись игры, в неё входят аудио и видео, в том числе во время пауз и ожидания игроков."
    );
    String VERSION = UUID.nameUUIDFromBytes(String.join("\n", TERMS).getBytes(StandardCharsets.UTF_8)).toString();

    boolean acceptedMedia(String uid);
}
