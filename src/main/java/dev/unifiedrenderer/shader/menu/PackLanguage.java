package dev.unifiedrenderer.shader.menu;

import dev.unifiedrenderer.shader.ShaderPack;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** The texts a pack brings for its options, in the game's language and in English where that lacks one. */
final class PackLanguage {
    private final Map<String, String> texts;

    PackLanguage(Map<String, String> texts) { this.texts = Map.copyOf(texts); }

    static PackLanguage read(ShaderPack pack, String language) throws IOException {
        var texts = new HashMap<String, String>();
        add(pack, "en_us", texts);
        if (!language.equalsIgnoreCase("en_us")) add(pack, language, texts);
        return new PackLanguage(texts);
    }

    private static void add(ShaderPack pack, String language, Map<String, String> texts) throws IOException {
        String wanted = "lang/" + language.toLowerCase(Locale.ROOT) + ".lang";
        // Packs write the country in capitals, the game does not.
        for (String name : pack.resourceNames()) if (name.toLowerCase(Locale.ROOT).equals(wanted)) {
            texts.putAll(parse(pack.readText(name)));
            return;
        }
    }

    static Map<String, String> parse(String source) {
        var texts = new HashMap<String, String>();
        for (String line : source.lines().toList()) {
            int split = line.indexOf('=');
            if (split <= 0 || line.stripLeading().startsWith("#")) continue;
            texts.put(line.substring(0, split).strip(), line.substring(split + 1).replace("\\n", "\n"));
        }
        return texts;
    }

    String get(String name, String otherwise) { return texts.getOrDefault(name, otherwise); }
}
