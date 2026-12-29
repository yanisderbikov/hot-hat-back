package ru.hothat.ai;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AiVoiceSkipCommandTest {
    @Test void acceptsNaturalNextWordCommands() {
        for(String speech:new String[]{
            "Давай следующую бумажку", "Следующую давай бумажку", "Давай след слово!", "след слово", "Следующее слово",
            "Давай следующее", "Давай другое", "Пропусти",
            "Перейдем к следующему слову"
        }) assertTrue(AiVoiceGameService.explicitSkipRequested(speech),speech);
    }
    @Test void doesNotSkipOnUnrelatedHints() {
        for(String speech:new String[]{
            "Не пропускай", "Не надо следующую бумажку", "Следуй за мной", "Думаю, это самолёт", "след за кораблём",
            "какой цвет у слова", "давай скорее думай"
        }) assertFalse(AiVoiceGameService.explicitSkipRequested(speech),speech);
    }
}
