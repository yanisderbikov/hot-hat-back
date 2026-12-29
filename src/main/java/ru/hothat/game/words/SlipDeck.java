package ru.hothat.game.words;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/** Неизменяемая колода на язык. Каждая выдача перемешивает только свои локальные корзины. */
public final class SlipDeck {
    static final Set<String> LANGUAGES = Set.of("ru", "en", "de", "es", "fr", "it", "kk", "ja", "zh");
    private static final Map<String, SlipDeck> DECKS = new ConcurrentHashMap<>();
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");

    record Slip(String text, String key, List<String> stems, int size, boolean composed) {}
    private final List<Slip> cards;

    public static SlipDeck forLanguage(String language) {
        String code = language == null ? "ru" : language.toLowerCase(Locale.ROOT).split("[-_]", 2)[0];
        return DECKS.computeIfAbsent(LANGUAGES.contains(code) ? code : "ru", SlipDeck::new);
    }

    public static String clean(String text) {
        String s = text == null ? "" : SPACES.matcher(text).replaceAll(" ").trim();
        return s.length() <= 80 ? s : s.substring(0, 80);
    }

    public static String key(String text) {
        if (text == null) return "";
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replace('ё', 'е');
        return SEPARATORS.matcher(s).replaceAll(" ").trim();
    }

    private SlipDeck(String language) {
        Map<String, Slip> unique = new LinkedHashMap<>();
        boolean compact = language.equals("zh") || language.equals("ja");
        try (var input = Objects.requireNonNull(SlipDeck.class.getResourceAsStream("/hat/" + language + ".txt"));
             var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] groups = line.split(";", -1);
                if (groups.length > 3) throw new IllegalArgumentException(line);
                expand(groups, new String[groups.length], 0, compact, unique);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        cards = List.copyOf(unique.values());
    }

    // В одной строке только грамматически совместимые группы. Пробелы внутри вариантов
    // тоже учитываются: «кот;в шляпе» занимает все три слова.
    private static void expand(String[] groups, String[] parts, int at, boolean compact, Map<String, Slip> unique) {
        if (at < groups.length) {
            for (String option : groups[at].split("\\|", -1)) {
                if (option.isBlank()) throw new IllegalArgumentException(Arrays.toString(groups));
                parts[at] = option.trim();
                expand(groups, parts, at + 1, compact, unique);
            }
            return;
        }
        String text = String.join(compact ? "" : " ", parts);
        String key = key(text);
        int size = compact ? parts.length : text.split(" ").length;
        if (size > 3 || key.isEmpty() || !clean(text).equals(text)) throw new IllegalArgumentException(text);
        if (!unique.containsKey(key)) {
            List<String> stems = compact ? List.of(parts[0], parts[parts.length - 1])
                    : Arrays.stream(key.split(" ")).filter(x -> x.length() >= 3).toList();
            unique.put(key, new Slip(text, key, stems, size, parts.length > 1));
        }
    }

    List<Slip> cards() { return cards; }

    /** excluded — нормализованные ключи. В недавнее возвращаемся лишь при исчерпании остальных. */
    public List<String> draw(int count, Set<String> excluded, Set<String> recent) {
        if (count <= 0) return List.of();
        List<List<Slip>> bins = new ArrayList<>();
        for (int i = 0; i < 6; i++) bins.add(new ArrayList<>());
        List<Slip> reserve = new ArrayList<>();
        for (Slip card : cards) {
            if (excluded.contains(card.key())) continue;
            if (recent.contains(card.key())) reserve.add(card);
            else bins.get((card.size() - 1) * 2 + (card.composed() ? 1 : 0)).add(card);
        }
        var random = ThreadLocalRandom.current();
        List<String> result = new ArrayList<>();
        Set<String> used = new HashSet<>();
        List<Integer> sizes = new ArrayList<>();
        if (count >= 3) sizes.addAll(List.of(0, 1, 2));
        while (sizes.size() < count) {
            int roll = random.nextInt(100);
            sizes.add(roll < 45 ? 0 : roll < 78 ? 1 : 2);
        }
        Collections.shuffle(sizes, random);
        for (int size : sizes) {
            int start = size * 2;
            int step = random.nextBoolean() ? 2 : 4;
            List<Slip> pool = reserve;
            for (int n = 0; n < 3; n++, start = (start + step) % 6) {
                int first = random.nextInt(100) < 55 ? 0 : 1;
                var choices = bins.get(start + first);
                if (choices.isEmpty()) choices = bins.get(start + 1 - first);
                if (!choices.isEmpty()) {
                    pool = choices;
                    break;
                }
            }
            if (pool.isEmpty()) break;
            // Стараемся не выдать подряд несколько вариантов про одного и того же пирата.
            int index = random.nextInt(pool.size());
            for (int i = 0; i < 12 && !Collections.disjoint(used, pool.get(index).stems()); i++) {
                index = random.nextInt(pool.size());
            }
            Collections.swap(pool, index, pool.size() - 1);
            Slip choice = pool.remove(pool.size() - 1);
            result.add(choice.text());
            used.addAll(choice.stems());
        }
        return result;
    }
}
