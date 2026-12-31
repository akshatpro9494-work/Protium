package dev.unifiedrenderer.settings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;

/** The settings of this process. Read before the game's own classes are, because some of them decide which mixins apply. */
public final class Settings {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    /** Null outside of the game, as in the core tests. */
    private static final Path FILE = file();
    private static final Map<Setting, String> values = new EnumMap<>(Setting.class);
    /** What the running game started with. */
    private static final Map<Setting, String> started;
    private static final Map<String, String> unknown;
    private static boolean damaged;
    /** The same for calculating, without a lock: features ask in every frame. */
    private static final double[] numbers = new double[Setting.values().length];
    private static volatile int changes;

    static {
        var content = FILE == null ? new SettingsFile.Content(Map.of(), Map.of(), java.util.List.of(), false) : SettingsFile.read(FILE);
        content.problems().forEach(problem -> LOGGER.warn("Settings: {}", problem));
        values.putAll(content.values());
        started = new EnumMap<>(values);
        unknown = content.unknown();
        damaged = content.damaged();
        for (var setting : Setting.values()) numbers[setting.ordinal()] = setting.kind.number(get(setting));
    }

    private Settings() {}

    private static Path file() {
        try { return Places.config(".properties"); }
        catch (RuntimeException noGame) { return null; }
    }

    static synchronized String get(Setting setting) { return values.getOrDefault(setting, setting.standard); }

    /** Counts at once for what is {@link Setting#live()}; call {@link #save} to keep it. */
    public static synchronized void set(Setting setting, String value) {
        if (!setting.accepts(value) || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) throw new IllegalArgumentException(setting.key + " cannot be " + value);
        values.put(setting, value);
        numbers[setting.ordinal()] = setting.kind.number(value);
        changes++;
    }

    static double number(Setting setting) { return numbers[setting.ordinal()]; }

    /** Another number after every change, for those who keep something made from the settings. */
    public static int changes() { return changes; }

    /** Whether something was changed that only the next start brings. */
    public static synchronized boolean restartNeeded() {
        for (var setting : Setting.values())
            if (!setting.live() && !setting.overridden() && !get(setting).equals(started.getOrDefault(setting, setting.standard))) return true;
        return false;
    }

    /** @return whether the file was written; the settings count in the running game in any case */
    public static synchronized boolean save() {
        try {
            SettingsFile.write(FILE, new SettingsFile.Content(values, unknown, java.util.List.of(), damaged));
            damaged = false;
            return true;
        } catch (IOException failure) {
            LOGGER.error("The settings could not be saved to {}", FILE, failure);
            return false;
        }
    }
}
