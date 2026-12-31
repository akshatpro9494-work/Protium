package dev.unifiedrenderer.integration.features.connected;

import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.platform.Transparency;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The rules of the loaded resource packs with their textures, and what they mean for each state of a block. That is worked out
 * once, when a terrain section first has the state; blocks without a rule cost one look into an array.
 */
public final class Rules {
    /** One state, or some of its properties. */
    private record Blocks(Block block, List<Map.Entry<String, List<String>>> properties) {
        boolean contains(BlockState state) {
            if (state.getBlock() != block) return false;
            for (var wanted : properties) {
                var property = block.getStateDefinition().getProperty(wanted.getKey());
                if (property == null || !wanted.getValue().contains(name(state, property))) return false;
            }
            return true;
        }

        private static <T extends Comparable<T>> String name(BlockState state, net.minecraft.world.level.block.state.properties.Property<T> property) { return property.getName(state.getValue(property)); }
    }

    /** A rule with its textures. A tile is null where the texture stays. */
    static final class Ready {
        final Rule rule;
        final TextureAtlasSprite[] tiles;
        final List<Blocks> blocks, connectBlocks;
        final Set<TextureAtlasSprite> textures, connectTextures;
        final int tint;

        Ready(Rule rule, TextureAtlasSprite[] tiles, Map<Identifier, TextureAtlasSprite> sprites) {
            this.rule = rule;
            this.tiles = tiles;
            blocks = blocks(rule.blocks());
            connectBlocks = blocks(rule.connectBlocks());
            textures = found(rule.textures(), sprites);
            connectTextures = found(rule.connectTextures(), sprites);
            var tinted = blocks(rule.tintBlock().isEmpty() ? List.of() : List.of(rule.tintBlock()));
            tint = rule.tint() < 0 ? -1 : tinted.isEmpty() ? rule.tint() : OtherTint.of(tinted.getFirst().block().defaultBlockState(), rule.tint());
        }

        /** Whether it speaks of anything there is. */
        boolean useful() {
            return (rule.blocks().isEmpty() || !blocks.isEmpty()) && (rule.textures().isEmpty() || !textures.isEmpty())
                    && (rule.method() != Rule.Method.SPILL || !connectBlocks.isEmpty() || !connectTextures.isEmpty());
        }

        boolean block(BlockState state) { return blocks.isEmpty() || contains(blocks, state); }

        boolean applies(BlockState state, BakedQuad quad) {
            return (rule.faces() & 1 << quad.direction().ordinal()) != 0 && (textures.isEmpty() || textures.contains(quad.materialInfo().sprite())) && block(state)
                    && (rule.method() != Rule.Method.SPILL || Faces.full(quad));
        }
    }

    /** A face with another tile, with its glow. @param again what further rules say about the new texture, or null */
    record Made(BakedQuad[] quads, Face again) {}

    /** What the rules mean for one face of a model. The faces with other tiles are made when they are first needed and kept. */
    static final class Face {
        private static final Made NOTHING = new Made(new BakedQuad[0], null);
        final BakedQuad quad;
        final Ready[] rules;
        final Direction right, down;
        final boolean glows;
        private final State of;
        private final Made[][] made;

        Face(State of, BakedQuad quad, Ready[] rules) {
            this.of = of;
            this.quad = quad;
            this.rules = rules;
            glows = Glow.glows(quad);
            var axes = rules.length == 0 ? new Direction[2] : Faces.axes(quad);
            right = axes[0];
            down = axes[1];
            made = new Made[rules.length][];
            for (int i = 0; i < rules.length; i++) made[i] = new Made[rules[i].tiles.length * (rules[i].rule.method() == Rule.Method.COMPACT ? 5 : 1)];
        }

        /** @param quarter 0 for the whole face, else 1 to 4: 1 more for the right half, 2 more for the lower one */
        Made with(int rule, int tile, int quarter) {
            int at = quarter * rules[rule].tiles.length + tile;
            var faces = made[rule][at];
            // Two threads may both make it; the faces are equal and never change.
            return faces != null ? faces : (made[rule][at] = make(rules[rule], rules[rule].tiles[tile], quarter));
        }

        private Made make(Ready ready, TextureAtlasSprite sprite, int quarter) {
            var old = quad.materialInfo();
            BakedQuad.MaterialInfo material;
            if (ready.rule.overlay()) {
                var looks = switch (ready.rule.layer()) { case "translucent" -> Transparency.TRANSLUCENT; case "solid" -> Transparency.NONE; default -> Transparency.TRANSPARENT; };
                material = Models.material(new Material.Baked(sprite, false), looks, ready.tint, Models.shading(old), old.lightEmission());
            } else {
                var looks = sprite.transparency();
                if (old.layer() == net.minecraft.client.renderer.chunk.ChunkSectionLayer.TRANSLUCENT) looks = looks.or(Transparency.TRANSLUCENT);
                material = Models.material(new Material.Baked(sprite, false), looks, old.tintIndex(), Models.shading(old), old.lightEmission());
            }
            var face = quarter == 0 ? Faces.with(quad, sprite, material) : Faces.quarter(quad, sprite, material, (quarter - 1 & 1) != 0, (quarter - 1 & 2) != 0);
            if (face == null) return NOTHING;
            var glow = Glow.over(face);
            var further = ready.rule.overlay() || quarter != 0 ? NO_RULES : of.further(face);
            return new Made(glow == null ? new BakedQuad[]{face} : new BakedQuad[]{face, glow}, further.length == 0 ? null : new Face(of, face, further));
        }
    }

    /** A part of a model, with null for the sides that no rule changes; the last one is what belongs to no side. */
    record Part(BlockStateModelPart part, Face[][] sides) {}

    /** What the rules mean for a state of a block. */
    static final class State {
        private static final Part[] NOTHING = {};
        final BlockState state;
        private final Ready[] rules;
        /** Replaced as a whole when a part is added. */
        private volatile Part[] parts = NOTHING;

        State(BlockState state, Ready[] rules) {
            this.state = state;
            this.rules = rules;
        }

        Part part(BlockStateModelPart wanted) {
            for (var part : parts) if (part.part() == wanted) return part;
            return add(wanted);
        }

        /** Rules for the texture that another rule put on a face. Those for blocks have had their turn. */
        private Ready[] further(BakedQuad quad) {
            return Arrays.stream(rules).filter(rule -> !rule.textures.isEmpty() && rule.applies(state, quad)).toArray(Ready[]::new);
        }

        private synchronized Part add(BlockStateModelPart wanted) {
            for (var part : parts) if (part.part() == wanted) return part;
            var sides = new Face[7][];
            for (int side = 0; side < 7; side++) {
                var quads = wanted.getQuads(side == 6 ? null : Direction.values()[side]);
                var faces = new Face[quads.size()];
                boolean changed = false;
                for (int i = 0; i < faces.length; i++) {
                    var quad = quads.get(i);
                    var applying = Glow.glows(quad) ? NO_RULES : Arrays.stream(rules).filter(rule -> rule.applies(state, quad)).toArray(Ready[]::new);
                    changed |= applying.length > 0;
                    faces[i] = new Face(this, quad, applying);
                }
                if (changed) sides[side] = faces;
            }
            var part = new Part(wanted, Arrays.stream(sides).allMatch(java.util.Objects::isNull) ? null : sides);
            var more = Arrays.copyOf(parts, parts.length + 1);
            more[parts.length] = part;
            parts = more;
            return part;
        }
    }

    private static final Ready[] NO_RULES = {};
    private static final State UNCHANGED = new State(null, NO_RULES);
    private static final TextureAtlasSprite[] NO_SPRITES = new TextureAtlasSprite[6];

    private final List<Ready> rules;
    private final AtomicReferenceArray<State> states = new AtomicReferenceArray<>(Block.BLOCK_STATE_REGISTRY.size());
    private final AtomicReferenceArray<TextureAtlasSprite[]> textures = new AtomicReferenceArray<>(Block.BLOCK_STATE_REGISTRY.size());

    Rules(List<Ready> rules) { this.rules = rules; }

    int count() { return rules.size(); }

    /** Null when nothing of the block changes. */
    State state(BlockState state, BlockStateModel model) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (id < 0) return null;
        var known = states.get(id);
        if (known == null) {
            var applying = applying(state, model);
            states.set(id, known = applying.length == 0 ? UNCHANGED : new State(state, applying));
        }
        return known == UNCHANGED ? null : known;
    }

    private Ready[] applying(BlockState state, BlockStateModel model) {
        var byBlock = rules.stream().filter(rule -> rule.block(state)).toList();
        if (byBlock.isEmpty()) return NO_RULES;
        // A model can choose between parts; those of one block have the same textures.
        var used = Collections.<TextureAtlasSprite>newSetFromMap(new IdentityHashMap<>());
        var parts = new ArrayList<BlockStateModelPart>();
        var random = RandomSource.create(0);
        for (int seed = 0; seed < 16; seed++) {
            random.setSeed(seed * 0x9E3779B97F4A7C15L);
            model.collectParts(random, parts);
        }
        for (var part : new HashSet<>(parts)) for (int side = 0; side < 7; side++)
            for (var quad : part.getQuads(side == 6 ? null : Direction.values()[side])) used.add(quad.materialInfo().sprite());
        // A rule can speak of the tiles that another one puts there.
        List<Ready> applying;
        int before;
        do {
            before = used.size();
            applying = byBlock.stream().filter(rule -> rule.textures.isEmpty() || rule.textures.stream().anyMatch(used::contains)).toList();
            for (var rule : applying) if (!rule.rule.overlay()) for (var tile : rule.tiles) if (tile != null) used.add(tile);
        } while (used.size() != before);
        return applying.toArray(Ready[]::new);
    }

    /** The texture that a block normally shows on a side, or null. */
    TextureAtlasSprite texture(BlockState state, Direction side, BlockStateModelSet models) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (id < 0 || state.isAir()) return null;
        var known = textures.get(id);
        if (known == null) textures.set(id, known = textures(models.get(state)));
        return known[side.ordinal()];
    }

    private static TextureAtlasSprite[] textures(BlockStateModel model) {
        var parts = new ArrayList<BlockStateModelPart>();
        model.collectParts(RandomSource.create(42), parts);
        if (parts.isEmpty()) return NO_SPRITES;
        var found = new TextureAtlasSprite[6];
        for (var part : parts) {
            for (var side : Direction.values()) if (found[side.ordinal()] == null) for (var quad : part.getQuads(side)) {
                found[side.ordinal()] = quad.materialInfo().sprite();
                break;
            }
            for (var quad : part.getQuads(null)) if (found[quad.direction().ordinal()] == null) found[quad.direction().ordinal()] = quad.materialInfo().sprite();
        }
        return found;
    }

    static boolean contains(List<Blocks> blocks, BlockState state) {
        for (var some : blocks) if (some.contains(state)) return true;
        return false;
    }

    private static Set<TextureAtlasSprite> found(List<String> names, Map<Identifier, TextureAtlasSprite> sprites) {
        var found = Collections.<TextureAtlasSprite>newSetFromMap(new IdentityHashMap<>());
        for (String name : names) {
            var id = Identifier.tryParse(name);
            var sprite = id == null ? null : sprites.get(id);
            if (sprite != null) found.add(sprite);
        }
        return found;
    }

    /** {@code name}, {@code space:name} or either with {@code :property=value,value} behind it. */
    private static List<Blocks> blocks(List<String> names) {
        var blocks = new ArrayList<Blocks>();
        for (String name : names) {
            var words = name.split(":");
            int first = words.length > 1 && !words[1].contains("=") ? 2 : 1;
            var id = Identifier.tryParse(first == 2 ? words[0] + ":" + words[1] : words[0]);
            if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) continue;
            var properties = new ArrayList<Map.Entry<String, List<String>>>();
            for (int i = first; i < words.length; i++) {
                int equals = words[i].indexOf('=');
                if (equals > 0) properties.add(Map.entry(words[i].substring(0, equals), List.of(words[i].substring(equals + 1).split(","))));
            }
            blocks.add(new Blocks(BuiltInRegistries.BLOCK.getValue(id), List.copyOf(properties)));
        }
        return List.copyOf(blocks);
    }
}
