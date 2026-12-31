package dev.unifiedrenderer.integration.features.minimap;

import dev.unifiedrenderer.integration.mixin.features.SpriteImageAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The color that each block has from above: the average of the texture on its top. Textures are only read on the render thread,
 * which also frees them; the map's thread asks for a block that it does not know yet and paints the chunk again afterwards.
 */
final class BlockLooks {
    private static final int PER_FRAME = 32, LOOKED_AT = 64;

    /** @param tint which of the block's tints colors it, or a negative number */
    private record Look(int color, int tint) {}

    private final ConcurrentHashMap<BlockState, Look> known = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<BlockState> asked = new ConcurrentLinkedQueue<>();
    /** Each block is asked for once, however many places it covers. */
    private final Set<BlockState> waiting = ConcurrentHashMap.newKeySet();
    private final BlockColors tints = Minecraft.getInstance().getBlockColors();
    private BlockStateModelSet models;

    /** Whether the resource packs changed since the last time, so that everything has to be painted again. Render thread. */
    boolean renewed(Minecraft mc) {
        var now = mc.getModelManager().getBlockStateModelSet();
        if (now == models) return false;
        models = now;
        known.clear();
        asked.clear();
        waiting.clear();
        return true;
    }

    /** Looks at blocks that were asked for. Render thread. */
    void answer() {
        for (int i = 0; i < PER_FRAME; i++) {
            var state = asked.poll();
            if (state == null) return;
            known.put(state, look(state));
            waiting.remove(state);
        }
    }

    /** With the tint of this place, or 0 when the block is not known yet. */
    int color(ClientLevel level, BlockState state, BlockPos at) {
        var look = known.get(state);
        if (look == null) {
            if (waiting.add(state)) asked.add(state);
            return 0;
        }
        var source = look.tint < 0 ? null : tints.getTintSource(state, look.tint);
        if (source == null) return look.color;
        int tint = source.colorInWorld(state, level, at);
        return 0xFF000000 | part(look.color, tint, 16) | part(look.color, tint, 8) | part(look.color, tint, 0);
    }

    private static int part(int color, int tint, int shift) { return (color >> shift & 255) * (tint >> shift & 255) / 255 << shift; }

    private Look look(BlockState state) {
        var model = models.get(state);
        var parts = new ArrayList<BlockStateModelPart>();
        model.collectParts(RandomSource.create(42), parts);
        BakedQuad found = null;
        for (var part : parts) {
            for (var quad : part.getQuads(Direction.UP)) if (found == null) found = quad;
            // The highest face that looks up, and for plants any.
            for (var quad : part.getQuads(null)) if (found == null || quad.direction() == Direction.UP && (found.direction() != Direction.UP || quad.position0().y() > found.position0().y())) found = quad;
        }
        if (found == null) return new Look(average(model.particleMaterial().sprite()), 0);
        return new Look(average(found.materialInfo().sprite()), found.materialInfo().tintIndex());
    }

    private static int average(TextureAtlasSprite sprite) {
        SpriteContents contents = sprite.contents();
        var image = ((SpriteImageAccess) contents).unifiedRenderer$image();
        long red = 0, green = 0, blue = 0, whole = 0;
        // Of a large texture a part says the same and does not stop the game.
        int step = Math.max(1, Math.min(contents.width(), contents.height()) / LOOKED_AT);
        for (int y = 0; y < contents.height(); y += step) for (int x = 0; x < contents.width(); x += step) {
            int color = image.getPixel(x, y), alpha = color >>> 24;
            red += (long) (color >> 16 & 255) * alpha;
            green += (long) (color >> 8 & 255) * alpha;
            blue += (long) (color & 255) * alpha;
            whole += alpha;
        }
        if (whole == 0) return 0xFF000000;
        return 0xFF000000 | (int) (red / whole) << 16 | (int) (green / whole) << 8 | (int) (blue / whole);
    }
}
