package dev.unifiedrenderer.shader.runtime;

import com.google.gson.JsonParser;
import dev.unifiedrenderer.game.PackContract;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The macros a pack sees before its own options: the source contract of Iris ({@link PackContract}), filled from the running game.
 * No captured file is involved; {@link #differences} compares the result with one.
 */
public final class ShaderEnvironment {
    private static final Set<String> FEATURES = Set.of("CUSTOM_IMAGES", "SSBO", "BLOCK_EMISSION_ATTRIBUTE",
            "FADE_VARIABLE", "ENTITY_TRANSLUCENT");
    private static final List<String> RENDER_STAGES = List.of("NONE", "SKY", "SUNSET", "CUSTOM_SKY", "SUN", "MOON", "STARS",
            "VOID", "TERRAIN_SOLID", "TERRAIN_CUTOUT_MIPPED", "TERRAIN_CUTOUT", "ENTITIES", "BLOCK_ENTITIES", "DESTROY",
            "OUTLINE", "DEBUG", "HAND_SOLID", "TERRAIN_TRANSLUCENT", "TRIPWIRE", "PARTICLES", "CLOUDS", "RAIN_SNOW",
            "WORLD_BORDER", "HAND_TRANSLUCENT");
    private static final List<String> BIOME_CATEGORIES = List.of("NONE", "TAIGA", "EXTREME_HILLS", "JUNGLE", "MESA", "PLAINS",
            "SAVANNA", "ICY", "THE_END", "BEACH", "FOREST", "OCEAN", "DESERT", "RIVER", "SWAMP", "MUSHROOM", "NETHER",
            "MOUNTAIN", "UNDERGROUND");
    private static final List<String> LOD_BLOCKS = List.of("UNKNOWN", "LEAVES", "STONE", "WOOD", "METAL", "DIRT", "LAVA",
            "DEEPSLATE", "SNOW", "SAND", "TERRACOTTA", "NETHER_STONE", "WATER", "GRASS", "AIR", "ILLUMINATED");
    /** By the release that brought them. */
    private static final Map<String, Integer> COMPANION_VALUES = companionValues();
    private static final String DIMENSION = "CURRENT_EUPHORIA_PATCHES_DIMENSION_";
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?.*");
    private static final Pattern FEATURE_LIST = Pattern.compile("(?m)^\\h*iris\\.features\\.(?:required|optional)\\h*=\\h*(.*)$");

    /**
     * What the game supplies.
     *
     * @param biomes biome paths in registration order; Iris numbers them by that order
     * @param dimension the dimension the pack is compiled for
     * @param defines flags that depend on the resource packs ({@link MaterialFormat#defines()}) and on other mods
     */
    public record Host(String minecraftVersion, int mipmapLevel, String gpuVendor, String platform,
                       List<String> biomes, PackDimension dimension, List<String> defines) {
        public Host { biomes = List.copyOf(biomes); defines = List.copyOf(defines); }
    }

    private ShaderEnvironment() {}

    public static SavedShaderOptions of(ShaderPack pack, Host host) throws IOException {
        var macros = new TreeMap<String, String>();
        for (String flag : List.of("IS_IRIS", "IRIS_REQUIRES_SEPARATE_ENTITY_DRAWS", "IRIS_HAS_TRANSLUCENCY_SORTING",
                "MC_NORMAL_MAP", "MC_SPECULAR_MAP")) macros.put(flag, "");
        PackContract.FLAGS.forEach(flag -> macros.put(flag, ""));
        host.defines().forEach(define -> macros.put(define, ""));
        macros.put("MC_VERSION", number(host.minecraftVersion()));
        macros.put("MC_MIPMAP_LEVEL", Integer.toString(host.mipmapLevel()));
        macros.put("IRIS_VERSION", Integer.toString(PackContract.IRIS_VERSION));
        macros.put("IRIS_TAG_SUPPORT", "2");
        // The language level Iris asks of its own context; packs gate syntax on it, not on the device.
        macros.put("MC_GL_VERSION", "330");
        macros.put("MC_GLSL_VERSION", "330");
        macros.put("MAX_COLOR_BUFFERS", "32");
        macros.put("MC_RENDER_QUALITY", "1.0");
        macros.put("MC_SHADOW_QUALITY", "1.0");
        macros.put("MC_HAND_DEPTH", "0.125");
        macros.put("MC_OS_" + platform(host.platform()), "");
        macros.put("MC_GL_VENDOR_" + vendor(host.gpuVendor()), "");
        macros.put("MC_GL_RENDERER_OTHER", "");
        ordinals(macros, "MC_RENDER_STAGE_", RENDER_STAGES);
        ordinals(macros, "BIOME_", host.biomes());
        ordinals(macros, "CAT_", BIOME_CATEGORIES);
        ordinals(macros, "PPT_", List.of("NONE", "RAIN", "SNOW"));
        ordinals(macros, "COLOR_SPACE_", List.of("SRGB", "DCI_P3", "DISPLAY_P3", "REC2020", "ADOBE_RGB"));
        ordinals(macros, "DH_BLOCK_", LOD_BLOCKS);
        if (pack.contains("shaders.properties")) {
            var lists = FEATURE_LIST.matcher(text(pack, "shaders.properties"));
            while (lists.find()) for (String feature : lists.group(1).strip().split("\\s+"))
                if (FEATURES.contains(feature)) macros.put("IRIS_FEATURE_" + feature, "");
        }
        euphoria(pack, host, macros);
        return SavedShaderOptions.of(macros);
    }

    private static Map<String, Integer> companionValues() {
        var values = new TreeMap<String, Integer>();
        for (String name : List.of("IS_DAY_ADVANCING", "CURRENT_DAY_MILLIS", "CURRENT_DAY_MILLIS_LOCAL", "CURRENT_SEASON_TICK", "SEASON_DURATION", "TOTAL_SEASON_DURATION",
                "IS_CURRENT_BIOME_MODDED", "CLOUD_ALPHA", "MACE_WAVE_POS0", "MACE_WAVE_POS1", "MACE_WAVE_STATE")) values.put(name, 11100);
        values.put("FROZEN_TIME_OFFSET", 11102);
        return values;
    }

    /** The same environment for another dimension. The companion mod defines one macro per dimension and reloads the pack when it changes. */
    static SavedShaderOptions forDimension(SavedShaderOptions environment, PackDimension dimension) {
        var macros = environment.values();
        if (macros.containsKey(DIMENSION + dimension) || macros.keySet().stream().noneMatch(name -> name.startsWith(DIMENSION))) return environment;
        var changed = new TreeMap<>(macros);
        changed.keySet().removeIf(name -> name.startsWith(DIMENSION));
        changed.put(DIMENSION + dimension, "");
        return SavedShaderOptions.of(changed);
    }

    /** Macros the Euphoria Patches companion mod adds for its own pack; this renderer supplies the matching uniforms. */
    private static void euphoria(ShaderPack pack, Host host, Map<String, String> macros) throws IOException {
        if (!pack.contains("pack.json")) return;
        var metadata = JsonParser.parseString(text(pack, "pack.json")).getAsJsonObject();
        if (!metadata.has("name") || !metadata.has("version") || !metadata.get("name").getAsString().contains("Euphoria Patches")) return;
        String version = metadata.get("version").getAsString();
        var glyphs = new StringBuilder("_").append(version.charAt(0));
        for (char glyph : version.substring(1).toCharArray()) glyphs.append(", _").append(glyph == '.' ? "dot" : String.valueOf(glyph));
        macros.put("CURRENT_EUPHORIA_PATCHES_VERSION", glyphs.toString());
        macros.put("EUPHORIA_PATCHES_VERSION_DEFINE", number(version));
        macros.put("EUPHORIA_PATCHES_IRIS_VERSION", Integer.toString(PackContract.IRIS_VERSION));
        for (String flag : List.of("MOD_INSTALLED", "UNIFORMS", "AT_MIDBLOCK_FIX", "DIMENSION_IN_PROPERTIES", "IRIS", "FIRST_LOADED"))
            macros.put("EUPHORIA_PATCHES_" + flag, "");
        // Since 1.11 there is a macro for every value the companion mod supplies.
        int release = Integer.parseInt(number(version));
        COMPANION_VALUES.forEach((name, since) -> { if (release >= since) macros.put("EUPHORIA_PATCHES_" + name + "_UNIFORM", ""); });
        macros.put(DIMENSION + host.dimension(), "");
    }

    /**
     * Macros that differ from a captured reference environment, as {@code name: actual != reference}. OpenGL and WGL
     * extension names are left out: they describe the reference's driver, and a Vulkan device has none.
     */
    public static List<String> differences(Map<String, String> actual, Map<String, String> reference) {
        var names = new TreeSet<>(actual.keySet());
        reference.keySet().stream().filter(name -> !extension(name)).forEach(names::add);
        return names.stream().filter(name -> !java.util.Objects.equals(actual.get(name), reference.get(name)))
                .map(name -> name + ": " + actual.get(name) + " != " + reference.get(name)).toList();
    }

    private static boolean extension(String name) {
        return name.startsWith("MC_WGL_") || name.startsWith("MC_GL_") && !name.equals("MC_GL_VERSION")
                && !name.startsWith("MC_GL_VENDOR_") && !name.startsWith("MC_GL_RENDERER_");
    }

    /** The number of the {@code CAT_*} macro of this biome category. */
    public static int biomeCategory(String name) {
        int index = BIOME_CATEGORIES.indexOf(name);
        if (index < 0) throw new IllegalArgumentException("Unknown biome category " + name);
        return index;
    }

    private static void ordinals(Map<String, String> macros, String prefix, List<String> names) {
        for (int index = 0; index < names.size(); index++)
            macros.put(prefix + names.get(index).toUpperCase(Locale.ROOT), Integer.toString(index));
    }

    /** {@code 26.3} becomes 260300 and {@code 1.10.5} becomes 11005. */
    static String number(String version) {
        var parts = VERSION.matcher(version);
        if (!parts.matches()) throw new IllegalArgumentException("Unsupported version: " + version);
        int patch = parts.group(3) == null ? 0 : Integer.parseInt(parts.group(3));
        return Integer.toString(Integer.parseInt(parts.group(1)) * 10_000 + Integer.parseInt(parts.group(2)) * 100 + patch);
    }

    private static String platform(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("win") ? "WINDOWS" : lower.startsWith("linux") ? "LINUX"
                : lower.startsWith("mac") || lower.startsWith("osx") ? "MAC" : "UNKNOWN";
    }

    private static String vendor(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (String vendor : List.of("ati", "intel", "nvidia", "amd")) if (lower.startsWith(vendor)) return vendor.toUpperCase(Locale.ROOT);
        return lower.startsWith("advanced micro devices") ? "AMD" : "OTHER";
    }

    private static String text(ShaderPack pack, String name) throws IOException {
        return new String(pack.read(name), StandardCharsets.UTF_8);
    }
}
