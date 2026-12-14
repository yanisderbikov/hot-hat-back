package ru.hothat.game.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Optional;

/**
 * Вид диверсионного оружия — закрытый набор значений.
 *
 * <p>Ради этого перечисления и затевался единственный адрес диверсий вместо
 * тринадцати: раньше вид оружия был свободной строкой в теле запроса, и
 * список допустимых значений жил в трёх разошедшихся копиях — в
 * {@code ALLOWED_SABOTAGE} на сервере, в {@code BASE_ARSENAL} там же и в
 * своей копии во фронте ({@code app-core.js:356}). Из-за расхождения
 * {@code GameRules.arsenal()} падал с NPE на ключе, которого нет в базовом
 * наборе. Теперь неизвестное значение отвергает Jackson до входа в
 * контроллер, а сам набор выводится из {@link WeaponRegistry}.
 *
 * <p>{@link #code()} — строка, которую шлёт и рисует фронтенд; менять её
 * нельзя, переезд движка на сервер не должен ломать клиент.
 */
public enum WeaponType {

    MEME("meme"),
    TOMATO("tomato"),
    EGG("egg"),
    BANANA("banana"),
    CROCODILE("crocodile"),
    VOICE_BOGDAN("voice_bogdan"),
    VOICE_POTSYK("voice_potsyk"),
    VOICE_SHIRIK("voice_shirik"),
    VOICE_VINI("voice_vini"),
    VOICE_VITYA("voice_vitya"),
    VOICE_TORETTO("voice_toretto"),
    VOICE_DASHA("voice_dasha"),
    VOICE_GHOST("voice_ghost"),
    VOICE_APOZH("voice_apozh"),
    NEGATIVE("negative"),
    REPLACEMENT("replacement"),
    MASK_KIT_PENOT("mask_kit_penot"),
    MASK_KIT3_BEAR("mask_kit3_bear"),
    MASK_KIT3_DOG("mask_kit3_dog"),
    MASK_KIT3_RACCOON("mask_kit3_raccoon"),
    MASK_KIT3_CAT("mask_kit3_cat"),
    MASK_KIT_ZHIRIK("mask_kit_zhirik"),
    OBJECT("object"),
    POOP("poop"),
    MEGA_TEXT("mega_text"),
    FART("fart");

    private final String code;

    WeaponType(String code) {
        this.code = code;
    }

    @JsonValue
    public String code() {
        return code;
    }

    @JsonCreator
    public static WeaponType of(String value) {
        return find(value).orElseThrow(() -> new IllegalArgumentException("WEAPON_INVALID"));
    }

    public static Optional<WeaponType> find(String value) {
        String normalized = value == null ? "" : value.trim();
        for (WeaponType type : values()) {
            if (type.code.equals(normalized)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
