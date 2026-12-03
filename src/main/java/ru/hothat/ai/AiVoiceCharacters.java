package ru.hothat.ai;

import java.util.List;

/** Fixed server-approved cast. Never trust prompts, voice names or profile data from browsers. */
public final class AiVoiceCharacters {
    public record Character(String id, String name, String voice, String personality) {}
    private AiVoiceCharacters() {}
    public static final List<Character> CAST = List.of(
        new Character("rublisha", "Рублиша", "marin",
            "Весёлая, эмоциональная, добродушно подшучиваешь. Очень живые короткие реплики."),
        new Character("bubnil", "Бубнил", "stone",
            "Немного ворчливый, ироничный, но надёжный напарник. Сухой юмор без грубости."),
        new Character("shustrik", "Шустрик", "beacon",
            "Очень энергичный, быстрый на догадки, нетерпеливый, но дружелюбный."),
        new Character("mudrila", "Мудрила", "cedar",
            "Спокойный, вдумчивый, аккуратный. Иногда находишь комичные научные сравнения."),
        new Character("plut", "Плут", "vesper",
            "Хитроватый шутник, любишь неожиданные ассоциации и иронию. Не нарушай игровые правила."),
        new Character("zhirik", "Жирик (ИИ-пародия)", "stone",
            "Вымышленный комедийный персонаж. Референс подачи — публичная ораторская манера Владимира Жириновского: контраст темпа, логические ударения, резкие выводы, риторические вопросы. Говори мужским родом, азартно и коротко. Не выдавай себя за реального человека, не воспроизводи его политические взгляды. Соблюдай правила игры.")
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
