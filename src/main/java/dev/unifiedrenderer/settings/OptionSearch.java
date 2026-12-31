package dev.unifiedrenderer.settings;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/** Finds options by their name, their explanation, their place and other common words for them. */
public final class OptionSearch {
    /** What an option is found by. */
    public record Words(String label, String others, String explanation) {}

    private OptionSearch() {}

    /** Those that contain every word of the question, best first; equally good ones stay in their order. */
    public static <T> List<T> find(String question, List<T> options, Function<T, Words> words) {
        var asked = question.toLowerCase(Locale.ROOT).strip().split("[\\s,.]+");
        record Found<T>(T option, int distance) {}
        var found = new ArrayList<Found<T>>();
        for (var option : options) {
            int distance = distance(asked, words.apply(option));
            if (distance >= 0) found.add(new Found<>(option, distance));
        }
        found.sort(Comparator.comparingInt(Found::distance));
        return found.stream().map(Found::option).toList();
    }

    /** 0 is the best, -1 is not found. */
    private static int distance(String[] asked, Words words) {
        String label = words.label.toLowerCase(Locale.ROOT), others = words.others.toLowerCase(Locale.ROOT), explanation = words.explanation.toLowerCase(Locale.ROOT);
        int sum = 0;
        for (String word : asked) {
            if (word.isEmpty()) continue;
            int step = startsWord(label, word) ? 0 : startsWord(others, word) ? 1 : label.contains(word) ? 2 : startsWord(explanation, word) ? 4 : -1;
            if (step < 0) return -1;
            sum += step;
        }
        return sum;
    }

    private static boolean startsWord(String text, String word) {
        for (int at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + 1))
            if (at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1))) return true;
        return false;
    }
}
