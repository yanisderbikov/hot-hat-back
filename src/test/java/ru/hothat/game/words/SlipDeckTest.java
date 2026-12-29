package ru.hothat.game.words;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SlipDeckTest {
    @Test
    void eachDivisionHasRoomForTenFullListsAndRecentHistory() {
        for (String language : SlipDeck.LANGUAGES) {
            var deck = SlipDeck.forLanguage(language);
            Set<String> all = new HashSet<>();
            for (var slip : deck.cards()) {
                assertTrue(slip.text().split("\\s+").length <= 3, slip.text());
                assertTrue(slip.size() <= 3 && slip.size() >= 1);
                assertTrue(all.add(SlipDeck.key(slip.text())), slip.text());
            }
            assertTrue(all.size() >= 1500, language);
            Set<String> blocked = new HashSet<>();
            Set<String> recent = new HashSet<>(all.stream().limit(300).toList());
            for (int i = 0; i < 100; i++) {
                var batch = deck.draw(10, blocked, recent);
                assertEquals(10, batch.size());
                for (String slip : batch) {
                    assertFalse(recent.contains(SlipDeck.key(slip)));
                    assertTrue(blocked.add(SlipDeck.key(slip)), slip);
                }
            }
        }
    }

    @Test
    void mixesSizesAndOnlyRelaxesHistory() {
        var deck = SlipDeck.forLanguage("ru-RU");
        assertTrue(deck.cards().size() >= 5000);
        Set<Integer> lengths = new HashSet<>();
        deck.draw(10, Set.of(), Set.of()).forEach(s -> lengths.add(s.split(" ").length));
        assertEquals(Set.of(1, 2, 3), lengths);
        Set<String> excluded = new HashSet<>();
        deck.cards().forEach(card -> excluded.add(card.key()));
        String only = deck.cards().getFirst().key();
        excluded.remove(only);
        assertEquals(List.of(only), deck.draw(10, excluded, Set.of(only)).stream().map(SlipDeck::key).toList());
    }
}
