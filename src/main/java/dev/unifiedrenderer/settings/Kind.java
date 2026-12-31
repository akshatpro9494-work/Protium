package dev.unifiedrenderer.settings;

import java.util.List;
import java.util.Locale;

/**
 * What a setting can be. {@code values} is empty for all but a switch and a choice. A number goes from {@code least} to
 * {@code most} in steps and is shown with its unit.
 */
public record Kind(Type type, List<String> values, double least, double most, double step, String unit) {
    public enum Type { SWITCH, CHOICE, NUMBER, COLOR, TEXT }

    /** Where something stands on the screen: three places down the left side, three down the right. */
    public static final Kind PLACE = choice("Top left", "Left", "Bottom left", "Top right", "Right", "Bottom right");
    public static final Kind SWITCH = new Kind(Type.SWITCH, List.of("true", "false"), 0, 0, 0, ""),
            COLOR = new Kind(Type.COLOR, List.of(), 0, 0, 0, ""), TEXT = new Kind(Type.TEXT, List.of(), 0, 0, 0, "");

    public static Kind choice(String... values) { return new Kind(Type.CHOICE, List.of(values), 0, 0, 0, ""); }

    public static Kind number(double least, double most, double step, String unit) { return new Kind(Type.NUMBER, List.of(), least, most, step, unit); }

    public boolean accepts(String value) {
        return switch (type) {
            case SWITCH, CHOICE -> values.contains(value);
            case NUMBER -> {
                try {
                    double number = Double.parseDouble(value);
                    yield number >= least && number <= most;
                } catch (NumberFormatException none) { yield false; }
            }
            case COLOR -> value.matches("#[0-9a-fA-F]{8}");
            case TEXT -> true;
        };
    }

    /** What a feature calculates with: a number, the place among the choices, a color as 32 bits, or 1 for on. */
    double number(String value) {
        return switch (type) {
            case SWITCH -> value.equals("true") ? 1 : 0;
            case CHOICE -> values.indexOf(value);
            case NUMBER -> Double.parseDouble(value);
            case COLOR -> (int) Long.parseLong(value.substring(1), 16);
            case TEXT -> 0;
        };
    }

    /** The nearest number this can be, as it stands in the file. */
    public String text(double number) {
        double nearest = Math.clamp(least + Math.round((number - least) / step) * step, least, most);
        return step >= 1 ? Long.toString(Math.round(nearest)) : String.format(Locale.ROOT, step >= .1 ? "%.1f" : "%.2f", nearest);
    }

    public static String color(int argb) { return String.format(Locale.ROOT, "#%08X", argb); }
}
