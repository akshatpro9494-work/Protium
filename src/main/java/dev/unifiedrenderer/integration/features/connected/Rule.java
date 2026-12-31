package dev.unifiedrenderer.integration.features.connected;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;

/**
 * One file of the OptiFine format for connected textures, read but not yet compared with the blocks and textures there are.
 * Textures are {@code namespace:path}, for those below {@code textures/} without that folder, which is how the game names them.
 *
 * @param faces   one bit for each face, in the order of the game
 * @param heights pairs of the lowest and highest, empty for all
 * @param weights added up, null when all count the same
 * @param overlay whether the tile lies on top of the texture instead of replacing it
 * @param front   whether a block in front of the neighbor cuts the connection
 */
record Rule(String file, Method method, boolean overlay, List<String> blocks, List<String> textures, List<String> tiles, Connect connect, int faces,
            List<String> biomes, boolean otherBiomes, int[] heights, int order, int width, int height, int[] weights, int loops, int symmetry, boolean linked,
            boolean front, List<String> connectBlocks, List<String> connectTextures, int tint, String tintBlock, String layer, String condition) {
    enum Method { CONNECTED(47), COMPACT(5), HORIZONTAL(4), VERTICAL(4), HORIZONTAL_VERTICAL(7), VERTICAL_HORIZONTAL(7), TOP(1), RANDOM(1), REPEAT(1), FIXED(1), SPILL(17),
        /** Not of the format: leaves out the edge between two panes that stand on each other. */
        PANE_EDGE(0);

        final int tiles;

        Method(int tiles) { this.tiles = tiles; }
    }

    enum Connect { BLOCK, TILE, STATE }

    static final String SKIP = "<skip>", DEFAULT = "<default>";
    static final int ALL = 63, SIDES = 60;

    /**
     * @param file    where it lies, as {@code namespace:path}
     * @param problem told what is wrong with it
     * @return null if it cannot be used
     */
    static Rule read(String file, Properties text, Consumer<String> problem) {
        String space = file.substring(0, file.indexOf(':')), path = file.substring(file.indexOf(':') + 1);
        String folder = path.substring(0, path.lastIndexOf('/') + 1), name = path.substring(folder.length()).replace(".properties", "");
        String method = value(text, "method", "").toLowerCase(Locale.ROOT);
        boolean overlay = method.startsWith("overlay");
        Method kind = switch (overlay && method.length() > 7 ? method.substring(8) : method) {
            case "ctm", "glass" -> Method.CONNECTED;
            case "ctm_compact" -> Method.COMPACT;
            case "horizontal", "bookshelf" -> Method.HORIZONTAL;
            case "vertical" -> Method.VERTICAL;
            case "horizontal+vertical", "h+v" -> Method.HORIZONTAL_VERTICAL;
            case "vertical+horizontal", "v+h" -> Method.VERTICAL_HORIZONTAL;
            case "top", "sandstone" -> Method.TOP;
            case "random" -> Method.RANDOM;
            case "repeat", "pattern" -> Method.REPEAT;
            case "fixed" -> Method.FIXED;
            case "overlay" -> Method.SPILL;
            default -> null;
        };
        if (kind == null) {
            problem.accept("unknown method " + method);
            return null;
        }
        try {
            var blocks = words(text, "matchBlocks");
            var textures = textures(words(text, "matchTiles"), space, folder);
            if (blocks.isEmpty() && textures.isEmpty()) {
                if (name.startsWith("block_")) blocks = List.of(name.substring(6));
                else textures = List.of("minecraft:block/" + name);
            }
            var tiles = tiles(value(text, "tiles", ""), space, folder);
            int width = number(text, "width", 1), height = number(text, "height", 1);
            int needed = kind == Method.REPEAT ? Math.multiplyExact(width, height) : kind.tiles;
            if (width < 1 || height < 1 || tiles.size() < needed) {
                problem.accept("it has " + tiles.size() + " tiles instead of " + needed);
                return null;
            }
            var connect = switch (value(text, "connect", blocks.isEmpty() ? "tile" : "block").toLowerCase(Locale.ROOT)) {
                case "tile" -> Connect.TILE;
                case "state" -> Connect.STATE;
                default -> Connect.BLOCK;
            };
            var connectBlocks = words(text, "connectBlocks");
            var connectTextures = textures(words(text, "connectTiles"), space, folder);
            if (kind == Method.SPILL && connectBlocks.isEmpty() && connectTextures.isEmpty()) {
                problem.accept("it does not say what spills over");
                return null;
            }
            String biomes = value(text, "biomes", "");
            return new Rule(file, kind, overlay, blocks, textures, tiles, connect, faces(words(text, "faces")),
                    split(biomes.replace("!", "")), biomes.startsWith("!"), heights(text), number(text, "weight", 0), width, height,
                    weights(value(text, "weights", ""), tiles.size()), Math.clamp(number(text, "randomLoops", 0), 0, 9),
                    switch (value(text, "symmetry", "none").toLowerCase(Locale.ROOT)) { case "opposite" -> 2; case "all" -> 6; default -> 1; },
                    truth(text, "linked"), truth(text, "innerSeams"), connectBlocks, connectTextures, number(text, "tintIndex", -1), value(text, "tintBlock", ""),
                    value(text, "layer", "cutout_mipped").toLowerCase(Locale.ROOT), value(text, "resourceCondition", ""));
        } catch (ArithmeticException | IllegalArgumentException wrong) {
            problem.accept(wrong.getMessage());
            return null;
        }
    }

    /** One of the mod's own. */
    static Rule own(String name, Method method, String block, String texture, List<String> tiles, int faces) {
        return new Rule("protium:" + name, method, false, List.of(block), List.of(texture), tiles, Connect.BLOCK, faces, List.of(), false, new int[0], 0, 1, 1, null, 0, 1,
                false, false, List.of(), List.of(), -1, "", "", "");
    }

    /** The file that a texture is read from, below its namespace. */
    static String fileOf(String texture) { return (inTextures(texture) ? "textures/" : "") + texture + ".png"; }

    /** Whether a name in a rule stands for this biome. Those of the game may stand there without their namespace. */
    static boolean means(String name, String biome) {
        return biome.equals(name) || name.indexOf(':') < 0 && biome.length() == "minecraft:".length() + name.length() && biome.startsWith("minecraft:") && biome.endsWith(name);
    }

    static boolean inTextures(String texture) { return !texture.startsWith("optifine/") && !texture.startsWith("mcpatcher/"); }

    private static String value(Properties text, String key, String otherwise) {
        String value = text.getProperty(key);
        return value == null || value.isBlank() ? otherwise : value.strip();
    }

    private static List<String> words(Properties text, String key) { return split(value(text, key, "")); }
    private static List<String> split(String text) { return text.isBlank() ? List.of() : List.of(text.strip().split("[\\s,]+")); }
    private static int number(Properties text, String key, int otherwise) { return Integer.parseInt(value(text, key, "" + otherwise)); }
    private static boolean truth(Properties text, String key) { return value(text, key, "false").equalsIgnoreCase("true"); }

    private static int faces(List<String> names) {
        if (names.isEmpty()) return ALL;
        int faces = 0;
        for (String name : names) faces |= switch (name.toLowerCase(Locale.ROOT)) {
            case "bottom", "down" -> 1;
            case "top", "up" -> 2;
            case "north" -> 4;
            case "south" -> 8;
            case "west" -> 16;
            case "east" -> 32;
            case "sides" -> SIDES;
            case "all" -> ALL;
            default -> throw new IllegalArgumentException("unknown face " + name);
        };
        return faces;
    }

    private static int[] heights(Properties text) {
        var ranges = words(text, "heights");
        if (ranges.isEmpty()) {
            int low = number(text, "minHeight", Integer.MIN_VALUE), high = number(text, "maxHeight", Integer.MAX_VALUE);
            return low == Integer.MIN_VALUE && high == Integer.MAX_VALUE ? new int[0] : new int[]{low, high};
        }
        var heights = new int[ranges.size() * 2];
        for (int i = 0; i < ranges.size(); i++) {
            // Numbers below zero may stand in brackets.
            var parts = java.util.regex.Pattern.compile("^\\(?(-?\\d+)\\)?(?:-\\(?(-?\\d+)?\\)?)?$").matcher(ranges.get(i));
            if (!parts.matches()) throw new IllegalArgumentException("unknown height " + ranges.get(i));
            heights[i * 2] = Integer.parseInt(parts.group(1));
            heights[i * 2 + 1] = parts.group(2) != null ? Integer.parseInt(parts.group(2)) : ranges.get(i).endsWith("-") ? Integer.MAX_VALUE : heights[i * 2];
        }
        return heights;
    }

    private static int[] weights(String text, int count) {
        if (text.isBlank()) return null;
        var numbers = split(text).stream().mapToInt(Integer::parseInt).toArray();
        int average = Math.max(1, (int) java.util.Arrays.stream(numbers).average().orElse(1)), sum = 0;
        var sums = new int[count];
        for (int i = 0; i < count; i++) sums[i] = sum += Math.max(0, i < numbers.length ? numbers[i] : average);
        if (sum == 0) throw new IllegalArgumentException("all weights are 0");
        return sums;
    }

    private static List<String> textures(List<String> names, String space, String folder) {
        var textures = new ArrayList<String>();
        for (String name : names) textures.add(name.contains("/") ? texture(name, space, folder) : name.contains(":") ? name.replace(":", ":block/") : "minecraft:block/" + name);
        return textures;
    }

    private static List<String> tiles(String text, String space, String folder) {
        var tiles = new ArrayList<String>();
        for (String word : split(text)) {
            if (word.equals(SKIP) || word.equals(DEFAULT)) tiles.add(word);
            else if (word.matches("\\d+-\\d+")) {
                int dash = word.indexOf('-'), first = Integer.parseInt(word.substring(0, dash)), last = Integer.parseInt(word.substring(dash + 1));
                if (last < first || last - first > 4096) throw new IllegalArgumentException("unknown tiles " + word);
                for (int tile = first; tile <= last; tile++) tiles.add(space + ":" + folder + tile);
            } else tiles.add(texture(word, space, folder));
        }
        return tiles;
    }

    private static String texture(String name, String space, String folder) {
        if (name.endsWith(".png")) name = name.substring(0, name.length() - 4);
        int colon = name.indexOf(':');
        if (colon >= 0) {
            space = name.substring(0, colon);
            name = name.substring(colon + 1);
        }
        if (name.startsWith("textures/")) name = name.substring(9);
        else if (name.startsWith("./")) name = folder + name.substring(2);
        else if (name.startsWith("~/")) name = "optifine/" + name.substring(2);
        else if (name.startsWith("/")) name = "optifine" + name;
        else if (name.startsWith("blocks/")) name = "block/" + name.substring(7);
        else if (colon < 0 && !name.startsWith("optifine/") && !name.startsWith("mcpatcher/") && !name.startsWith("block/")) name = folder + name;
        return space + ":" + name.toLowerCase(Locale.ROOT);
    }
}
