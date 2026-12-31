package dev.unifiedrenderer.settings;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings on disk, one {@code name=value} per line. What cannot be used counts as not there, so a damaged file never keeps
 * the game from starting. Entries this version does not know stay in the file for the version that does.
 */
public final class SettingsFile {
    /** {@code problems} are for the log; {@code damaged} says that saving would lose something of the old file. */
    public record Content(Map<Setting, String> values, Map<String, String> unknown, List<String> problems, boolean damaged) {}

    private static final long LARGEST = 1 << 20;

    private SettingsFile() {}

    public static Content read(Path file) {
        var problems = new ArrayList<String>();
        try {
            if (!Files.exists(file)) return new Content(Map.of(), Map.of(), List.of(), false);
            if (Files.size(file) > LARGEST) throw new IOException("the file is too large");
            return parse(Files.readString(file, StandardCharsets.UTF_8), problems);
        } catch (CharacterCodingException damaged) {
            problems.add("The settings file is not text");
        } catch (IOException failure) {
            problems.add("The settings file cannot be read: " + failure);
        }
        return new Content(Map.of(), Map.of(), problems, true);
    }

    static Content parse(String text, List<String> problems) {
        var names = new LinkedHashMap<String, Setting>();
        for (var setting : Setting.values()) names.put(setting.key, setting);
        var values = new EnumMap<Setting, String>(Setting.class);
        var unknown = new LinkedHashMap<String, String>();
        boolean damaged = false;
        for (String line : text.lines().toList()) {
            String entry = line.strip();
            if (entry.isEmpty() || entry.startsWith("#")) continue;
            int split = entry.indexOf('=');
            if (split <= 0 || entry.indexOf('\0') >= 0) {
                damaged = true;
                problems.add("Not a setting: " + (entry.length() > 60 ? entry.substring(0, 60) + "..." : entry).replace('\0', '?'));
                continue;
            }
            String name = entry.substring(0, split).strip(), value = entry.substring(split + 1).strip();
            var setting = names.get(name);
            if (setting == null) unknown.put(name, value);
            else if (setting.accepts(value)) values.put(setting, value);
            else {
                damaged = true;
                problems.add(name + " cannot be \"" + value + "\"; it stays " + setting.standard);
            }
        }
        return new Content(values, unknown, problems, damaged);
    }

    static String text(Map<Setting, String> values, Map<String, String> unknown) {
        var text = new StringBuilder("# Protium. Can be changed in the game under Options, Video Settings.\n");
        for (var setting : Setting.values()) {
            text.append("\n# ").append(setting.label).append(setting.explanation.isEmpty() ? "" : ". " + setting.explanation).append('\n');
            if (!setting.isSwitch() && !setting.values.isEmpty()) text.append("# One of ").append(String.join(", ", setting.values)).append('\n');
            if (setting.kind.type() == Kind.Type.NUMBER) text.append("# From ").append(setting.kind.text(setting.kind.least())).append(" to ").append(setting.kind.text(setting.kind.most())).append('\n');
            if (setting.kind == Kind.COLOR) text.append("# Transparency, red, green and blue as #AARRGGBB\n");
            text.append(setting.key).append('=').append(values.getOrDefault(setting, setting.standard)).append('\n');
        }
        if (!unknown.isEmpty()) {
            text.append("\n# Of another version\n");
            unknown.forEach((name, value) -> text.append(name).append('=').append(value).append('\n'));
        }
        return text.toString();
    }

    /** What an unusable file contained stays next to it with the ending {@code .old}. */
    public static void write(Path file, Content content) throws IOException {
        if (content.damaged() && Files.exists(file)) WholeFile.replace(file.resolveSibling(file.getFileName() + ".old"), Files.readAllBytes(file));
        WholeFile.replace(file, text(content.values(), content.unknown()).getBytes(StandardCharsets.UTF_8));
    }
}
