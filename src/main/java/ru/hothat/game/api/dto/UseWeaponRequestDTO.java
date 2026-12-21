package ru.hothat.game.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import ru.hothat.game.domain.WeaponType;

/**
 * Применить оружие.
 *
 * <p>Один адрес на все тринадцать видов вместо тринадцати адресов — решение
 * заказчика (вопрос 2 плана). Вид оружия — перечисление, поэтому неизвестное
 * значение отвергает Jackson до входа в контроллер, и {@code switch} по строке
 * не появляется нигде.
 *
 * <p>Три поля нужны не всякому оружию: {@code memeId} — только мему,
 * {@code clipId} — только Подмене, координаты — только накладкам. Проверяет
 * это обработчик своего вида; контроллер не ветвится.
 */
@Schema(description = "Запрос на применение оружия")
public record UseWeaponRequestDTO(

        @Schema(description = "Вид оружия", example = "tomato",
                allowableValues = {"meme", "tomato", "egg", "banana", "crocodile", "voice_bogdan", "voice_potsyk", "voice_shirik", "voice_vini", "voice_vitya", "voice_toretto", "voice_dasha", "voice_ghost",
                        "voice_apozh", "negative", "replacement",
                        "mask_kit3_bear", "mask_kit3_dog", "mask_kit3_raccoon", "mask_kit3_cat", "mask_kit_zhirik", "object", "poop",
                        "mega_text", "fart"})
        @NotNull(message = "Не выбрано оружие.")
        WeaponType type,

        @Schema(description = "Какой мем показать; только для оружия meme", example = "meme-7b1c2d3e4f5a",
                nullable = true)
        String memeId,

        @Schema(description = "Какой клип показать; только для Подмены", example = "repl_9f8e7d6c5b4a39281706",
                nullable = true)
        String clipId,

        @Schema(description = "Доля ширины сцены для накладки, 0.02..0.98", example = "0.42", nullable = true)
        @DecimalMin(value = "0.0", message = "Точка вне сцены.")
        @DecimalMax(value = "1.0", message = "Точка вне сцены.")
        Double x,

        @Schema(description = "Доля высоты сцены для накладки, 0.02..0.98", example = "0.61", nullable = true)
        @DecimalMin(value = "0.0", message = "Точка вне сцены.")
        @DecimalMax(value = "1.0", message = "Точка вне сцены.")
        Double y,

        @Schema(description = "Client nonce for an optimistic fart shot; server scopes the event ID to the authenticated attacker", nullable = true)
        @Pattern(regexp = "^[0-9a-f]{32}$", message = "Некорректный идентификатор выстрела.")
        String fartNonce) {
    public UseWeaponRequestDTO(WeaponType type, String memeId, String clipId, Double x, Double y) {
        this(type, memeId, clipId, x, y, null);
    }
}

