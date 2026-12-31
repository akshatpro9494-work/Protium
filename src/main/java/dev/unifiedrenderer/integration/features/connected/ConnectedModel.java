package dev.unifiedrenderer.integration.features.connected;

import dev.unifiedrenderer.integration.scene.TerrainRegionWorld;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * The model of a block at its place among others. Each thread that builds terrain has one and uses it for block after block, so
 * nothing is made for a block. The sides are worked out when somebody goes through their faces, which nobody does for hidden ones.
 */
final class ConnectedModel implements BlockStateModel {
    /** How often rules may follow each other on one face. */
    private static final int LONGEST_CHAIN = 4;
    private static final ThreadLocal<ConnectedModel> OF_THREAD = ThreadLocal.withInitial(ConnectedModel::new);

    private BlockStateModel model;
    private Rules rules;
    private Rules.State plan;
    private BlockStateModelSet models;
    private BlockAndTintGetter world;
    private BlockState state;
    private final BlockPos.MutableBlockPos position = new BlockPos.MutableBlockPos(), other = new BlockPos.MutableBlockPos();
    private final List<Part> parts = new ArrayList<>();
    private String biome;

    static BlockStateModel at(BlockStateModel model, Rules rules, Rules.State plan, BlockStateModelSet models, BlockAndTintGetter world, BlockPos position, BlockState state) {
        var here = OF_THREAD.get();
        here.model = model;
        here.rules = rules;
        here.plan = plan;
        here.models = models;
        here.world = world;
        here.state = state;
        here.position.set(position);
        here.biome = null;
        return here;
    }

    /** This thread is done with a section: the world may go. */
    static void done() {
        var here = OF_THREAD.get();
        here.world = null;
        here.models = null;
        here.rules = null;
        here.plan = null;
        here.model = null;
    }

    @Override public void collectParts(RandomSource random, List<BlockStateModelPart> into) {
        int first = into.size();
        model.collectParts(random, into);
        for (int i = first, used = 0; i < into.size(); i++) {
            var plain = plan.part(into.get(i));
            if (plain.sides() == null) continue;
            if (used == parts.size()) parts.add(new Part());
            into.set(i, parts.get(used++).begin(plain));
        }
    }

    @Override public Material.Baked particleMaterial() { return model.particleMaterial(); }
    @Override public int materialFlags() { return model.materialFlags(); }

    private final class Part implements BlockStateModelPart {
        private Rules.Part plain;
        private final Side[] sides = new Side[7];

        Part begin(Rules.Part plain) {
            this.plain = plain;
            for (var side : sides) if (side != null) side.ready = false;
            return this;
        }

        @Override public List<BakedQuad> getQuads(Direction direction) {
            int index = direction == null ? 6 : direction.ordinal();
            var faces = plain.sides()[index];
            if (faces == null) return plain.part().getQuads(direction);
            var side = sides[index] == null ? sides[index] = new Side() : sides[index];
            side.faces = faces;
            return side;
        }

        @Override public boolean useAmbientOcclusion() { return plain.part().useAmbientOcclusion(); }
        @Override public Material.Baked particleMaterial() { return plain.part().particleMaterial(); }
        @Override public int materialFlags() { return plain.part().materialFlags(); }
    }

    private final class Side extends AbstractList<BakedQuad> {
        private Rules.Face[] faces;
        private boolean ready;
        private final ArrayList<BakedQuad> quads = new ArrayList<>(), over = new ArrayList<>();

        /** Without working it out: a side with rules has faces. */
        @Override public boolean isEmpty() { return false; }
        @Override public Iterator<BakedQuad> iterator() { return quads().iterator(); }
        @Override public BakedQuad get(int index) { return quads().get(index); }
        @Override public int size() { return quads().size(); }

        private List<BakedQuad> quads() {
            if (ready) return quads;
            quads.clear();
            over.clear();
            boolean replaced = false;
            for (var face : faces) {
                // The glow of a texture that is not there.
                if (face.glows && replaced) continue;
                replaced = face.rules.length > 0 && choose(face, 1, quads, over);
                if (!replaced) quads.add(face.quad);
            }
            quads.addAll(over);
            ready = true;
            return quads;
        }
    }

    /** Adds what the rules put in the place of a face, and on top of it. The first rule for its place ends that. False if it stays. */
    private boolean choose(Rules.Face face, int turn, List<BakedQuad> quads, List<BakedQuad> over) {
        for (int i = 0; i < face.rules.length; i++) {
            var ready = face.rules[i];
            var rule = ready.rule;
            if (!here(rule)) continue;
            if (rule.method() == Rule.Method.SPILL) {
                for (int tiles = Layouts.spill(around(ready, face, true)); tiles != 0; tiles &= tiles - 1) add(face, i, Integer.numberOfTrailingZeros(tiles), 0, over);
                continue;
            }
            if (rule.method() == Rule.Method.PANE_EDGE) {
                if (standsOn(face)) return true;
                continue;
            }
            if (rule.method() == Rule.Method.COMPACT) {
                int neighbors = around(ready, face, false), one = Layouts.compact(neighbors, false, false);
                boolean same = true;
                for (int quarter = 1; quarter < 4; quarter++) same &= Layouts.compact(neighbors, (quarter & 1) != 0, (quarter & 2) != 0) == one;
                if (same) add(face, i, one, 0, rule.overlay() ? over : quads);
                else for (int quarter = 0; quarter < 4; quarter++) add(face, i, Layouts.compact(neighbors, (quarter & 1) != 0, (quarter & 2) != 0), quarter + 1, rule.overlay() ? over : quads);
                if (!rule.overlay()) return true;
                continue;
            }
            int tile = tile(ready, face);
            if (tile < 0) continue;
            var sprite = ready.tiles[tile];
            if (rule.overlay()) {
                if (sprite != null) add(face, i, tile, 0, over);
            } else if (sprite != null) {
                if (sprite == face.quad.materialInfo().sprite()) return false;
                var again = face.with(i, tile, 0).again();
                if (again == null || turn == LONGEST_CHAIN || !choose(again, turn + 1, quads, over)) add(face, i, tile, 0, quads);
                return true;
            } else if (rule.tiles().get(tile).equals(Rule.DEFAULT)) return false;
        }
        return false;
    }

    private static void add(Rules.Face face, int rule, int tile, int quarter, List<BakedQuad> into) {
        if (face.rules[rule].tiles[tile] == null) return;
        for (var quad : face.with(rule, tile, quarter).quads()) into.add(quad);
    }

    private boolean here(Rule rule) {
        var heights = rule.heights();
        if (heights.length > 0) {
            boolean inside = false;
            for (int i = 0; i < heights.length; i += 2) inside |= position.getY() >= heights[i] && position.getY() <= heights[i + 1];
            if (!inside) return false;
        }
        if (rule.biomes().isEmpty()) return true;
        if (biome == null) biome = biome();
        boolean named = false;
        for (String name : rule.biomes()) named |= Rule.means(name, biome);
        return named != rule.otherBiomes();
    }

    private String biome() {
        var level = world instanceof TerrainRegionWorld region ? region.unifiedRenderer$terrainLevel() : null;
        return level == null ? "" : level.getBiome(position).unwrapKey().map(key -> key.identifier().toString()).orElse("");
    }

    /** The place in the set of the rule, or less than 0 if it says nothing here. */
    private int tile(Rules.Ready ready, Rules.Face face) {
        var rule = ready.rule;
        return switch (rule.method()) {
            case CONNECTED -> Layouts.connected(around(ready, face, false));
            case HORIZONTAL -> across(ready, face);
            case VERTICAL -> along(ready, face);
            case HORIZONTAL_VERTICAL -> {
                int row = across(ready, face), column = row == 3 ? along(ready, face) : 3;
                yield column == 3 ? row : column + 4;
            }
            case VERTICAL_HORIZONTAL -> {
                int column = along(ready, face), row = column == 3 ? across(ready, face) : 3;
                yield row == 3 ? column : row + 4;
            }
            case TOP -> {
                var axis = state.hasProperty(BlockStateProperties.AXIS) ? state.getValue(BlockStateProperties.AXIS) : Direction.Axis.Y;
                yield face.quad.direction().getAxis() != axis && connects(ready, face, Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE), null) ? 0 : -1;
            }
            case RANDOM -> {
                int y = position.getY();
                if (rule.linked() && state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) y--;
                yield Layouts.weighted(Layouts.chance(position.getX(), y, position.getZ(), face.quad.direction().ordinal() / rule.symmetry(), rule.loops()), ready.tiles.length, rule.weights());
            }
            case REPEAT -> Layouts.repeated(rule.symmetry() == 1 ? face.quad.direction().ordinal() : face.quad.direction().ordinal() & ~1, position.getX(), position.getY(), position.getZ(), rule.width(), rule.height());
            case FIXED -> 0;
            case COMPACT, SPILL, PANE_EDGE -> -1;
        };
    }

    private int across(Rules.Ready ready, Rules.Face face) { return Layouts.row(connects(ready, face, face.right.getOpposite(), null), connects(ready, face, face.right, null)); }
    /** From the bottom up. */
    private int along(Rules.Ready ready, Rules.Face face) { return Layouts.row(connects(ready, face, face.down, null), connects(ready, face, face.down.getOpposite(), null)); }

    private int around(Rules.Ready ready, Rules.Face face, boolean spill) {
        Direction right = face.right, down = face.down, left = right.getOpposite(), up = down.getOpposite();
        boolean toLeft = joins(ready, face, left, null, spill), toDown = joins(ready, face, down, null, spill), toRight = joins(ready, face, right, null, spill), toUp = joins(ready, face, up, null, spill);
        int neighbors = (toLeft ? Layouts.LEFT : 0) | (toDown ? Layouts.DOWN : 0) | (toRight ? Layouts.RIGHT : 0) | (toUp ? Layouts.UP : 0);
        // A corner counts between two connected sides, or between two that nothing spills over.
        if (toLeft != spill && toDown != spill && joins(ready, face, left, down, spill)) neighbors |= Layouts.DOWN_LEFT;
        if (toRight != spill && toDown != spill && joins(ready, face, right, down, spill)) neighbors |= Layouts.DOWN_RIGHT;
        if (toRight != spill && toUp != spill && joins(ready, face, right, up, spill)) neighbors |= Layouts.UP_RIGHT;
        if (toLeft != spill && toUp != spill && joins(ready, face, left, up, spill)) neighbors |= Layouts.UP_LEFT;
        return neighbors;
    }

    private boolean joins(Rules.Ready ready, Rules.Face face, Direction to, Direction then, boolean spill) { return spill ? spills(ready, face, to, then) : connects(ready, face, to, then); }

    private BlockState beside(Direction to, Direction then) {
        other.setWithOffset(position, to);
        if (then != null) other.move(then);
        return world.getBlockState(other);
    }

    private boolean connects(Rules.Ready ready, Rules.Face face, Direction to, Direction then) {
        if (!same(ready, face, beside(to, then))) return false;
        return !ready.rule.front() || !same(ready, face, world.getBlockState(other.move(face.quad.direction())));
    }

    private boolean same(Rules.Ready ready, Rules.Face face, BlockState neighbor) {
        return switch (ready.rule.connect()) {
            case BLOCK -> neighbor.getBlock() == state.getBlock();
            case STATE -> neighbor == state;
            case TILE -> neighbor == state || texture(face, neighbor) == face.quad.materialInfo().sprite();
        };
    }

    private TextureAtlasSprite texture(Rules.Face face, BlockState neighbor) { return rules.texture(neighbor, face.quad.direction(), models); }

    private boolean spills(Rules.Ready ready, Rules.Face face, Direction to, Direction then) {
        var neighbor = beside(to, then);
        if (!neighbor.isSolidRender() && !neighbor.isCollisionShapeFullBlock(world, other)) return false;
        if (!ready.connectBlocks.isEmpty() && !Rules.contains(ready.connectBlocks, neighbor)) return false;
        if (!ready.connectTextures.isEmpty() && !ready.connectTextures.contains(texture(face, neighbor))) return false;
        if (same(ready, face, neighbor)) return false;
        return !world.getBlockState(other.move(face.quad.direction())).isSolidRender();
    }

    /** Whether the upper or lower edge of a pane lies on that of another one with the same arm. */
    private boolean standsOn(Rules.Face face) {
        var neighbor = beside(face.quad.direction(), null);
        if (neighbor.getBlock() != state.getBlock()) return false;
        float x = 0, z = 0;
        for (int i = 0; i < 4; i++) {
            x += face.quad.position(i).x() / 4 - .125f;
            z += face.quad.position(i).z() / 4 - .125f;
        }
        if (Math.abs(x) < .05f && Math.abs(z) < .05f) return true;
        var arm = Math.abs(x) > Math.abs(z) ? x > 0 ? BlockStateProperties.EAST : BlockStateProperties.WEST : z > 0 ? BlockStateProperties.SOUTH : BlockStateProperties.NORTH;
        return neighbor.hasProperty(arm) && neighbor.getValue(arm);
    }
}
