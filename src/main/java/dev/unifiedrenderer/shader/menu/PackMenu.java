package dev.unifiedrenderer.shader.menu;

import dev.unifiedrenderer.shader.ShaderMetadata;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.config.ShaderPackConfiguration;
import dev.unifiedrenderer.shader.config.ShaderPackConfiguration.EntryKind;
import dev.unifiedrenderer.shader.config.ShaderPackConfiguration.ScreenEntry;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog.Kind;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog.Option;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** A pack's options as its author arranged them, with the player's choice. Changes stay here until {@link #saved} is written. */
public final class PackMenu {
    private final ShaderOptionCatalog catalog;
    private final ShaderPackConfiguration layout;
    private final PackLanguage language;
    private final Set<String> sliders;
    /** All of the file, also what this pack does not know: another version of it may. */
    private final Map<String, String> chosen;
    private final Map<String, String> before;

    PackMenu(ShaderOptionCatalog catalog, ShaderPackConfiguration layout, PackLanguage language, Map<String, String> saved) {
        this.catalog = catalog;
        this.layout = layout;
        this.language = language;
        sliders = Set.copyOf(layout.sliders());
        chosen = new TreeMap<>(saved);
        before = Map.copyOf(effective());
    }

    public static PackMenu read(Path packPath, SavedShaderOptions saved, String language) throws IOException {
        try (var pack = ShaderPack.open(packPath)) {
            var catalog = ShaderOptionCatalog.read(pack);
            var switches = new HashSet<String>();
            for (var option : catalog.options().values()) if (isSwitch(option)) switches.add(option.name());
            var properties = ShaderMetadata.read(pack).textualProperties();
            return new PackMenu(catalog, ShaderPackConfiguration.parse(properties, properties, switches), PackLanguage.read(pack, language), saved.values());
        }
    }

    public static boolean isSwitch(Option option) { return option.kind() == Kind.BOOLEAN_DEFINE || option.kind() == Kind.BOOLEAN_CONST; }

    /** What a page shows, without gaps and without what this pack does not have. The first page is {@code ""}. */
    public List<ScreenEntry> page(String name) {
        var screen = layout.screens().get(name);
        if (screen == null) return name.isEmpty() ? remaining() : List.of();
        var entries = new ArrayList<ScreenEntry>();
        for (var entry : screen.entries()) switch (entry.kind()) {
            case SPACER -> {}
            case OPTION -> { if (catalog.options().containsKey(entry.value())) entries.add(entry); }
            case SCREEN_LINK -> { if (layout.screens().containsKey(entry.value())) entries.add(entry); }
            case PROFILE_SELECTOR -> { if (!layout.profiles().isEmpty()) entries.add(entry); }
            case REMAINING_OPTIONS -> entries.addAll(remaining());
        }
        return entries;
    }

    /** Options that no page names. */
    private List<ScreenEntry> remaining() {
        var named = new HashSet<String>();
        for (var screen : layout.screens().values()) for (var entry : screen.entries()) if (entry.kind() == EntryKind.OPTION) named.add(entry.value());
        return catalog.options().keySet().stream().filter(name -> !named.contains(name)).map(name -> new ScreenEntry(EntryKind.OPTION, name)).toList();
    }

    public Option option(String name) { return catalog.options().get(name); }
    public boolean slides(String name) { return sliders.contains(name) && option(name).allowedValues().size() > 1; }

    /** The value that counts: a saved one that this pack does not allow is as good as none. */
    public String value(String name) {
        var option = option(name);
        String value = chosen.get(name);
        return value != null && option.allowedValues().contains(value) ? value : option.defaultValue();
    }

    public void choose(String name, String value) {
        var option = option(name);
        if (option == null || !option.allowedValues().contains(value)) return;
        if (value.equals(option.defaultValue())) chosen.remove(name);
        else chosen.put(name, value);
    }

    public void reset() { catalog.options().keySet().forEach(chosen::remove); }

    public List<String> profiles() { return List.copyOf(layout.profiles().keySet()); }

    /** The profile whose values are all chosen, the one that says most if there are several. */
    public Optional<String> profile() {
        String found = null;
        int most = -1;
        for (var profile : layout.profiles().values()) {
            var values = known(profile);
            if (values.size() <= most || !values.entrySet().stream().allMatch(entry -> value(entry.getKey()).equals(entry.getValue()))) continue;
            found = profile.name();
            most = values.size();
        }
        return Optional.ofNullable(found);
    }

    public void chooseProfile(String name) { known(layout.profiles().get(name)).forEach(this::choose); }

    private Map<String, String> known(ShaderPackConfiguration.Profile profile) {
        var values = new TreeMap<String, String>();
        profile.optionValues().forEach((name, value) -> {
            var option = option(name);
            if (option != null && option.allowedValues().contains(value)) values.put(name, value);
        });
        return values;
    }

    private Map<String, String> effective() {
        var values = new TreeMap<String, String>();
        for (String name : catalog.options().keySet()) values.put(name, value(name));
        return values;
    }

    /** Whether the picture would differ from the one the menu was opened with. */
    public boolean changed() { return !effective().equals(before); }

    /** For the options file. Values this pack does not allow are left out, because they would keep it from loading. */
    public SavedShaderOptions saved() {
        var values = new TreeMap<>(chosen);
        values.entrySet().removeIf(entry -> option(entry.getKey()) != null && !option(entry.getKey()).allowedValues().contains(entry.getValue()));
        return SavedShaderOptions.properties(values);
    }

    public String label(String option) { return language.get("option." + option, option); }
    public String explanation(String option) { return language.get("option." + option + ".comment", option(option).description()); }
    public String valueLabel(String option, String value) {
        if (isSwitch(option(option))) return language.get("value." + option + '.' + value, value.equals("true") ? "ON" : "OFF");
        return language.get("prefix." + option, "") + language.get("value." + option + '.' + value, value) + language.get("suffix." + option, "");
    }
    public String pageLabel(String page) { return language.get("screen." + page, page); }
    public String pageExplanation(String page) { return language.get("screen." + page + ".comment", ""); }
    public String profileLabel(String profile) { return language.get("profile." + profile, profile); }
    public String profileExplanation() { return language.get("profile.comment", ""); }
}
