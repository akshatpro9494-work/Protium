package dev.unifiedrenderer.shader.config;

import java.util.*;
import java.util.regex.Pattern;

/** Render settings use effective properties; menu/profile/feature declarations use original properties, as in Iris. */
public final class ShaderPackConfiguration {
    public record Profile(String name, Map<String, String> optionValues, Set<String> disabledPrograms) {
        public Profile {
            optionValues = Collections.unmodifiableMap(new LinkedHashMap<>(optionValues));
            disabledPrograms = Collections.unmodifiableSet(new LinkedHashSet<>(disabledPrograms));
        }
    }
    public enum EntryKind { OPTION, SCREEN_LINK, PROFILE_SELECTOR, SPACER, REMAINING_OPTIONS }
    public record ScreenEntry(EntryKind kind, String value) { }
    /** Empty screen name identifies the main menu; absent columns retain the renderer's automatic layout. */
    public record Screen(String name, List<ScreenEntry> entries, OptionalInt columns) {
        public Screen { entries = List.copyOf(entries); }
    }
    public record FeatureSelection(Set<String> enabled, Set<String> missingRequired, Set<String> unavailableOptional,
                                   Set<String> enabledOptional) {
        public FeatureSelection {
            enabled = Set.copyOf(enabled); missingRequired = Set.copyOf(missingRequired);
            unavailableOptional = Set.copyOf(unavailableOptional);
            enabledOptional = Set.copyOf(enabledOptional);
        }
        public boolean canLoad() { return missingRequired.isEmpty(); }
        public Map<String, String> macros() {
            var result = new TreeMap<String, String>();
            enabledOptional.forEach(feature -> result.put("IRIS_FEATURE_" + feature, ""));
            return Collections.unmodifiableMap(result);
        }
    }
    private static final Pattern OPTION_NAME = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");
    private static final Pattern SIMPLE_NAME = Pattern.compile("[A-Za-z_0-9-]+");
    private final Map<String, String> properties;
    private final Map<String, Profile> profiles;
    private final Map<String, String> rejectedProfiles;
    private final Map<String, Screen> screens;
    private final List<String> sliders, diagnostics;
    private final Set<String> requiredFeatures, optionalFeatures;

    private ShaderPackConfiguration(Map<String, String> effective, Map<String, String> input, Set<String> booleanOptions) {
        properties = Collections.unmodifiableMap(new LinkedHashMap<>(effective));
        var notes = new ArrayList<String>();
        var rawProfiles = new LinkedHashMap<String, List<String>>();
        for (var entry : input.entrySet()) if (entry.getKey().startsWith("profile."))
            rawProfiles.put(entry.getKey().substring(8), tokens(entry.getValue()));
        var resolved = new LinkedHashMap<String, Profile>();
        var rejected = new LinkedHashMap<String, String>();
        long[] expansionBudget = {0};
        for (String name : rawProfiles.keySet()) {
            try { resolveProfile(name, rawProfiles, resolved, new LinkedHashSet<>(), expansionBudget, booleanOptions, notes); }
            catch (IllegalArgumentException error) { rejected.put(name, error.getMessage()); }
        }
        var ordered = new LinkedHashMap<String, Profile>();
        for (String name : rawProfiles.keySet()) if (resolved.containsKey(name)) ordered.put(name, resolved.get(name));
        profiles = Collections.unmodifiableMap(ordered);
        rejectedProfiles = Collections.unmodifiableMap(rejected);
        var parsedScreens = new LinkedHashMap<String, Screen>();
        for (var entry : input.entrySet()) {
            String key = entry.getKey();
            if ((!key.equals("screen") && !key.startsWith("screen.")) || key.endsWith(".columns")) continue;
            String name = key.equals("screen") ? "" : key.substring(7);
            var entries = new ArrayList<ScreenEntry>();
            for (String token : tokens(entry.getValue())) {
                if (token.equals("<empty>")) entries.add(new ScreenEntry(EntryKind.SPACER, ""));
                else if (token.equals("<profile>")) entries.add(new ScreenEntry(EntryKind.PROFILE_SELECTOR, ""));
                else if (token.equals("*")) entries.add(new ScreenEntry(EntryKind.REMAINING_OPTIONS, ""));
                else if (token.startsWith("[") && token.endsWith("]") && token.length() > 2)
                    entries.add(new ScreenEntry(EntryKind.SCREEN_LINK, token.substring(1, token.length() - 1)));
                else entries.add(new ScreenEntry(EntryKind.OPTION, token));
            }
            OptionalInt columns = OptionalInt.empty();
            if (input.containsKey(key + ".columns")) {
                try {
                    int value = Integer.parseInt(input.get(key + ".columns"));
                    if (value < 1 || value > 256) throw new NumberFormatException();
                    columns = OptionalInt.of(value);
                } catch (NumberFormatException error) { notes.add("Invalid column count in " + key + ".columns"); }
            }
            parsedScreens.put(name, new Screen(name, entries, columns));
        }
        for (Screen screen : parsedScreens.values()) for (ScreenEntry entry : screen.entries())
            if (entry.kind() == EntryKind.SCREEN_LINK && !parsedScreens.containsKey(entry.value()))
                notes.add("Screen " + screen.name() + " references missing screen " + entry.value());
        screens = Collections.unmodifiableMap(parsedScreens);
        sliders = List.copyOf(tokens(input.getOrDefault("sliders", "")));
        requiredFeatures = Collections.unmodifiableSet(new LinkedHashSet<>(tokens(input.getOrDefault("iris.features.required", ""))));
        optionalFeatures = Collections.unmodifiableSet(new LinkedHashSet<>(tokens(input.getOrDefault("iris.features.optional", ""))));
        diagnostics = List.copyOf(notes);
    }

    public static ShaderPackConfiguration parse(Map<String, String> effectiveProperties, Map<String, String> originalProperties,
                                                Set<String> booleanOptions) {
        Objects.requireNonNull(booleanOptions, "booleanOptions");
        for (var input : List.of(effectiveProperties, originalProperties)) {
            if (input.size() > 50_000) throw new IllegalArgumentException("Too many pack properties");
            long characters = 0;
            for (var entry : input.entrySet()) {
                characters += Objects.requireNonNull(entry.getKey()).length() + Objects.requireNonNull(entry.getValue()).length();
                if (characters > (16L << 20)) throw new IllegalArgumentException("Pack configuration exceeds 16 Mi characters");
            }
        }
        return new ShaderPackConfiguration(effectiveProperties, originalProperties, Set.copyOf(booleanOptions));
    }

    public Map<String, String> properties() { return properties; }
    public Map<String, Profile> profiles() { return profiles; }
    public Map<String, String> rejectedProfiles() { return rejectedProfiles; }
    public Map<String, Screen> screens() { return screens; }
    public List<String> sliders() { return sliders; }
    public List<String> diagnostics() { return diagnostics; }
    public Set<String> requiredFeatures() { return requiredFeatures; }
    public Set<String> optionalFeatures() { return optionalFeatures; }

    /** supported must describe implemented renderer paths, not physical device extension support. */
    public FeatureSelection selectFeatures(Set<String> supported) {
        Objects.requireNonNull(supported, "supported");
        var requested = new LinkedHashSet<>(requiredFeatures); requested.addAll(optionalFeatures);
        var enabled = new LinkedHashSet<>(requested); enabled.retainAll(supported);
        var missing = new LinkedHashSet<>(requiredFeatures); missing.removeAll(supported);
        var unavailable = new LinkedHashSet<>(optionalFeatures); unavailable.removeAll(supported);
        var enabledOptional = new LinkedHashSet<>(optionalFeatures); enabledOptional.retainAll(supported);
        return new FeatureSelection(enabled, missing, unavailable, enabledOptional);
    }

    private static Profile resolveProfile(String name, Map<String, List<String>> raw, Map<String, Profile> done, Set<String> stack,
                                          long[] budget, Set<String> booleanOptions, List<String> notes) {
        if (done.containsKey(name)) return done.get(name);
        if (!raw.containsKey(name)) throw new IllegalArgumentException("Missing inherited profile " + name);
        if (!SIMPLE_NAME.matcher(name).matches()) throw new IllegalArgumentException("Invalid profile name " + name);
        if (stack.size() >= 64 || !stack.add(name)) throw new IllegalArgumentException("Profile inheritance cycle/depth at " + name);
        var values = new LinkedHashMap<String, String>();
        var disabled = new LinkedHashSet<String>();
        for (String token : raw.get(name)) {
            if (token.startsWith("profile.")) {
                Profile inherited = resolveProfile(token.substring(8), raw, done, stack, budget, booleanOptions, notes);
                charge(budget, inherited.optionValues().size() + inherited.disabledPrograms().size());
                values.putAll(inherited.optionValues()); disabled.addAll(inherited.disabledPrograms());
            } else if (token.startsWith("!program.")) {
                String program = token.substring(9);
                if (program.isEmpty() || Arrays.stream(program.split("/", -1)).anyMatch(part -> !SIMPLE_NAME.matcher(part).matches()))
                    throw new IllegalArgumentException("Invalid disabled program " + program);
                disabled.add(program);
                charge(budget, 1);
            } else {
                int colon = token.indexOf(':'), equals = token.indexOf('=');
                int split = equals >= 0 ? equals : colon;
                String option = split < 0 ? token : token.substring(0, split);
                String value = split < 0 ? "true" : token.substring(split + 1);
                if (split < 0 && !option.startsWith("!") && !booleanOptions.contains(option)) {
                    notes.add("Profile " + name + " ignores unrecognized bare boolean token " + token);
                    charge(budget, 1);
                    continue;
                }
                if (split < 0 && option.startsWith("!")) { option = option.substring(1); value = "false"; }
                if (!OPTION_NAME.matcher(option).matches() || value.isEmpty()) throw new IllegalArgumentException("Invalid profile token " + token);
                values.put(option, value);
                charge(budget, 1);
            }
        }
        stack.remove(name);
        Profile profile = new Profile(name, values, disabled); done.put(name, profile); return profile;
    }

    private static void charge(long[] budget, long entries) {
        budget[0] += entries;
        if (budget[0] > 250_000) throw new IllegalArgumentException("Profile expansion exceeds 250000 assignment budget");
    }

    private static List<String> tokens(String value) { return value.isBlank() ? List.of() : List.of(value.trim().split("\\s+")); }
}
