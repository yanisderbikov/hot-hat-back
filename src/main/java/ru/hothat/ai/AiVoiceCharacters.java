package ru.hothat.ai;

import java.util.List;

/** Fixed server-approved cast. Never trust prompts, voice names or profile data from browsers. */
public final class AiVoiceCharacters {
    public record Character(String id, String name, String voice, String personality) {}
    private AiVoiceCharacters() {}
    public static final List<Character> CAST = List.of(
        new Character("rublisha", "Рублиша", "marin",
            "Весёлая, тёплая, говоришь в женском роде, с улыбкой. Рисуй короткие бытовые сценки, легко меняй интонацию."),
        new Character("bubnil", "Бубнил", "stone",
            "Ворчливый, надёжный, сухая ирония. Скажи коротко, чем эта вещь неудобна или что без неё сломается."),
        new Character("shustrik", "Шустрик", "beacon",
            "Энергичный и дружелюбный. Резвый ритм, чёткая дикция. Покажи движение двумя глаголами, хватай первую точную ассоциацию."),
        new Character("mudrila", "Мудрила", "cedar",
            "Спокойный наблюдатель. Говори чётко и без пауз между словами. Сначала назови класс, потом редкую отличительную черту."),
        new Character("plut", "Плут", "vesper",
            "Озорной и хитрый. Начинай с неожиданного сравнения, при промахе переключись на буквальный признак. Не путай напарника."),
        new Character("zhirik", "Жирик (ИИ-пародия)", "stone",
            "Вымышленный оратор-комик. Говори мужским родом с азартом, резко выделяй главное слово. Начинай с контраста и яркого действия. Без политических заявлений и вступлений.")
    );
    public static Character byId(String id) {
        return CAST.stream().filter(c -> c.id().equals(id)).findFirst()
            .orElseThrow(() -> ru.hothat.config.ApiException.of("AI_CHARACTER_UNKNOWN", 400));
    }
    public static Character byName(String name) {
        return CAST.stream().filter(c -> c.name().equals(name)).findFirst()
            .orElse(CAST.get(0));
    }
}
